package tomato.support;

import java.util.*;
import tomato.core.Db;
import tomato.core.Json;
import tomato.riders.LocationStore;

/** Deterministic delay reasons from timestamps and events, so ops can count them reliably. */
public final class DelayClassifier {
    private static final long MIN = 60_000;

    private final LocationStore locations;

    public DelayClassifier(LocationStore locations) {
        this.locations = locations;
    }

    public record Delay(String code, boolean delayed, String explanation) {
        public Map<String, Object> json() {
            return Json.obj("code", code, "delayed", delayed, "explanation", explanation);
        }
    }

    public Delay classify(Db.Row o, List<Db.Row> events) {
        long now = System.currentTimeMillis();
        String status = o.str("status");
        if (status.equals("CANCELLED")) return new Delay("CANCELLED", false, "The order was cancelled.");
        if (status.equals("DELIVERED")) {
            long taken = (o.num("delivered_at") - o.num("created_at")) / MIN;
            boolean late = taken > o.num("prep_minutes") + 30;
            return new Delay(late ? "DELIVERED_LATE" : "ON_TIME", late, "Delivered " + taken + " minutes after it was placed.");
        }
        if ("PENDING".equals(o.str("payment_status")) && now - o.num("created_at") > 2 * MIN) {
            return new Delay("AWAITING_PAYMENT", true, "We have not received a successful payment yet, so the restaurant cannot accept the order.");
        }
        if (status.equals("PLACED") && o.longOrNull("paid_at") != null && now - o.num("paid_at") > 3 * MIN) {
            return new Delay("RESTAURANT_NOT_ACCEPTING", true, "The restaurant has not accepted the order yet.");
        }
        if (status.equals("ACCEPTED") && now - o.num("accepted_at") > o.num("prep_minutes") * MIN) {
            return new Delay("KITCHEN_SLOW", true, "The kitchen is taking longer than the planned " + o.num("prep_minutes") + " minutes.");
        }
        String riderId = o.str("rider_id");
        if (status.equals("READY") && riderId == null) {
            long refused = events.stream().filter(e -> e.str("type").equals("OFFER_EXPIRED") || e.str("type").equals("OFFER_DECLINED")).count();
            boolean waiting = now - o.num("ready_at") > MIN;
            if (refused > 0) return new Delay("RIDERS_NOT_ACCEPTING", waiting, "The food is ready; " + refused + " rider offer(s) were not accepted, so we are asking others.");
            boolean offered = events.stream().anyMatch(e -> e.str("type").equals("OFFERED"));
            if (offered) return new Delay("WAITING_FOR_RIDER_REPLY", false, "The food is ready and a rider has been asked to pick it up.");
            return new Delay("NO_RIDER_AVAILABLE", waiting, "The food is ready but no free rider is nearby yet.");
        }
        if (riderId != null && locations.get(riderId, now).isEmpty()) {
            return new Delay("RIDER_OFFLINE", true, "We have lost the live location of your rider.");
        }
        if (status.equals("READY") && now - o.num("assigned_at") > 10 * MIN) {
            return new Delay("RIDER_SLOW_TO_PICKUP", true, "A rider is assigned but has not collected the order yet.");
        }
        if (status.equals("PICKED_UP") && now - o.num("picked_up_at") > 30 * MIN) {
            return new Delay("SLOW_DELIVERY", true, "The rider collected the order but the trip is taking longer than usual.");
        }
        return new Delay("ON_TIME", false, "Nothing unusual is holding up the order.");
    }
}
