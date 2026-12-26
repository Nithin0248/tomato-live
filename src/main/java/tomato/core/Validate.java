package tomato.core;

import com.fasterxml.jackson.databind.JsonNode;

public final class Validate {
    private Validate() {}

    /** First of the given field names that is present, so both restaurant_id and restaurantId work. */
    public static JsonNode field(JsonNode body, String... names) {
        for (String n : names) {
            JsonNode v = body.get(n);
            if (v != null && !v.isNull()) return v;
        }
        return null;
    }

    public static String text(JsonNode body, int max, String... names) {
        JsonNode v = field(body, names);
        if (v == null || !v.isTextual() || v.asText().isBlank()) throw ApiException.invalid(names[0] + " is required");
        if (v.asText().length() > max) throw ApiException.invalid(names[0] + " is too long (max " + max + ")");
        return v.asText().trim();
    }

    public static double number(JsonNode body, double min, double max, String... names) {
        JsonNode v = field(body, names);
        if (v == null || !v.isNumber()) throw ApiException.invalid(names[0] + " must be a number");
        double d = v.asDouble();
        if (!(d >= min && d <= max)) throw ApiException.invalid(names[0] + " must be between " + min + " and " + max);
        return d;
    }

    /** Returns {lat, lng}. */
    public static double[] point(JsonNode body) {
        if (body == null || !body.isObject()) throw ApiException.invalid("A location object {lat, lng} is required");
        return new double[] {number(body, -85, 85, "lat", "latitude"), number(body, -180, 180, "lng", "lon", "longitude")};
    }
}
