package tomato.riders;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory spatial grid. Cells are 0.01 degrees (about 1.1 km), so a nearest-rider query only
 * looks at the cells around the pickup, and a ping is O(1) with no database write.
 */
public final class MemoryLocationStore implements LocationStore {
    private static final double CELL = 0.01;
    private final Map<String, Position> positions = new ConcurrentHashMap<>();
    private final Map<Long, Set<String>> grid = new ConcurrentHashMap<>();
    private final long staleMs;
    private final double defaultSpeed;

    public MemoryLocationStore(long staleMs, double defaultSpeed) {
        this.staleMs = staleMs;
        this.defaultSpeed = defaultSpeed;
    }

    @Override
    public Position update(String riderId, double lat, double lng, long now) {
        return positions.compute(riderId, (id, old) -> {
            long cell = cell(row(lat), row(lng));
            if (old != null && cell(row(old.lat()), row(old.lng())) != cell) removeFromGrid(old);
            grid.computeIfAbsent(cell, k -> ConcurrentHashMap.newKeySet()).add(id);
            return new Position(id, lat, lng, now, LocationStore.speed(old, lat, lng, now, defaultSpeed));
        });
    }

    @Override
    public Optional<Position> get(String riderId, long now) {
        return Optional.ofNullable(positions.get(riderId)).filter(p -> now - p.at() < staleMs);
    }

    @Override
    public List<Position> nearby(double lat, double lng, double radiusKm, int limit, long now) {
        int latSpan = (int) Math.ceil(radiusKm / 111.0 / CELL);
        int lngSpan = (int) Math.ceil(radiusKm / (111.0 * Math.max(0.1, Math.cos(Math.toRadians(lat)))) / CELL);
        record Hit(Position position, double km) {}
        List<Hit> hits = new ArrayList<>();
        for (int r = row(lat) - latSpan; r <= row(lat) + latSpan; r++) {
            for (int c = row(lng) - lngSpan; c <= row(lng) + lngSpan; c++) {
                for (String id : grid.getOrDefault(cell(r, c), Set.of())) {
                    Position p = positions.get(id);
                    if (p == null || now - p.at() >= staleMs) continue;
                    double km = Geo.km(lat, lng, p.lat(), p.lng());
                    if (km <= radiusKm) hits.add(new Hit(p, km));
                }
            }
        }
        hits.sort(Comparator.comparingDouble(Hit::km));
        return hits.stream().limit(limit).map(Hit::position).toList();
    }

    @Override
    public int onlineCount(long now) {
        return (int) positions.values().stream().filter(p -> now - p.at() < staleMs).count();
    }

    @Override
    public List<String> evictStale(long now) {
        List<String> gone = new ArrayList<>();
        for (String id : positions.keySet()) {
            positions.computeIfPresent(id, (k, p) -> {
                if (now - p.at() < staleMs) return p;
                removeFromGrid(p);
                gone.add(k);
                return null;
            });
        }
        return gone;
    }

    private void removeFromGrid(Position p) {
        Set<String> members = grid.get(cell(row(p.lat()), row(p.lng())));
        if (members != null) members.remove(p.riderId());
    }

    private static int row(double degrees) {
        return (int) Math.floor(degrees / CELL);
    }

    private static long cell(int r, int c) {
        return ((long) r << 32) ^ (c & 0xffffffffL);
    }
}
