package tomato.tracking;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import tomato.core.Db;
import tomato.core.Json;
import tomato.riders.Position;

/**
 * Server-Sent Events gateway. Events are queued per subscriber and written on a separate pool,
 * so a slow client never blocks a rider ping or the dispatch worker.
 */
public final class TrackingHub implements AutoCloseable {
    private final Db db;
    private final Map<String, Set<Subscriber>> byOrder = new ConcurrentHashMap<>();
    private final ExecutorService writers = Executors.newCachedThreadPool();
    private final ExecutorService events = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor();
    private java.util.function.Function<Db.Row, Map<String, Object>> view;
    private EtaService eta;

    public TrackingHub(Db db) {
        this.db = db;
    }

    public void start(EtaService etaService, java.util.function.Function<Db.Row, Map<String, Object>> orderView) {
        this.eta = etaService;
        this.view = orderView;
        ticker.scheduleWithFixedDelay(() -> {
            for (String orderId : byOrder.keySet()) safely(() -> publishEta(orderId));
        }, 5, 5, TimeUnit.SECONDS);
    }

    public void subscribe(String orderId, OutputStream out) {
        Subscriber s = new Subscriber(orderId, out);
        byOrder.compute(orderId, (k, set) -> {
            if (set == null) set = ConcurrentHashMap.newKeySet();
            set.add(s);
            return set;
        });
        // Registered first, then snapshot, so no change can fall between the two.
        events.submit(() -> safely(() -> {
            Db.Row order = order(orderId);
            s.send(frame("snapshot", view.apply(order)));
            if (finished(order)) s.finish();
        }));
    }

    public void publishStatus(String orderId) {
        if (!byOrder.containsKey(orderId)) return;
        events.submit(() -> safely(() -> {
            Db.Row order = order(orderId);
            Map<String, Object> o = view.apply(order);
            broadcast(orderId, frame("status", Json.obj("order_id", orderId, "status", o.get("status"),
                    "payment_status", o.get("payment_status"), "rider_id", o.get("rider_id"), "eta", o.get("eta"))));
            if (finished(order)) byOrder.getOrDefault(orderId, Set.of()).forEach(Subscriber::finish);
        }));
    }

    /** Called on every ping; costs nothing when nobody is watching. */
    public void publishLocation(Position p) {
        if (byOrder.isEmpty()) return;
        events.submit(() -> safely(() -> {
            List<Db.Row> active = db.tx(t -> t.query(
                    "SELECT * FROM orders WHERE rider_id = ? AND status IN ('READY','PICKED_UP')", p.riderId()));
            for (Db.Row order : active) {
                String id = order.str("id");
                if (!byOrder.containsKey(id)) continue;
                broadcast(id, frame("rider_location", Json.obj("order_id", id, "rider_id", p.riderId(),
                        "lat", p.lat(), "lng", p.lng(), "at", java.time.Instant.ofEpochMilli(p.at()).toString(),
                        "eta", eta.estimate(order))));
            }
        }));
    }

    private void publishEta(String orderId) {
        Db.Row order = order(orderId);
        if (!finished(order)) {
            broadcast(orderId, frame("eta", Json.obj("order_id", orderId, "status", order.str("status"), "eta", eta.estimate(order))));
        }
    }

    private Db.Row order(String orderId) {
        return db.tx(t -> t.one("SELECT * FROM orders WHERE id = ?", orderId).orElseThrow());
    }

    private static boolean finished(Db.Row order) {
        String s = order.str("status");
        return s.equals("DELIVERED") || s.equals("CANCELLED");
    }

    private void broadcast(String orderId, byte[] frame) {
        byOrder.getOrDefault(orderId, Set.of()).forEach(s -> s.send(frame));
    }

    private static byte[] frame(String event, Object data) {
        return ("event: " + event + "\ndata: " + Json.write(data) + "\n\n").getBytes(StandardCharsets.UTF_8);
    }

    private static void safely(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            System.err.println("Tracking event failed: " + e);
        }
    }

    private final class Subscriber {
        private static final byte[] CLOSE = new byte[0];
        private final String orderId;
        private final OutputStream out;
        private final Queue<byte[]> queue = new ConcurrentLinkedQueue<>();
        private final AtomicBoolean draining = new AtomicBoolean();
        private volatile boolean closed;

        Subscriber(String orderId, OutputStream out) {
            this.orderId = orderId;
            this.out = out;
        }

        void send(byte[] frame) {
            if (closed) return;
            queue.add(frame);
            if (draining.compareAndSet(false, true)) writers.submit(this::drain);
        }

        void finish() {
            send(CLOSE);
        }

        private void drain() {
            try {
                for (byte[] f; (f = queue.poll()) != null; ) {
                    if (f == CLOSE) {
                        remove();
                        return;
                    }
                    out.write(f);
                    out.flush();
                }
            } catch (IOException e) {
                remove();
                return;
            } finally {
                draining.set(false);
            }
            if (!queue.isEmpty() && draining.compareAndSet(false, true)) writers.submit(this::drain);
        }

        private void remove() {
            closed = true;
            byOrder.computeIfPresent(orderId, (k, set) -> {
                set.remove(this);
                return set.isEmpty() ? null : set;
            });
            try {
                out.close();
            } catch (IOException ignored) {
                // client already gone
            }
        }
    }

    @Override
    public void close() {
        ticker.shutdownNow();
        events.shutdownNow();
        byOrder.values().forEach(set -> set.forEach(Subscriber::finish));
        writers.shutdown();
    }
}
