import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Walks the whole contract against a running server: java Build.java smoke [baseUrl] */
public class Smoke {
    static final ObjectMapper M = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    static String base;
    static int passed, failed;

    record Res(int status, JsonNode body) {}

    static Res call(String method, String path, String token, Object body, String... headers) throws Exception {
        String payload = body == null ? "" : body instanceof String s ? s : M.writeValueAsString(body);
        var b = HttpRequest.newBuilder(URI.create(base + path)).method(method, HttpRequest.BodyPublishers.ofString(payload));
        if (token != null) b.header("Authorization", "Bearer " + token);
        for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        var r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
        JsonNode json = r.body().startsWith("{") ? M.readTree(r.body()) : M.createObjectNode();
        return new Res(r.statusCode(), json);
    }

    static void check(String name, boolean ok) {
        if (ok) passed++;
        else failed++;
        System.out.println((ok ? "  PASS  " : "  FAIL  ") + name);
    }

    static String signature(String raw, long t) throws Exception {
        String secret = System.getenv().getOrDefault("WEBHOOK_SECRET", "whsec_aiopen_r2_test");
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "t=" + t + ",v1=" + HexFormat.of().formatHex(mac.doFinal((t + "." + raw).getBytes(StandardCharsets.UTF_8)));
    }

    public static void main(String[] args) throws Exception {
        base = args.length > 0 ? args[0].replaceAll("/+$", "") : "http://localhost:8080";
        System.out.println("Smoke test against " + base);
        check("health", call("GET", "/health", null, null).status == 200);
        check("docs page", call("GET", "/docs", null, null).status == 200);

        var near = Map.of("lat", 17.7231, "lng", 83.3013);
        Res actors = call("POST", "/api/eval/actors", null,
                Map.of("riders", 2, "restaurants", 1, "customers", 2, "near", near, "rider_capacity", 2));
        check("eval actors (needs EVAL_ENABLED=true)", actors.status == 200);
        if (actors.status != 200) System.exit(1);
        JsonNode rider = actors.body.at("/riders/0"), rest = actors.body.at("/restaurants/0");
        String rt = rider.path("token").asText(), st = rest.path("token").asText();
        String ct = actors.body.at("/customers/0/token").asText(), other = actors.body.at("/customers/1/token").asText();
        String riderPath = "/api/riders/" + rider.path("id").asText();

        check("no token gives 401", call("GET", "/api/orders/x", null, null).status == 401);
        check("bad location gives 400", call("POST", riderPath + "/location", rt, Map.of("lat", 500, "lng", 1)).status == 400);
        check("ping", call("POST", riderPath + "/location", rt, near).status == 200);

        var order = Map.of("restaurant_id", rest.path("id").asText(), "items", List.of(Map.of("name", "Dosa", "qty", 2, "price", 80)),
                "delivery_location", Map.of("lat", 17.7331, "lng", 83.3113));
        String key = UUID.randomUUID().toString();
        Res first = call("POST", "/api/orders", ct, order, "Idempotency-Key", key);
        Res again = call("POST", "/api/orders", ct, order, "Idempotency-Key", key);
        String id = first.body.path("id").asText();
        check("order created with total 160", first.status == 201 && first.body.path("total").asDouble() == 160);
        check("same Idempotency-Key returns same order", id.equals(again.body.path("id").asText()));
        check("another customer cannot read it", call("GET", "/api/orders/" + id, other, null).status == 403);

        List<String> events = new CopyOnWriteArrayList<>();
        var sse = HttpRequest.newBuilder(URI.create(base + "/api/orders/" + id + "/track")).header("Authorization", "Bearer " + ct).build();
        var stream = HTTP.send(sse, HttpResponse.BodyHandlers.ofInputStream());
        Thread reader = new Thread(() -> {
            try (var lines = new BufferedReader(new InputStreamReader(stream.body()))) {
                for (String l; (l = lines.readLine()) != null; ) if (l.startsWith("event: ")) events.add(l.substring(7));
            } catch (IOException ignored) {
                // stream closed
            }
        });
        reader.setDaemon(true);
        reader.start();

        String status = "/api/orders/" + id + "/status";
        check("cannot accept before payment", call("POST", status, st, Map.of("status", "ACCEPTED")).status == 409);
        long now = System.currentTimeMillis() / 1000;
        String raw = M.writeValueAsString(Map.of("id", "evt_" + key, "type", "payment.succeeded", "data", Map.of("order_id", id, "amount", 160)));
        check("forged webhook rejected", call("POST", "/api/payments/webhook", null, raw, "X-Signature", "t=" + now + ",v1=" + "0".repeat(64)).status == 401);
        check("stale webhook rejected", call("POST", "/api/payments/webhook", null, raw, "X-Signature", signature(raw, now - 3600)).status == 401);
        check("signed webhook accepted", call("POST", "/api/payments/webhook", null, raw, "X-Signature", signature(raw, now)).status == 200);
        Res replay = call("POST", "/api/payments/webhook", null, raw, "X-Signature", signature(raw, now));
        check("replayed event has no effect", replay.body.path("duplicate").asBoolean());
        check("illegal jump to DELIVERED rejected", call("POST", status, st, Map.of("status", "DELIVERED")).status == 409);
        check("ACCEPTED", call("POST", status, st, Map.of("status", "ACCEPTED")).status == 200);
        check("READY", call("POST", status, st, Map.of("status", "READY")).status == 200);

        String offer = null;
        for (int i = 0; i < 50 && offer == null; i++) {
            Thread.sleep(200);
            for (JsonNode o : call("GET", riderPath + "/offers", rt, null).body.path("offers")) {
                if (o.path("order_id").asText().equals(id)) offer = o.path("offer_id").asText();
            }
        }
        check("rider received an offer", offer != null);
        check("accept offer", offer != null && call("POST", riderPath + "/offers/" + offer + "/accept", rt, null).status == 200);
        check("PICKED_UP", call("POST", status, rt, Map.of("status", "PICKED_UP")).status == 200);
        Thread.sleep(1100);
        call("POST", riderPath + "/location", rt, Map.of("lat", 17.7260, "lng", 83.3040));
        Res live = call("GET", "/api/orders/" + id, ct, null);
        check("live ETA", live.body.at("/eta/seconds").asLong() > 0);
        Res ask = call("POST", "/api/support/ask", ct, Map.of("question", "Where is my order?", "order_id", id));
        check("support answer is grounded", ask.status == 200 && "PICKED_UP".equals(ask.body.path("status").asText()));
        System.out.println("        support said: " + ask.body.path("answer").asText());
        check("DELIVERED", call("POST", status, rt, Map.of("status", "DELIVERED")).status == 200);
        reader.join(5000);
        check("SSE delivered snapshot, status and location events",
                events.contains("snapshot") && events.contains("status") && events.contains("rider_location"));
        System.out.println("\n" + passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
