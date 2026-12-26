package tomato.api;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Token bucket per key. In-memory, so the limit is per app instance. */
public final class RateLimiter {
    private static final class Bucket {
        double tokens;
        long at;
    }

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    public boolean allow(String key, double perSecond, double burst) {
        if (buckets.size() > 50_000) buckets.clear();
        Bucket b = buckets.computeIfAbsent(key, k -> {
            Bucket n = new Bucket();
            n.tokens = burst;
            n.at = System.nanoTime();
            return n;
        });
        synchronized (b) {
            long now = System.nanoTime();
            b.tokens = Math.min(burst, b.tokens + (now - b.at) / 1e9 * perSecond);
            b.at = now;
            if (b.tokens < 1) return false;
            b.tokens--;
            return true;
        }
    }
}
