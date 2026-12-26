package tomato;

import static org.junit.jupiter.api.Assertions.*;
import static tomato.Harness.await;
import static tomato.Harness.parallel;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DispatchRaceTest {
    @Test
    void manyWorkersOnTheSameOrdersNeverDoubleOfferOrExceedCapacity() throws Exception {
        try (Harness h = new Harness()) {
            var w = h.world(10);
            w.riders().forEach(r -> h.ping(r, 100));
            List<String> orders = new ArrayList<>();
            for (int i = 0; i < 40; i++) orders.add(h.readyOrder(w));
            AtomicInteger next = new AtomicInteger();
            // 32 threads hammer the dispatcher directly, on top of the background worker.
            parallel(32, () -> {
                for (int i; (i = next.getAndIncrement()) < 400; ) h.app.dispatch.process(orders.get(i % 40), i % 2 == 0);
                return null;
            });
            await(() -> h.count("SELECT COUNT(*) AS n FROM offers WHERE status = 'PENDING'") == 20 ? true : null);
            assertEquals(0, h.count("SELECT COUNT(*) AS n FROM riders WHERE load > capacity"));
            assertEquals(20, h.count("SELECT SUM(load) AS n FROM riders"));
            assertEquals(20, h.count("SELECT COUNT(DISTINCT order_id) AS n FROM offers WHERE status = 'PENDING'"));
        }
    }

    @Test
    void parallelAcceptsAssignTheOrderOnce() throws Exception {
        try (Harness h = new Harness()) {
            var w = h.world(2);
            h.ping(w.riders().get(0), 50);
            String order = h.readyOrder(w);
            var rider = w.riders().get(0);
            String offer = await(() -> h.offers(rider).isEmpty() ? null : h.offers(rider).get(0).get("offer_id").asText());
            assertEquals(404, h.accept(w.riders().get(1), offer).status(), "another rider cannot take the offer");
            parallel(20, () -> h.accept(rider, offer));
            assertEquals(1, h.count("SELECT COUNT(*) AS n FROM order_events WHERE type = 'RIDER_ASSIGNED'"));
            assertEquals(1, h.count("SELECT SUM(load) AS n FROM riders"));
            assertEquals(rider.id(), h.call("GET", "/api/orders/" + order, w.customer().token(), null).body().get("rider_id").asText());
        }
    }

    @Test
    void lateAcceptIsRejectedAndTheNextRiderIsOffered() throws Exception {
        try (Harness h = new Harness("OFFER_TIMEOUT_MS", "700")) {
            var w = h.world(2);
            var near = w.riders().get(0);
            var far = w.riders().get(1);
            h.ping(near, 100);
            h.ping(far, 900);
            h.readyOrder(w);
            String offer = await(() -> h.offers(near).isEmpty() ? null : h.offers(near).get(0).get("offer_id").asText());
            assertTrue(h.offers(far).isEmpty(), "nearest rider is asked first");
            JsonNode second = await(() -> h.offers(far).isEmpty() ? null : h.offers(far).get(0));
            var late = h.accept(near, offer);
            assertEquals(409, late.status());
            assertEquals("OFFER_EXPIRED", late.body().at("/error/code").asText());
            assertEquals(200, h.accept(far, second.get("offer_id").asText()).status());
            assertEquals(1, h.count("SELECT SUM(load) AS n FROM riders"));
        }
    }

    @Test
    void acceptRacingCancelLeavesNoCapacityBehind() throws Exception {
        try (Harness h = new Harness()) {
            var w = h.world(5);
            w.riders().forEach(r -> h.ping(r, 100));
            for (int i = 0; i < 15; i++) {
                String order = h.readyOrder(w);
                var holder = await(() -> w.riders().stream().filter(r -> !h.offers(r).isEmpty()).findFirst().orElse(null));
                String offer = h.offers(holder).get(0).get("offer_id").asText();
                AtomicInteger turn = new AtomicInteger();
                parallel(2, () -> turn.getAndIncrement() == 0 ? h.accept(holder, offer) : h.status(w.restaurant(), order, "CANCELLED"));
                assertEquals(0, h.count("SELECT SUM(load) AS n FROM riders"), "round " + i);
            }
        }
    }

    @Test
    void sameIdempotencyKeyInParallelCreatesOneOrder() throws Exception {
        try (Harness h = new Harness()) {
            var w = h.world(0);
            var body = Map.of("restaurant_id", w.restaurant().id(), "total", 99);
            var results = parallel(20, () -> h.call("POST", "/api/orders", w.customer().token(), body, "Idempotency-Key", "same"));
            assertEquals(1, results.stream().map(r -> r.body().path("id").asText()).distinct().count());
            assertEquals(1, results.stream().filter(r -> r.status() == 201).count());
            assertEquals(1, h.count("SELECT COUNT(*) AS n FROM orders"));
        }
    }
}
