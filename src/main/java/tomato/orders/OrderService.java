package tomato.orders;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import tomato.auth.Principal;
import tomato.auth.Role;
import tomato.core.*;
import tomato.dispatch.DispatchService;
import tomato.tracking.EtaService;
import tomato.tracking.TrackingHub;

public final class OrderService {
    private static final BigDecimal DEFAULT_ITEM_PRICE = new BigDecimal("100.00");

    private final Db db;
    private final Config config;
    private final EtaService eta;
    private final TrackingHub hub;

    public OrderService(Db db, Config config, EtaService eta, TrackingHub hub) {
        this.db = db;
        this.config = config;
        this.eta = eta;
        this.hub = hub;
    }

    public record Created(Map<String, Object> order, boolean replayed) {}

    public Created create(Principal customer, String key, JsonNode body) {
        if (key == null || key.isBlank()) throw ApiException.invalid("Idempotency-Key header is required");
        if (key.length() > 200) throw ApiException.invalid("Idempotency-Key is too long");
        String hash = sha256(Json.canonical(body));

        Created previous = replay(customer, key, hash);
        if (previous != null) return previous;

        String restaurantId = Validate.text(body, 40, "restaurant_id", "restaurantId");
        JsonNode items = Validate.field(body, "items");
        BigDecimal total = total(items, Validate.field(body, "total"));
        String itemsJson = items == null ? "[]" : items.toString();
        if (itemsJson.length() > 4000) throw ApiException.invalid("items is too large");
        int prep = Validate.field(body, "prep_minutes") == null ? config.prepMinutes
                : (int) Validate.number(body, 0, 180, "prep_minutes");
        JsonNode drop = Validate.field(body, "delivery_location", "dropoff", "drop", "location", "deliveryLocation");

        String orderId = Ids.next("ord");
        try {
            db.tx(t -> {
                // Claim the key first: a concurrent duplicate fails here and rolls back before creating anything.
                t.exec("INSERT INTO idempotency_keys (customer_id, idem_key, request_hash, order_id) VALUES (?,?,?,?)",
                        customer.id(), key, hash, orderId);
                Db.Row restaurant = t.one("SELECT lat, lng FROM users WHERE id = ? AND role = 'RESTAURANT'", restaurantId)
                        .orElseThrow(() -> ApiException.invalid("restaurant_id does not match a restaurant"));
                double[] to;
                if (drop != null) {
                    to = Validate.point(drop);
                } else {
                    Db.Row home = t.one("SELECT lat, lng FROM users WHERE id = ?", customer.id()).orElseThrow();
                    if (home.get("lat") == null) throw ApiException.invalid("delivery_location {lat, lng} is required");
                    to = new double[] {home.dbl("lat"), home.dbl("lng")};
                }
                t.exec("INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total, items, prep_minutes,"
                                + " pickup_lat, pickup_lng, drop_lat, drop_lng, created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        orderId, customer.id(), restaurantId, "PLACED", "PENDING", total, itemsJson, prep,
                        restaurant.dbl("lat"), restaurant.dbl("lng"), to[0], to[1], System.currentTimeMillis());
                Orders.event(t, orderId, "PLACED", null);
                return null;
            });
        } catch (Db.DbException e) {
            if (!e.isDuplicateKey()) throw e;
            for (int i = 0; i < 100; i++) {
                Created winner = replay(customer, key, hash);
                if (winner != null) return winner;
                try {
                    Thread.sleep(20);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            throw ApiException.conflict("REQUEST_IN_PROGRESS", "A request with this Idempotency-Key is still running");
        }
        return new Created(get(customer, orderId), false);
    }

    private Created replay(Principal customer, String key, String hash) {
        Db.Row row = db.tx(t -> t.one("SELECT request_hash, order_id FROM idempotency_keys WHERE customer_id = ? AND idem_key = ?",
                customer.id(), key)).orElse(null);
        if (row == null) return null;
        if (!row.str("request_hash").equals(hash)) {
            throw new ApiException(422, "IDEMPOTENCY_KEY_REUSED", "This Idempotency-Key was used with a different body");
        }
        return new Created(get(customer, row.str("order_id")), true);
    }

    private static BigDecimal total(JsonNode items, JsonNode given) {
        BigDecimal sum = null;
        if (items != null) {
            if (!items.isArray() || items.isEmpty() || items.size() > 50) throw ApiException.invalid("items must be a list of 1 to 50 entries");
            BigDecimal running = BigDecimal.ZERO;
            boolean priced = false;
            for (JsonNode item : items) {
                if (!item.isObject()) throw ApiException.invalid("each item must be an object");
                int qty = Validate.field(item, "qty", "quantity") == null ? 1 : (int) Validate.number(item, 1, 100, "qty", "quantity");
                BigDecimal price = DEFAULT_ITEM_PRICE;
                if (Validate.field(item, "price") != null) {
                    priced = true;
                    Validate.number(item, 0, 100_000, "price");
                    price = item.get("price").decimalValue();
                }
                running = running.add(price.multiply(BigDecimal.valueOf(qty)));
            }
            if (priced || given == null) sum = running;
        }
        if (given != null) {
            if (!given.isNumber() || given.asDouble() <= 0 || given.asDouble() > 10_000_000) throw ApiException.invalid("total must be a positive number");
            if (sum != null && sum.compareTo(given.decimalValue()) != 0) throw ApiException.invalid("total does not match the items");
            sum = given.decimalValue();
        }
        if (sum == null || sum.signum() <= 0) throw ApiException.invalid("items or total is required");
        return sum.setScale(2, RoundingMode.HALF_UP);
    }

    /** POST /api/orders/:id/status. Runs under the order row lock, so concurrent changes are serialised. */
    public Map<String, Object> changeStatus(Principal who, String orderId, JsonNode body) {
        OrderStatus next;
        try {
            next = OrderStatus.valueOf(Validate.text(body, 20, "status").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw ApiException.invalid("status must be one of " + Arrays.toString(OrderStatus.values()));
        }
        db.tx(t -> {
            Db.Row order = Orders.lock(t, orderId);
            requireParty(who, order);
            OrderStatus current = OrderStatus.valueOf(order.str("status"));
            if (!current.canMoveTo(next)) {
                throw ApiException.conflict("ILLEGAL_TRANSITION", "Cannot move an order from " + current + " to " + next);
            }
            if (!current.allowedFor(who.role(), next)) {
                throw ApiException.forbidden("A " + who.role().name().toLowerCase(Locale.ROOT) + " cannot move this order from " + current + " to " + next);
            }
            apply(t, order, next);
            return null;
        });
        hub.publishStatus(orderId);
        return get(who, orderId);
    }

    private void apply(Db.Tx t, Db.Row order, OrderStatus next) throws SQLException {
        String id = order.str("id");
        long now = System.currentTimeMillis();
        switch (next) {
            case ACCEPTED -> {
                if (!"PAID".equals(order.str("payment_status"))) {
                    throw ApiException.conflict("PAYMENT_REQUIRED", "The order can be accepted only after payment succeeds");
                }
                t.exec("UPDATE orders SET status = 'ACCEPTED', accepted_at = ? WHERE id = ?", now, id);
            }
            case READY -> {
                t.exec("UPDATE orders SET status = 'READY', ready_at = ? WHERE id = ?", now, id);
                // Enqueue in the same transaction; the worker assigns a rider outside this HTTP request.
                DispatchService.enqueue(t, id, now);
            }
            case PICKED_UP -> {
                if (order.str("rider_id") == null) throw ApiException.conflict("NO_RIDER", "No rider is assigned yet");
                t.exec("UPDATE orders SET status = 'PICKED_UP', picked_up_at = ? WHERE id = ?", now, id);
            }
            case DELIVERED -> {
                t.exec("UPDATE orders SET status = 'DELIVERED', delivered_at = ? WHERE id = ?", now, id);
                DispatchService.release(t, order.str("rider_id"));
            }
            case CANCELLED -> {
                String payment = "PAID".equals(order.str("payment_status")) ? "REFUND_PENDING" : order.str("payment_status");
                t.exec("UPDATE orders SET status = 'CANCELLED', cancelled_at = ?, payment_status = ? WHERE id = ?", now, payment, id);
                DispatchService.cancel(t, order);
            }
            case PLACED -> throw new IllegalStateException();
        }
        Orders.event(t, id, next.name(), null);
    }

    /** Customers, restaurants and riders may only touch their own orders. */
    private static void requireParty(Principal who, Db.Row order) {
        boolean ok = switch (who.role()) {
            case ADMIN -> true;
            case CUSTOMER -> who.id().equals(order.str("customer_id"));
            case RESTAURANT -> who.id().equals(order.str("restaurant_id"));
            case RIDER -> who.id().equals(order.str("rider_id"));
        };
        if (!ok) throw ApiException.forbidden("This order does not belong to you");
    }

    public Db.Row authorise(Principal who, String orderId) {
        return db.tx(t -> {
            Db.Row order = Orders.find(t, orderId);
            boolean offered = who.role() == Role.RIDER
                    && t.one("SELECT id FROM offers WHERE order_id = ? AND rider_id = ? AND status = 'PENDING'", orderId, who.id()).isPresent();
            if (!offered) requireParty(who, order);
            return order;
        });
    }

    public Map<String, Object> get(Principal who, String orderId) {
        return view(authorise(who, orderId));
    }

    public List<Object> list(Principal who) {
        String column = switch (who.role()) {
            case CUSTOMER -> "customer_id";
            case RESTAURANT -> "restaurant_id";
            case RIDER -> "rider_id";
            case ADMIN -> null;
        };
        List<Db.Row> rows = db.tx(t -> column == null
                ? t.query("SELECT * FROM orders ORDER BY created_at DESC LIMIT 100")
                : t.query("SELECT * FROM orders WHERE " + column + " = ? ORDER BY created_at DESC LIMIT 100", who.id()));
        return rows.stream().<Object>map(this::view).toList();
    }

    public Map<String, Object> view(Db.Row o) {
        JsonNode items;
        try {
            items = Json.MAPPER.readTree(o.str("items"));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        return Json.obj(
                "id", o.str("id"), "status", o.str("status"), "total", o.get("total"),
                "payment_status", o.str("payment_status"), "customer_id", o.str("customer_id"),
                "restaurant_id", o.str("restaurant_id"), "rider_id", o.str("rider_id"), "items", items,
                "pickup", Json.obj("lat", o.dbl("pickup_lat"), "lng", o.dbl("pickup_lng")),
                "dropoff", Json.obj("lat", o.dbl("drop_lat"), "lng", o.dbl("drop_lng")),
                "eta", eta.estimate(o),
                "created_at", iso(o, "created_at"), "paid_at", iso(o, "paid_at"), "accepted_at", iso(o, "accepted_at"),
                "ready_at", iso(o, "ready_at"), "assigned_at", iso(o, "assigned_at"), "picked_up_at", iso(o, "picked_up_at"),
                "delivered_at", iso(o, "delivered_at"), "cancelled_at", iso(o, "cancelled_at"));
    }

    private static String iso(Db.Row row, String column) {
        Long ms = row.longOrNull(column);
        return ms == null ? null : Instant.ofEpochMilli(ms).toString();
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
