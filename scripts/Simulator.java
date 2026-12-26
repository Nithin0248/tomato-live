import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Orders and moving riders against a running server: java Build.java sim [baseUrl] [orders] [riders] [seconds] */
public class Simulator {
    static final ObjectMapper M = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    static String base;
    static final AtomicInteger errors = new AtomicInteger();
    static final Map<Integer, AtomicInteger> errorCodes = new ConcurrentHashMap<>();

    static JsonNode call(String method, String path, String token, Object body, String... headers) {
        try {
            var b = HttpRequest.newBuilder(URI.create(base + path)).timeout(java.time.Duration.ofSeconds(30))
                    .method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : M.writeValueAsString(body)));
            if (token != null) b.header("Authorization", "Bearer " + token);
            for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
            var r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() >= 300) {
                errors.incrementAndGet();
                errorCodes.computeIfAbsent(r.statusCode(), k -> new AtomicInteger()).incrementAndGet();
                return null;
            }
            return M.readTree(r.body());
        } catch (Exception e) {
            errors.incrementAndGet();
            return null;
        }
    }

    static final class Rider {
        String id, token;
        double lat, lng;
        final Set<String> carrying = ConcurrentHashMap.newKeySet();
    }

    public static void main(String[] args) throws Exception {
        base = args.length > 0 ? args[0].replaceAll("/+$", "") : "http://localhost:8080";
        int orderCount = args.length > 1 ? Integer.parseInt(args[1]) : 200;
        int riderCount = args.length > 2 ? Integer.parseInt(args[2]) : 100;
        int seconds = args.length > 3 ? Integer.parseInt(args[3]) : 60;
        double lat = 17.7231, lng = 83.3013;

        JsonNode actors = call("POST", "/api/eval/actors", null, Map.of("riders", riderCount, "restaurants", 10,
                "customers", 50, "near", Map.of("lat", lat, "lng", lng), "rider_capacity", 2));
        if (actors == null) {
            System.err.println("Could not create actors. Is the server running with EVAL_ENABLED=true?");
            System.exit(1);
        }
        List<Rider> riders = new ArrayList<>();
        Random rnd = new Random(7);
        for (JsonNode a : actors.get("riders")) {
            Rider r = new Rider();
            r.id = a.get("id").asText();
            r.token = a.get("token").asText();
            r.lat = lat + (rnd.nextDouble() - 0.5) * 0.04;
            r.lng = lng + (rnd.nextDouble() - 0.5) * 0.04;
            riders.add(r);
        }
        Map<String, String> assignedTo = new ConcurrentHashMap<>();
        Map<String, String> restaurantOf = new ConcurrentHashMap<>();
        Map<String, String> restaurantTokens = new HashMap<>();
        actors.get("restaurants").forEach(r -> restaurantTokens.put(r.get("id").asText(), r.get("token").asText()));
        AtomicInteger delivered = new AtomicInteger(), doubleAssigned = new AtomicInteger(), overCapacity = new AtomicInteger(), created = new AtomicInteger();

        ScheduledExecutorService pool = Executors.newScheduledThreadPool(48);
        for (Rider r : riders) {
            // Ping every 5 seconds, drifting slightly.
            pool.scheduleAtFixedRate(() -> {
                r.lat += (ThreadLocalRandom.current().nextDouble() - 0.5) * 0.001;
                r.lng += (ThreadLocalRandom.current().nextDouble() - 0.5) * 0.001;
                call("POST", "/api/riders/" + r.id + "/location", r.token, Map.of("lat", r.lat, "lng", r.lng));
            }, ThreadLocalRandom.current().nextInt(1000), 5000, TimeUnit.MILLISECONDS);

            pool.scheduleWithFixedDelay(() -> {
                String path = "/api/riders/" + r.id;
                JsonNode offers = call("GET", path + "/offers", r.token, null);
                if (offers != null) {
                    for (JsonNode o : offers.get("offers")) {
                        String orderId = o.get("order_id").asText();
                        if (call("POST", path + "/offers/" + o.get("offer_id").asText() + "/accept", r.token, null) == null) continue;
                        if (assignedTo.putIfAbsent(orderId, r.id) != null) doubleAssigned.incrementAndGet();
                        r.carrying.add(orderId);
                        if (r.carrying.size() > 2) overCapacity.incrementAndGet();
                    }
                }
                for (String orderId : r.carrying) {
                    // Deliver a few seconds after assignment so capacity frees up.
                    if (ThreadLocalRandom.current().nextInt(4) != 0) continue;
                    call("POST", "/api/orders/" + orderId + "/status", r.token, Map.of("status", "PICKED_UP"));
                    r.carrying.remove(orderId);
                    if (call("POST", "/api/orders/" + orderId + "/status", r.token, Map.of("status", "DELIVERED")) != null) delivered.incrementAndGet();
                }
            }, 1500 + ThreadLocalRandom.current().nextInt(1000), 1000, TimeUnit.MILLISECONDS);
        }

        ExecutorService orderPool = Executors.newFixedThreadPool(8);
        long started = System.currentTimeMillis();
        for (int i = 0; i < orderCount; i++) {
            int n = i;
            orderPool.submit(() -> {
                JsonNode customer = actors.get("customers").get(n % 50);
                String restaurantId = actors.get("restaurants").get(n % 10).get("id").asText();
                JsonNode o = call("POST", "/api/orders", customer.get("token").asText(), Map.of("restaurant_id", restaurantId, "total", 250,
                        "delivery_location", Map.of("lat", lat + (n % 17 - 8) * 0.002, "lng", lng + (n % 13 - 6) * 0.002)),
                        "Idempotency-Key", UUID.randomUUID().toString());
                if (o == null) return;
                String id = o.get("id").asText();
                if (call("POST", "/api/payments/mock/" + id + "/pay", customer.get("token").asText(), null) == null) return;
                String st = restaurantTokens.get(restaurantId);
                call("POST", "/api/orders/" + id + "/status", st, Map.of("status", "ACCEPTED"));
                if (call("POST", "/api/orders/" + id + "/status", st, Map.of("status", "READY")) != null) created.incrementAndGet();
            });
            Thread.sleep(seconds * 1000L / orderCount);
        }
        orderPool.shutdown();
        orderPool.awaitTermination(2, TimeUnit.MINUTES);
        long deadline = System.currentTimeMillis() + 120_000;
        while (delivered.get() < created.get() && System.currentTimeMillis() < deadline) Thread.sleep(1000);
        pool.shutdownNow();

        System.out.printf("orders ready: %d/%d, assigned: %d, delivered: %d, took %ds%n", created.get(), orderCount,
                assignedTo.size(), delivered.get(), (System.currentTimeMillis() - started) / 1000);
        System.out.printf("double assignments: %d, capacity violations: %d, request errors: %d %s%n",
                doubleAssigned.get(), overCapacity.get(), errors.get(), errorCodes);
        System.exit(doubleAssigned.get() == 0 && overCapacity.get() == 0 && delivered.get() == orderCount ? 0 : 1);
    }
}
