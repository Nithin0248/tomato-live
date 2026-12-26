package tomato.riders;

import java.util.List;
import java.util.Optional;

/** Live rider positions. A rider is online only while their last ping is newer than the stale window. */
public interface LocationStore {
    Position update(String riderId, double lat, double lng, long now);

    Optional<Position> get(String riderId, long now);

    /** Online riders within radiusKm, nearest first. */
    List<Position> nearby(double lat, double lng, double radiusKm, int limit, long now);

    int onlineCount(long now);

    /** Drops riders that have gone silent and returns their ids. */
    List<String> evictStale(long now);

    /** Smoothed speed from the previous position; ignores GPS jitter and jumps. */
    static double speed(Position previous, double lat, double lng, long now, double fallback) {
        if (previous == null) return fallback;
        double hours = (now - previous.at()) / 3_600_000.0;
        if (now - previous.at() < 1000) return previous.speedKmh();
        double observed = Geo.km(previous.lat(), previous.lng(), lat, lng) / hours;
        if (observed < 3 || observed > 70) return previous.speedKmh();
        return Math.max(8, Math.min(45, 0.7 * previous.speedKmh() + 0.3 * observed));
    }
}
