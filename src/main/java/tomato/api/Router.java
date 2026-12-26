package tomato.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tomato.auth.Jwt;
import tomato.auth.Principal;
import tomato.auth.Role;
import tomato.core.ApiException;
import tomato.core.Json;

/** Matches routes, authenticates, checks roles and rate limits, and renders every error the same way. */
public final class Router implements HttpHandler {
    private static final int MAX_BODY = 64 * 1024;

    public record Result(int status, String contentType, byte[] body) {
        static Result json(int status, Object value) {
            return new Result(status, "application/json", Json.write(value).getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Return null when the handler has taken over the connection (SSE). */
    public interface Handler {
        Result handle(Request request) throws IOException;
    }

    public static final class Request {
        final HttpExchange exchange;
        final Map<String, String> params;
        final Principal principal;
        private byte[] body;

        private Request(HttpExchange exchange, Map<String, String> params, Principal principal) {
            this.exchange = exchange;
            this.params = params;
            this.principal = principal;
        }

        byte[] rawBody() throws IOException {
            if (body == null) {
                body = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
                if (body.length > MAX_BODY) throw new ApiException(413, "BODY_TOO_LARGE", "Request body is too large");
            }
            return body;
        }

        JsonNode json() throws IOException {
            return Json.parse(rawBody());
        }

        String header(String name) {
            return exchange.getRequestHeaders().getFirst(name);
        }
    }

    private record Route(String method, String[] path, Set<Role> roles, Handler handler) {}

    private final List<Route> routes = new ArrayList<>();
    private final Jwt jwt;
    private final RateLimiter limiter = new RateLimiter();
    private final boolean rateLimit;

    public Router(Jwt jwt, boolean rateLimit) {
        this.jwt = jwt;
        this.rateLimit = rateLimit;
    }

    /** No roles means the route is public. ADMIN is allowed on every protected route. */
    public void add(String method, String path, Handler handler, Role... roles) {
        Set<Role> allowed = new HashSet<>(Arrays.asList(roles));
        if (!allowed.isEmpty()) allowed.add(Role.ADMIN);
        routes.add(new Route(method, path.split("/"), allowed, handler));
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        var headers = exchange.getResponseHeaders();
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Headers", "Authorization, Content-Type, Idempotency-Key, X-Signature");
        headers.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        headers.set("X-Content-Type-Options", "nosniff");
        Result result;
        try {
            if (exchange.getRequestMethod().equals("OPTIONS")) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            result = dispatch(exchange);
            if (result == null) return;
        } catch (ApiException e) {
            result = error(e);
        } catch (Exception e) {
            System.err.println("Unhandled error on " + exchange.getRequestURI().getPath());
            e.printStackTrace();
            result = error(new ApiException(500, "INTERNAL_ERROR", "Something went wrong"));
        }
        try (exchange; OutputStream out = exchange.getResponseBody()) {
            headers.set("Content-Type", result.contentType());
            exchange.getRequestBody().readNBytes(MAX_BODY);
            exchange.sendResponseHeaders(result.status(), result.body().length == 0 ? -1 : result.body().length);
            out.write(result.body());
        }
    }

    private static Result error(ApiException e) {
        Map<String, Object> body = Json.obj("code", e.code, "message", e.getMessage(), "details", e.details);
        return Result.json(e.status, Json.obj("error", body));
    }

    private Result dispatch(HttpExchange exchange) throws IOException {
        String[] actual = exchange.getRequestURI().getPath().split("/");
        boolean pathExists = false;
        for (Route route : routes) {
            Map<String, String> params = match(route.path(), actual);
            if (params == null) continue;
            pathExists = true;
            if (!route.method().equals(exchange.getRequestMethod())) continue;
            Principal principal = route.roles().isEmpty() ? null : authenticate(exchange);
            if (principal != null && !route.roles().contains(principal.role())) {
                throw ApiException.forbidden("Your role cannot use this endpoint");
            }
            limit(exchange, principal, route);
            return route.handler().handle(new Request(exchange, params, principal));
        }
        throw pathExists ? new ApiException(405, "METHOD_NOT_ALLOWED", "Method not allowed") : ApiException.notFound("Route");
    }

    private void limit(HttpExchange exchange, Principal principal, Route route) {
        String path = String.join("/", route.path());
        if (!rateLimit || path.startsWith("/api/eval") || path.equals("/api/payments/webhook")) return;
        String forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
        String who = principal != null ? principal.id()
                : forwarded != null ? forwarded.substring(forwarded.lastIndexOf(',') + 1).trim()
                : exchange.getRemoteAddress().getAddress().getHostAddress();
        boolean allowed = path.startsWith("/api/auth") ? limiter.allow("auth:" + who, 0.5, 20)
                : path.startsWith("/api/support") ? limiter.allow("support:" + who, 0.5, 20)
                : limiter.allow("api:" + who, 50, 400);
        if (!allowed) {
            exchange.getResponseHeaders().set("Retry-After", "2");
            throw new ApiException(429, "RATE_LIMITED", "Too many requests, slow down");
        }
    }

    private Principal authenticate(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header != null && header.startsWith("Bearer ")) return jwt.verify(header.substring(7).trim());
        // Browsers' EventSource cannot set headers, so the tracking stream also takes ?token=.
        String query = exchange.getRequestURI().getRawQuery();
        if (query != null && exchange.getRequestURI().getPath().endsWith("/track")) {
            for (String pair : query.split("&")) {
                if (pair.startsWith("token=")) return jwt.verify(URLDecoder.decode(pair.substring(6), StandardCharsets.UTF_8));
            }
        }
        throw Jwt.unauthorized();
    }

    private static Map<String, String> match(String[] pattern, String[] actual) {
        if (pattern.length != actual.length) return null;
        Map<String, String> params = new HashMap<>();
        for (int i = 0; i < pattern.length; i++) {
            if (pattern[i].startsWith(":")) params.put(pattern[i].substring(1), actual[i]);
            else if (!pattern[i].equals(actual[i])) return null;
        }
        return params;
    }
}
