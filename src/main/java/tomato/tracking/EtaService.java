package tomato.tracking;

import java.time.Instant;
import java.util.*;
import tomato.core.Config;
import tomato.core.Db;
import tomato.core.Json;
import tomato.riders.*;
import tomato.riders.RoutePlanner.Stop;

/** ETA = road distance (straight line x 1.3) at the rider's smoothed speed, plus remaining food preparation. */
public final class EtaService {
    private static final double ROAD_FACTOR = 1.3;
    private static final double STOP_SECONDS = 60, WAIT_FOR_RIDER_SECONDS = 300;

    private final Db db;
    private final Config config;
    private final LocationStore locations;

    public EtaService(Db db, Config config, LocationStore locations) {
        this.db = db;
        this.config = config;
        this.locations = locations;
    }

    /** null once the order is finished. */
    public Map<String, Object> estimate(Db.Row order) {
        String status = order.str("status");
        if (status.equals("DELIVERED") || status.equals("CANCELLED")) return null;
        long now = System.currentTimeMillis();
        long prepFrom = order.longOrNull("accepted_at") != null ? order.num("accepted_at") : now;
        double prepLeft = status.equals("PLACED") || status.equals("ACCEPTED")
                ? Math.max(0, order.num("prep_minutes") * 60.0 - (now - prepFrom) / 1000.0) : 0;

        String riderId = order.str("rider_id");
        Position rider = riderId == null ? null : locations.get(riderId, now).orElse(null);
        double seconds;
        String basis;
        if (rider == null) {
            double trip = travel(order.dbl("pickup_lat"), order.dbl("pickup_lng"),
                    order.dbl("drop_lat"), order.dbl("drop_lng"), config.defaultSpeedKmh);
            seconds = status.equals("PICKED_UP") ? trip : Math.max(prepLeft, WAIT_FOR_RIDER_SECONDS) + trip;
            basis = riderId == null ? "estimate_without_rider" : "rider_offline";
        } else {
            seconds = alongRoute(order, rider, prepLeft);
            basis = "live_rider_location";
        }
        long rounded = Math.max(0, Math.round(seconds));
        return Json.obj("seconds", rounded, "arrives_at", Instant.ofEpochMilli(now + rounded * 1000).toString(), "basis", basis);
    }

    /** Follows the rider's planned route, so a batched order's ETA includes the earlier stops. */
    private double alongRoute(Db.Row order, Position rider, double prepLeft) {
        double seconds = 0, lat = rider.lat(), lng = rider.lng();
        for (Stop s : route(rider)) {
            seconds += travel(lat, lng, s.lat(), s.lng(), rider.speedKmh());
            lat = s.lat();
            lng = s.lng();
            if (s.orderId().equals(order.str("id"))) {
                if (s.type().equals("dropoff")) return seconds;
                seconds = Math.max(seconds, prepLeft);
            }
            seconds += STOP_SECONDS;
        }
        return seconds;
    }

    public List<Stop> route(Position rider) {
        List<Db.Row> active = db.tx(t -> t.query(
                "SELECT * FROM orders WHERE rider_id = ? AND status IN ('READY','PICKED_UP')", rider.riderId()));
        List<Stop> stops = new ArrayList<>();
        for (Db.Row o : active) {
            if (o.str("status").equals("READY")) {
                stops.add(new Stop(o.str("id"), "pickup", o.dbl("pickup_lat"), o.dbl("pickup_lng")));
            }
            stops.add(new Stop(o.str("id"), "dropoff", o.dbl("drop_lat"), o.dbl("drop_lng")));
        }
        return RoutePlanner.plan(rider.lat(), rider.lng(), stops);
    }

    private static double travel(double lat1, double lng1, double lat2, double lng2, double speedKmh) {
        return Geo.km(lat1, lng1, lat2, lng2) * ROAD_FACTOR / speedKmh * 3600;
    }
}
