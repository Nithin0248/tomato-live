package tomato;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import tomato.core.Config;
import tomato.core.Json;

/** Starts the real app on a random port. Set TEST_DATABASE_URL / TEST_REDIS_URL to run against PostgreSQL / Redis. */
final class Harness implements AutoCloseable {
    static final double LAT = 17.7231, LNG = 83.3013;
    final App app;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    record Res(int status, JsonNode body) {}

    record Actor(String id, String token) {}

    Harness(String... overrides) throws Exception {
        Map<String, String> env = new HashMap<>();
        env.put("PORT", "0");
        env.put("EVAL_ENABLED", "true");
        env.put("RATE_LIMIT", "false");
        env.put("DATABASE_URL", System.getenv().getOrDefault("TEST_DATABASE_URL",
                "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"));
        env.put("REDIS_URL", System.getenv().getOrDefault("TEST_REDIS_URL", ""));
        for (int i = 0; i < overrides.length; i += 2) env.put(overrides[i], overrides[i + 1]);
        app = new App(new Config(env));
        // External stores are shared between tests, so start each one empty.
        app.db.tx(t -> {
            for (String table : List.of("order_events", "offers", "dispatch_jobs", "idempotency_keys", "webhook_events", "orders", "riders", "users")) {
                t.exec("DELETE FROM " + table);
            }
            return null;
        });
        app.locations.evictStale(Long.MAX_VALUE / 2);
        app.start();
    }

    Res call(String method, String path, String token, Object body, String... headers) {
        try {
            var b = HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + path))
                    .method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body instanceof String s ? s : Json.write(body)));
            if (token != null) b.header("Authorization", "Bearer " + token);
            for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
            var r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            return new Res(r.statusCode(), r.body().startsWith("{") ? Json.MAPPER.readTree(r.body()) : Json.MAPPER.createObjectNode());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    record World(List<Actor> riders, Actor restaurant, Actor customer) {}

    World world(int riders) {
        JsonNode a = call("POST", "/api/eval/actors", null, Json.obj("riders", riders, "restaurants", 1, "customers", 1,
                "near", Json.obj("lat", LAT, "lng", LNG), "rider_capacity", 2)).body();
        List<Actor> list = new ArrayList<>();
        a.get("riders").forEach(r -> list.add(actor(r)));
        return new World(list, actor(a.get("restaurants").get(0)), actor(a.get("customers").get(0)));
    }

    private static Actor actor(JsonNode n) {
        return new Actor(n.get("id").asText(), n.get("token").asText());
    }

    void ping(Actor rider, double metresNorth) {
        call("POST", "/api/riders/" + rider.id() + "/location", rider.token(), Json.obj("lat", LAT + metresNorth / 111_000, "lng", LNG));
    }

    String placeOrder(World w) {
        return call("POST", "/api/orders", w.customer().token(), Json.obj("restaurant_id", w.restaurant().id(), "total", 200),
                "Idempotency-Key", UUID.randomUUID().toString()).body().get("id").asText();
    }

    Res status(Actor who, String orderId, String status) {
        return call("POST", "/api/orders/" + orderId + "/status", who.token(), Json.obj("status", status));
    }

    String readyOrder(World w) {
        String id = placeOrder(w);
        call("POST", "/api/payments/mock/" + id + "/pay", w.customer().token(), null);
        status(w.restaurant(), id, "ACCEPTED");
        status(w.restaurant(), id, "READY");
        return id;
    }

    JsonNode offers(Actor rider) {
        return call("GET", "/api/riders/" + rider.id() + "/offers", rider.token(), null).body().get("offers");
    }

    Res accept(Actor rider, String offerId) {
        return call("POST", "/api/riders/" + rider.id() + "/offers/" + offerId + "/accept", rider.token(), null);
    }

    static <T> T await(Supplier<T> probe) {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            T value = probe.get();
            if (value != null) return value;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
        throw new AssertionError("Timed out waiting");
    }

    static <T> List<T> parallel(int times, Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(times);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>();
        for (int i = 0; i < times; i++) {
            futures.add(pool.submit(() -> {
                go.await();
                return task.call();
            }));
        }
        go.countDown();
        List<T> results = new ArrayList<>();
        for (Future<T> f : futures) results.add(f.get(60, TimeUnit.SECONDS));
        pool.shutdown();
        return results;
    }

    long count(String sql) {
        return app.db.tx(t -> t.query(sql).get(0).num("n"));
    }

    @Override
    public void close() {
        app.close();
    }
}
