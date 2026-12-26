package tomato.riders;

import java.util.*;

/** Redis GEO for positions, a sorted set of last-ping times for offline detection. Shared by all instances. */
public final class RedisLocationStore implements LocationStore {
    private static final String GEO = "tomato:riders:geo", SEEN = "tomato:riders:seen", POS = "tomato:riders:pos";
    private final RedisClient redis;
    private final long staleMs;
    private final double defaultSpeed;

    public RedisLocationStore(String url, long staleMs, double defaultSpeed) {
        this.redis = new RedisClient(url);
        this.staleMs = staleMs;
        this.defaultSpeed = defaultSpeed;
    }

    @Override
    public Position update(String riderId, double lat, double lng, long now) {
        Position old = parse(riderId, (String) redis.call("HGET", POS, riderId));
        Position p = new Position(riderId, lat, lng, now, LocationStore.speed(old, lat, lng, now, defaultSpeed));
        redis.call("GEOADD", GEO, Double.toString(lng), Double.toString(lat), riderId);
        redis.call("HSET", POS, riderId, lat + "," + lng + "," + now + "," + p.speedKmh());
        redis.call("ZADD", SEEN, Long.toString(now), riderId);
        return p;
    }

    @Override
    public Optional<Position> get(String riderId, long now) {
        return Optional.ofNullable(parse(riderId, (String) redis.call("HGET", POS, riderId)))
                .filter(p -> now - p.at() < staleMs);
    }

    @Override
    public List<Position> nearby(double lat, double lng, double radiusKm, int limit, long now) {
        // Ask for extra results because some may be stale and not yet evicted.
        List<?> ids = (List<?>) redis.call("GEOSEARCH", GEO, "FROMLONLAT", Double.toString(lng), Double.toString(lat),
                "BYRADIUS", Double.toString(radiusKm), "km", "ASC", "COUNT", Integer.toString(limit * 2));
        List<Position> result = new ArrayList<>();
        for (Object id : ids) {
            if (result.size() >= limit) break;
            get((String) id, now).ifPresent(result::add);
        }
        return result;
    }

    @Override
    public int onlineCount(long now) {
        return ((Long) redis.call("ZCOUNT", SEEN, "(" + (now - staleMs), "+inf")).intValue();
    }

    @Override
    public List<String> evictStale(long now) {
        List<?> ids = (List<?>) redis.call("ZRANGEBYSCORE", SEEN, "-inf", Long.toString(now - staleMs));
        List<String> gone = new ArrayList<>();
        for (Object o : ids) {
            String id = (String) o;
            redis.call("ZREM", GEO, id);
            redis.call("HDEL", POS, id);
            redis.call("ZREM", SEEN, id);
            gone.add(id);
        }
        return gone;
    }

    private static Position parse(String id, String value) {
        if (value == null) return null;
        String[] f = value.split(",");
        return new Position(id, Double.parseDouble(f[0]), Double.parseDouble(f[1]), Long.parseLong(f[2]), Double.parseDouble(f[3]));
    }
}
