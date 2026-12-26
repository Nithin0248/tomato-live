package tomato.dispatch;

import java.util.*;
import java.util.concurrent.*;
import tomato.core.Db;
import tomato.riders.LocationStore;

/** Polls the durable queue and hands due jobs to a small pool. Never runs on an HTTP thread. */
public final class DispatchWorker implements AutoCloseable {
    private static final int THREADS = 4, BATCH = 200;

    private final Db db;
    private final DispatchService dispatch;
    private final LocationStore locations;
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService workers = Executors.newFixedThreadPool(THREADS);
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    public DispatchWorker(Db db, DispatchService dispatch, LocationStore locations) {
        this.db = db;
        this.dispatch = dispatch;
        this.locations = locations;
    }

    public void start() {
        poller.scheduleWithFixedDelay(this::tick, 100, 200, TimeUnit.MILLISECONDS);
    }

    private void tick() {
        try {
            long now = System.currentTimeMillis();
            List<Db.Row> due = db.tx(t -> t.query(
                    "SELECT order_id FROM dispatch_jobs WHERE run_at <= ? ORDER BY enqueued_at LIMIT " + BATCH, now));
            if (due.isEmpty()) return;
            // Surge: more orders waiting than riders online.
            long waiting = db.tx(t -> t.query("SELECT COUNT(*) AS n FROM dispatch_jobs").get(0).num("n"));
            boolean surge = waiting > locations.onlineCount(now);
            for (Db.Row row : due) {
                String orderId = row.str("order_id");
                if (!inFlight.add(orderId)) continue;
                workers.submit(() -> {
                    try {
                        dispatch.process(orderId, surge);
                    } catch (RuntimeException e) {
                        System.err.println("Dispatch failed for " + orderId + ": " + e);
                    } finally {
                        inFlight.remove(orderId);
                    }
                });
            }
        } catch (RuntimeException e) {
            // Keep polling: an uncaught exception would silently stop the schedule.
            System.err.println("Dispatch poll failed: " + e);
        }
    }

    @Override
    public void close() {
        poller.shutdownNow();
        workers.shutdown();
        try {
            workers.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
