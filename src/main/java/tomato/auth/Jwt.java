package tomato.auth;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tomato.core.ApiException;
import tomato.core.Json;

/** HS256 JSON Web Tokens. The algorithm is fixed here and never read from the token. */
public final class Jwt {
    private static final long TTL_SECONDS = 24 * 3600;
    private static final Base64.Encoder ENC = Base64.getUrlEncoder().withoutPadding();
    private final byte[] secret;

    public Jwt(String secret) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    public String issue(Principal p) {
        long now = System.currentTimeMillis() / 1000;
        String head = encode(Json.write(Json.obj("alg", "HS256", "typ", "JWT")));
        String body = encode(Json.write(Json.obj("sub", p.id(), "role", p.role().name(), "iat", now, "exp", now + TTL_SECONDS)));
        return head + "." + body + "." + ENC.encodeToString(sign(head + "." + body));
    }

    public Principal verify(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3) throw unauthorized();
            byte[] given = Base64.getUrlDecoder().decode(parts[2]);
            if (!MessageDigest.isEqual(given, sign(parts[0] + "." + parts[1]))) throw unauthorized();
            JsonNode claims = Json.parse(Base64.getUrlDecoder().decode(parts[1]));
            if (claims.path("exp").asLong() < System.currentTimeMillis() / 1000) throw unauthorized();
            return new Principal(claims.path("sub").asText(), Role.valueOf(claims.path("role").asText()));
        } catch (IllegalArgumentException e) {
            throw unauthorized();
        }
    }

    public static ApiException unauthorized() {
        return new ApiException(401, "UNAUTHORIZED", "A valid Bearer token is required");
    }

    private static String encode(String s) {
        return ENC.encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private byte[] sign(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
