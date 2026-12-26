package tomato.riders;

import java.util.*;

/** Orders a rider's stops to minimise distance, with each pickup before its drop. */
public final class RoutePlanner {
    public record Stop(String orderId, String type, double lat, double lng) {}

    private RoutePlanner() {}

    public static List<Stop> plan(double lat, double lng, List<Stop> stops) {
        if (stops.size() > 8) return greedy(lat, lng, stops);
        List<Stop> best = new ArrayList<>();
        search(lat, lng, new ArrayList<>(stops), new ArrayList<>(), 0, new double[] {Double.MAX_VALUE}, best);
        return best;
    }

    private static void search(double lat, double lng, List<Stop> left, List<Stop> path, double km, double[] bestKm, List<Stop> best) {
        if (km >= bestKm[0]) return;
        if (left.isEmpty()) {
            bestKm[0] = km;
            best.clear();
            best.addAll(path);
            return;
        }
        for (int i = 0; i < left.size(); i++) {
            Stop s = left.get(i);
            if (blocked(s, left)) continue;
            left.remove(i);
            path.add(s);
            search(s.lat(), s.lng(), left, path, km + Geo.km(lat, lng, s.lat(), s.lng()), bestKm, best);
            path.remove(path.size() - 1);
            left.add(i, s);
        }
    }

    private static boolean blocked(Stop s, List<Stop> left) {
        return s.type().equals("dropoff")
                && left.stream().anyMatch(o -> o.type().equals("pickup") && o.orderId().equals(s.orderId()));
    }

    private static List<Stop> greedy(double lat, double lng, List<Stop> stops) {
        List<Stop> left = new ArrayList<>(stops), path = new ArrayList<>();
        while (!left.isEmpty()) {
            double fromLat = lat, fromLng = lng;
            Stop next = left.stream().filter(s -> !blocked(s, left))
                    .min(Comparator.comparingDouble(s -> Geo.km(fromLat, fromLng, s.lat(), s.lng()))).orElseThrow();
            left.remove(next);
            path.add(next);
            lat = next.lat();
            lng = next.lng();
        }
        return path;
    }
}
