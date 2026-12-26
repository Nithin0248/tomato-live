package tomato;

import static org.junit.jupiter.api.Assertions.*;
import static tomato.Harness.await;
import static tomato.Harness.parallel;

import java.util.*;
import org.junit.jupiter.api.Test;
import tomato.core.Json;
import tomato.riders.RoutePlanner;
import tomato.riders.RoutePlanner.Stop;

class ContractTest {
    @Test
    void onlyLegalTransitionsByTheRightRole() throws Exception {
        try (Harness h = new Harness()) {
            var w = h.world(0);
            String id = h.placeOrder(w);
            assertEquals("PAYMENT_REQUIRED", h.status(w.restaurant(), id, "ACCEPTED").body().at("/error/code").asText());
            assertEquals(409, h.status(w.restaurant(), id, "READY").status());
            assertEquals(403, h.status(w.customer(), id, "ACCEPTED").status());
            h.call("POST", "/api/payments/mock/" + id + "/pay", w.customer().token(), null);
            assertEquals(200, h.status(w.restaurant(), id, "ACCEPTED").status());
            assertEquals(403, h.status(w.customer(), id, "CANCELLED").status());
            var cancelled = h.status(w.restaurant(), id, "CANCELLED");
            assertEquals("REFUND_PENDING", cancelled.body().get("payment_status").asText());
            assertEquals(409, h.status(w.restaurant(), id, "READY").status());
        }
    }

    @Test
    void forgedStaleAndRepeatedWebhooksHaveNoEffect() throws Exception {
        try (Harness h = new Harness()) {
            var w = h.world(0);
            String id = h.placeOrder(w);
            byte[] raw = Json.write(Json.obj("id", "evt_1", "type", "payment.succeeded",
                    "data", Json.obj("order_id", id, "amount", 200))).getBytes();
            long now = System.currentTimeMillis() / 1000;
            String good = "t=" + now + ",v1=" + h.app.payments.sign(now, raw);
            String stale = "t=" + (now - 900) + ",v1=" + h.app.payments.sign(now - 900, raw);
            for (String bad : new String[] {null, "garbage", "t=" + now + ",v1=abcd", stale, good.replace("t=" + now, "t=" + (now + 1))}) {
                String[] headers = bad == null ? new String[0] : new String[] {"X-Signature", bad};
                assertEquals(401, h.call("POST", "/api/payments/webhook", null, new String(raw), headers).status(), "signature " + bad);
            }
            var results = parallel(10, () -> h.call("POST", "/api/payments/webhook", null, new String(raw), "X-Signature", good));
            assertTrue(results.stream().allMatch(r -> r.status() == 200));
            assertEquals(1, results.stream().filter(r -> !r.body().get("duplicate").asBoolean()).count());
            assertEquals(1, h.count("SELECT COUNT(*) AS n FROM order_events WHERE type = 'PAYMENT_SUCCEEDED'"));
        }
    }

    @Test
    void silentRidersGoOfflineAndAreNotOffered() throws Exception {
        try (Harness h = new Harness("RIDER_STALE_MS", "500")) {
            var w = h.world(1);
            h.ping(w.riders().get(0), 100);
            assertEquals(1, h.app.locations.onlineCount(System.currentTimeMillis()));
            Thread.sleep(700);
            assertEquals(0, h.app.locations.onlineCount(System.currentTimeMillis()));
            h.readyOrder(w);
            Thread.sleep(600);
            assertTrue(h.offers(w.riders().get(0)).isEmpty());
            // Keep pinging, as a real rider would, until the dispatcher retries.
            assertNotNull(await(() -> {
                h.ping(w.riders().get(0), 100);
                return h.offers(w.riders().get(0)).isEmpty() ? null : true;
            }));
        }
    }

    @Test
    void supportUsesTheRealStatusAndRespectsOwnership() throws Exception {
        try (Harness h = new Harness()) {
            var w = h.world(0);
            String id = h.readyOrder(w);
            var answer = h.call("POST", "/api/support/ask", w.customer().token(), Map.of("question", "Why is it late?", "order_id", id));
            assertEquals("READY", answer.body().get("status").asText());
            assertEquals("NO_RIDER_AVAILABLE", answer.body().at("/delay_reason/code").asText());
            var stranger = h.world(0);
            assertEquals(403, h.call("POST", "/api/support/ask", stranger.customer().token(),
                    Map.of("question", "where is it", "order_id", id)).status());
        }
    }

    @Test
    void routePlannerPicksUpBeforeDroppingOff() {
        var stops = new ArrayList<Stop>(List.of(new Stop("a", "dropoff", 0, 0.001), new Stop("a", "pickup", 0, 0.02),
                new Stop("b", "dropoff", 0, 0.03), new Stop("b", "pickup", 0, 0.01)));
        var route = RoutePlanner.plan(0, 0, stops);
        for (String order : List.of("a", "b")) {
            assertTrue(route.indexOf(new Stop(order, "pickup", 0, order.equals("a") ? 0.02 : 0.01))
                    < route.indexOf(new Stop(order, "dropoff", 0, order.equals("a") ? 0.001 : 0.03)));
        }
    }
}
