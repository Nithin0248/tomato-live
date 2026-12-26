package tomato.dispatch;

import java.sql.SQLException;
import java.util.*;
import tomato.core.*;
import tomato.orders.Orders;
import tomato.riders.Geo;
import tomato.riders.LocationStore;
import tomato.riders.Position;
import tomato.tracking.TrackingHub;

/**
 * How double assignment is prevented:
 *  1. Every change to an order's assignment happens while holding that order's row lock.
 *  2. offers.pending_order is UNIQUE, so an order has at most one live offer.
 *  3. Capacity is reserved when the offer is made, with a single conditional UPDATE
 *     (load = load + 1 WHERE load &lt; capacity). Zero rows updated means the rider is full.
 *  4. A CHECK constraint on riders.load backs that up.
 * The database enforces all of this, so it holds with several workers or several app instances.
 */
public final class DispatchService {
    private static final long RETRY_MS = 2000;

    private final Db db;
    private final Config config;
    private final LocationStore locations;
    private final TrackingHub hub;

    public DispatchService(Db db, Config config, LocationStore locations, TrackingHub hub) {
        this.db = db;
        this.config = config;
        this.locations = locations;
        this.hub = hub;
    }

    // ---- queue operations, called inside the caller's transaction ----

    public static void enqueue(Db.Tx t, String orderId, long now) throws SQLException {
        t.exec("INSERT INTO dispatch_jobs (order_id, run_at, round, enqueued_at) VALUES (?,?,0,?)", orderId, now, now);
    }

    public static void release(Db.Tx t, String riderId) throws SQLException {
        if (riderId != null) t.exec("UPDATE riders SET load = load - 1 WHERE user_id = ? AND load > 0", riderId);
    }

    /** Frees whatever the cancelled order was holding. The caller holds the order lock. */
    public static void cancel(Db.Tx t, Db.Row order) throws SQLException {
        String id = order.str("id");
        Db.Row offer = t.one("SELECT id, rider_id FROM offers WHERE pending_order = ?", id).orElse(null);
        if (offer != null) {
            close(t, offer.str("id"), "CANCELLED");
            release(t, offer.str("rider_id"));
        }
        release(t, order.str("rider_id"));
        t.exec("DELETE FROM dispatch_jobs WHERE order_id = ?", id);
    }

    private static void close(Db.Tx t, String offerId, String status) throws SQLException {
        t.exec("UPDATE offers SET status = ?, pending_order = NULL, responded_at = ? WHERE id = ?",
                status, System.currentTimeMillis(), offerId);
    }

    private static void expire(Db.Tx t, Db.Row offer, String status) throws SQLException {
        close(t, offer.str("id"), status);
        release(t, offer.str("rider_id"));
        t.exec("UPDATE dispatch_jobs SET run_at = ? WHERE order_id = ?", System.currentTimeMillis(), offer.str("order_id"));
        Orders.event(t, offer.str("order_id"), "OFFER_" + status, offer.str("rider_id"));
    }

    // ---- worker ----

    /** Processes one due job. Each step is its own transaction so a job never holds two riders' locks. */
    public void process(String orderId, boolean surge) {
        boolean expired = db.tx(t -> {
            Db.Row job = lockJob(t, orderId);
            if (job == null) return false;
            Db.Row offer = t.one("SELECT * FROM offers WHERE pending_order = ?", orderId).orElse(null);
            if (offer == null) return false;
            if (offer.num("expires_at") > System.currentTimeMillis()) {
                t.exec("UPDATE dispatch_jobs SET run_at = ? WHERE order_id = ?", offer.num("expires_at"), orderId);
                return false;
            }
            expire(t, offer, "EXPIRED");
            return true;
        });
        String offeredTo = db.tx(t -> offerNext(t, orderId, surge));
        if (expired || offeredTo != null) hub.publishStatus(orderId);
    }

    /** Locks the order and returns its job if it still needs work and is due. */
    private Db.Row lockJob(Db.Tx t, String orderId) throws SQLException {
        Db.Row order = Orders.lock(t, orderId);
        if (!"READY".equals(order.str("status")) || order.str("rider_id") != null) {
            t.exec("DELETE FROM dispatch_jobs WHERE order_id = ?", orderId);
            return null;
        }
        Db.Row job = t.one("SELECT * FROM dispatch_jobs WHERE order_id = ?", orderId).orElse(null);
        return job == null || job.num("run_at") > System.currentTimeMillis() ? null : job;
    }

    private String offerNext(Db.Tx t, String orderId, boolean surge) throws SQLException {
        Db.Row job = lockJob(t, orderId);
        if (job == null || t.one("SELECT id FROM offers WHERE pending_order = ?", orderId).isPresent()) return null;
        Db.Row order = Orders.find(t, orderId);
        long now = System.currentTimeMillis();
        int round = (int) job.num("round");

        Set<String> tried = new HashSet<>();
        for (Db.Row r : t.query("SELECT rider_id FROM offers WHERE order_id = ? AND round = ?", orderId, round)) {
            tried.add(r.str("rider_id"));
        }
        double radius = surge ? config.radiusKm * 1.6 : config.radiusKm;
        List<Position> near = locations.nearby(order.dbl("pickup_lat"), order.dbl("pickup_lng"), radius, 200, now);

        for (String riderId : rank(t, order, near, tried, surge)) {
            if (t.exec("UPDATE riders SET load = load + 1 WHERE user_id = ? AND load < capacity", riderId) != 1) continue;
            long expiresAt = now + config.offerTimeoutMs;
            t.exec("INSERT INTO offers (id, order_id, rider_id, status, round, pending_order, created_at, expires_at)"
                    + " VALUES (?,?,?,'PENDING',?,?,?,?)", Ids.next("off"), orderId, riderId, round, orderId, now, expiresAt);
            t.exec("UPDATE dispatch_jobs SET run_at = ? WHERE order_id = ?", expiresAt, orderId);
            Orders.event(t, orderId, "OFFERED", riderId);
            return riderId;
        }
        // Nobody available. If everyone nearby has already had a turn, start a new round.
        boolean exhausted = !tried.isEmpty() && near.stream().allMatch(p -> tried.contains(p.riderId()));
        t.exec("UPDATE dispatch_jobs SET run_at = ?, round = ? WHERE order_id = ?",
                now + RETRY_MS, exhausted ? round + 1 : round, orderId);
        return null;
    }

