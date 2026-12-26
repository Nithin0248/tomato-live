package tomato.api;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import tomato.App;
import tomato.api.Router.Request;
import tomato.api.Router.Result;
import tomato.auth.Principal;
import tomato.auth.Role;
import tomato.core.*;
import tomato.riders.Position;

/** The HTTP contract. Handlers only translate between HTTP and the services. */
public final class Routes {
    private Routes() {}

    public static void register(Router r, App app) {
        r.add("GET", "/health", q -> ok(Json.obj("status", "ok", "riders_online", app.locations.onlineCount(System.currentTimeMillis()))));
        r.add("GET", "/docs", q -> file("/public/docs.html", "text/html; charset=utf-8"));
        r.add("GET", "/docs/swagger-ui.css", q -> file("/public/swagger-ui.css", "text/css"));
        r.add("GET", "/docs/swagger-ui-bundle.js", q -> file("/public/swagger-ui-bundle.js", "application/javascript"));
        r.add("GET", "/openapi.json", q -> file("/public/openapi.json", "application/json"));
        r.add("GET", "/", q -> file("/public/index.html", "text/html; charset=utf-8"));

        r.add("POST", "/api/auth/register", q -> Result.json(201, app.auth.register(q.json())));
        r.add("POST", "/api/auth/login", q -> ok(app.auth.login(q.json())));

        r.add("POST", "/api/orders", q -> {
            var created = app.orders.create(q.principal, q.header("Idempotency-Key"), q.json());
            if (created.replayed()) q.exchange.getResponseHeaders().set("Idempotent-Replay", "true");
            return Result.json(created.replayed() ? 200 : 201, created.order());
        }, Role.CUSTOMER);
        r.add("GET", "/api/orders", q -> ok(Json.obj("orders", app.orders.list(q.principal))), Role.CUSTOMER, Role.RESTAURANT, Role.RIDER);
        r.add("GET", "/api/orders/:id", q -> ok(app.orders.get(q.principal, q.params.get("id"))), Role.CUSTOMER, Role.RESTAURANT, Role.RIDER);
        r.add("POST", "/api/orders/:id/status", q -> ok(app.orders.changeStatus(q.principal, q.params.get("id"), q.json())),
                Role.CUSTOMER, Role.RESTAURANT, Role.RIDER);
        r.add("GET", "/api/orders/:id/track", q -> {
            app.orders.authorise(q.principal, q.params.get("id"));
            var headers = q.exchange.getResponseHeaders();
            headers.set("Content-Type", "text/event-stream");
            headers.set("Cache-Control", "no-cache");
            headers.set("X-Accel-Buffering", "no");
            q.exchange.sendResponseHeaders(200, 0);
            app.hub.subscribe(q.params.get("id"), q.exchange.getResponseBody());
            return null;
        }, Role.CUSTOMER, Role.RESTAURANT, Role.RIDER);

        r.add("POST", "/api/riders/:id/location", q -> {
            String riderId = self(q);
            double[] at = Validate.point(q.json());
            Position p = app.locations.update(riderId, at[0], at[1], System.currentTimeMillis());
            app.hub.publishLocation(p);
            return ok(Json.obj("rider_id", riderId, "online", true));
        }, Role.RIDER);
        r.add("GET", "/api/riders/:id/offers", q -> ok(Json.obj("offers", app.dispatch.pendingOffers(self(q)))), Role.RIDER);
        r.add("POST", "/api/riders/:id/offers/:offerId/accept", q -> ok(app.dispatch.accept(self(q), q.params.get("offerId"))), Role.RIDER);
        r.add("POST", "/api/riders/:id/offers/:offerId/decline", q -> ok(app.dispatch.decline(self(q), q.params.get("offerId"))), Role.RIDER);
        r.add("GET", "/api/riders/:id/route", q -> {
            Position p = app.locations.get(self(q), System.currentTimeMillis())
                    .orElseThrow(() -> ApiException.conflict("RIDER_OFFLINE", "Send a location ping first"));
            return ok(Json.obj("stops", app.eta.route(p)));
        }, Role.RIDER);

        r.add("POST", "/api/payments/webhook", q -> ok(app.payments.handle(q.header("X-Signature"), q.rawBody())));
        r.add("POST", "/api/support/ask", q -> ok(app.support.ask(q.principal, q.json())), Role.CUSTOMER);
        r.add("GET", "/api/admin/delays", q -> ok(app.support.delayReport()), Role.ADMIN);
        r.add("GET", "/api/admin/stats", q -> ok(app.stats()), Role.ADMIN);

        if (app.config.evalEnabled) {
            r.add("POST", "/api/eval/actors", q -> ok(app.auth.createEvalActors(q.json())));
            // Mock payment provider: sends itself a signed webhook for the order.
            r.add("POST", "/api/payments/mock/:orderId/pay", q -> {
                var order = app.orders.get(q.principal, q.params.get("orderId"));
                byte[] body = Json.write(Json.obj("id", Ids.next("evt"), "type", "payment.succeeded",
                        "data", Json.obj("order_id", order.get("id"), "amount", order.get("total")))).getBytes();
                long t = System.currentTimeMillis() / 1000;
                return ok(app.payments.handle("t=" + t + ",v1=" + app.payments.sign(t, body), body));
            }, Role.CUSTOMER);
        }
    }

    /** A rider can only act as themselves. */
    private static String self(Request q) {
        String id = q.params.get("id");
        Principal p = q.principal;
        if (p.role() != Role.ADMIN && !p.id().equals(id)) throw ApiException.forbidden("You can only act as yourself");
        return id;
    }

    private static Result ok(Object body) {
        return Result.json(200, body);
    }

    private static Result file(String resource, String type) throws IOException {
        try (InputStream in = Routes.class.getResourceAsStream(resource)) {
            if (in == null) throw ApiException.notFound("File");
            return new Result(200, type, in.readAllBytes());
        }
    }
}
