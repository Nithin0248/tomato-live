package tomato.core;

import java.util.Map;
import java.util.UUID;

/** All settings come from environment variables; every one has a default for local use. */
public final class Config {
    public final int port;
    public final String databaseUrl, databaseUser, databasePassword, redisUrl;
    public final String jwtSecret, webhookSecret, adminEmail, adminPassword;
    public final boolean evalEnabled, rateLimit;
    public final double radiusKm, defaultSpeedKmh;
    public final long offerTimeoutMs, riderStaleMs;
    public final int prepMinutes, webhookToleranceSeconds;
    public final String llmApiKey, llmBaseUrl, llmModel;

    public Config(Map<String, String> env) {
        port = Integer.parseInt(get(env, "PORT", "8080"));
        String[] db = databaseSettings(env);
        databaseUrl = db[0];
        databaseUser = db[1];
        databasePassword = db[2];
        redisUrl = get(env, "REDIS_URL", "");
        jwtSecret = get(env, "JWT_SECRET", UUID.randomUUID().toString() + UUID.randomUUID());
        webhookSecret = get(env, "WEBHOOK_SECRET", "whsec_aiopen_r2_test");
        adminEmail = get(env, "ADMIN_EMAIL", "admin@tomato.local");
        adminPassword = get(env, "ADMIN_PASSWORD", "");
        evalEnabled = Boolean.parseBoolean(get(env, "EVAL_ENABLED", "false"));
        rateLimit = Boolean.parseBoolean(get(env, "RATE_LIMIT", "true"));
        radiusKm = Double.parseDouble(get(env, "DISPATCH_RADIUS_KM", "5"));
        defaultSpeedKmh = Double.parseDouble(get(env, "RIDER_SPEED_KMH", "20"));
        offerTimeoutMs = Long.parseLong(get(env, "OFFER_TIMEOUT_MS", "30000"));
        riderStaleMs = Long.parseLong(get(env, "RIDER_STALE_MS", "60000"));
        prepMinutes = Integer.parseInt(get(env, "PREP_MINUTES", "15"));
        webhookToleranceSeconds = Integer.parseInt(get(env, "WEBHOOK_TOLERANCE_SECONDS", "300"));
        llmApiKey = get(env, "LLM_API_KEY", "");
        llmBaseUrl = get(env, "LLM_BASE_URL", "https://api.groq.com/openai/v1");
        llmModel = get(env, "LLM_MODEL", "openai/gpt-oss-120b");
    }

    private static String get(Map<String, String> env, String key, String fallback) {
        String v = env.get(key);
        return v == null || v.isBlank() ? fallback : v.trim();
    }

    /** Accepts a JDBC URL or the postgres://user:pass@host/db form that hosting providers hand out. */
    private static String[] databaseSettings(Map<String, String> env) {
        String url = get(env, "DATABASE_URL", "jdbc:h2:mem:tomato;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        String user = get(env, "DATABASE_USER", "");
        String password = get(env, "DATABASE_PASSWORD", "");
        if (url.startsWith("postgres://") || url.startsWith("postgresql://")) {
            java.net.URI u = java.net.URI.create(url);
            if (u.getUserInfo() != null) {
                String[] parts = u.getUserInfo().split(":", 2);
                user = parts[0];
                password = parts.length > 1 ? parts[1] : "";
            }
            url = "jdbc:postgresql://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "") + u.getPath()
                    + (u.getQuery() == null ? "" : "?" + u.getQuery());
        }
        return new String[] {url, user, password};
    }
}