    /**
     * Nearest first, with two adjustments. A rider already collecting from the same place and heading
     * the same way is preferred (batching). A busy rider on a different route is used only after free
     * riders, unless demand exceeds supply (surge), when distance decides.
     */
    private List<String> rank(Db.Tx t, Db.Row order, List<Position> near, Set<String> tried, boolean surge) throws SQLException {
        Map<String, List<Db.Row>> carrying = new HashMap<>();
        for (Db.Row r : t.query("SELECT rider_id, status, pickup_lat, pickup_lng, drop_lat, drop_lng FROM orders"
                + " WHERE rider_id IS NOT NULL AND status IN ('READY','PICKED_UP')")) {
            carrying.computeIfAbsent(r.str("rider_id"), k -> new ArrayList<>()).add(r);
        }
        record Scored(String riderId, double score) {}
        List<Scored> scored = new ArrayList<>();
        for (Position p : near) {
            if (tried.contains(p.riderId())) continue;
            double score = Geo.km(order.dbl("pickup_lat"), order.dbl("pickup_lng"), p.lat(), p.lng());
            List<Db.Row> current = carrying.get(p.riderId());
            if (current != null) {
                boolean sameRoute = current.stream().allMatch(c -> "READY".equals(c.str("status"))
                        && Geo.km(c.dbl("pickup_lat"), c.dbl("pickup_lng"), order.dbl("pickup_lat"), order.dbl("pickup_lng")) < 0.5
                        && Geo.km(c.dbl("drop_lat"), c.dbl("drop_lng"), order.dbl("drop_lat"), order.dbl("drop_lng")) < 2.5);
                score += sameRoute ? -1.5 : surge ? 0 : 50;
            }
            scored.add(new Scored(p.riderId(), score));
        }
        scored.sort(Comparator.comparingDouble(Scored::score));
        return scored.stream().map(Scored::riderId).toList();
    }

    // ---- rider actions ----

    public List<Object> pendingOffers(String riderId) {
        long now = System.currentTimeMillis();
        List<Db.Row> rows = db.tx(t -> t.query("SELECT id, order_id, expires_at FROM offers"
                + " WHERE rider_id = ? AND status = 'PENDING' AND expires_at > ? ORDER BY created_at", riderId, now));
        return rows.stream().<Object>map(r -> Json.obj("offer_id", r.str("id"), "order_id", r.str("order_id"),
                "expires_at", java.time.Instant.ofEpochMilli(r.num("expires_at")).toString())).toList();
    }

    public Map<String, Object> accept(String riderId, String offerId) {
        String orderId = orderOf(riderId, offerId);
        // A late accept must still commit the expiry, so report it as a result and throw afterwards.
        String problem = db.tx(t -> {
            Db.Row order = Orders.lock(t, orderId);
            Db.Row offer = t.one("SELECT * FROM offers WHERE id = ?", offerId).orElseThrow();
            if ("ACCEPTED".equals(offer.str("status")) && riderId.equals(order.str("rider_id"))) return null;
            if (!"PENDING".equals(offer.str("status"))) return "OFFER_" + offer.str("status");
            if (offer.num("expires_at") <= System.currentTimeMillis()) {
                expire(t, offer, "EXPIRED");
                return "OFFER_EXPIRED";
            }
            if (!"READY".equals(order.str("status")) || order.str("rider_id") != null) return "ORDER_UNAVAILABLE";
            close(t, offerId, "ACCEPTED");
            t.exec("UPDATE orders SET rider_id = ?, assigned_at = ? WHERE id = ?", riderId, System.currentTimeMillis(), orderId);
            t.exec("DELETE FROM dispatch_jobs WHERE order_id = ?", orderId);
            Orders.event(t, orderId, "RIDER_ASSIGNED", riderId);
            return null;
        });
        if (problem != null) throw ApiException.conflict(problem, "This offer can no longer be accepted");
        hub.publishStatus(orderId);
        return Json.obj("offer_id", offerId, "order_id", orderId, "rider_id", riderId, "status", "ACCEPTED");
    }

    public Map<String, Object> decline(String riderId, String offerId) {
        String orderId = orderOf(riderId, offerId);
        db.tx(t -> {
            Orders.lock(t, orderId);
            Db.Row offer = t.one("SELECT * FROM offers WHERE id = ?", offerId).orElseThrow();
            if (!"PENDING".equals(offer.str("status"))) {
                throw ApiException.conflict("OFFER_" + offer.str("status"), "This offer is already closed");
            }
            expire(t, offer, "DECLINED");
            return null;
        });
        return Json.obj("offer_id", offerId, "status", "DECLINED");
    }

    private String orderOf(String riderId, String offerId) {
        return db.tx(t -> t.one("SELECT order_id FROM offers WHERE id = ? AND rider_id = ?", offerId, riderId))
                .map(r -> r.str("order_id")).orElseThrow(() -> ApiException.notFound("Offer"));
    }
}
