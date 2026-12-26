package tomato.auth;

import com.fasterxml.jackson.databind.JsonNode;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import tomato.core.*;

public final class AuthService {
    private final Db db;
    private final Jwt jwt;

    public AuthService(Db db, Jwt jwt) {
        this.db = db;
        this.jwt = jwt;
    }

    public Map<String, Object> register(JsonNode body) {
        String email = Validate.text(body, 200, "email").toLowerCase(Locale.ROOT);
        if (!email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) throw ApiException.invalid("email is not valid");
        String password = Validate.text(body, 100, "password");
        if (password.length() < 8) throw ApiException.invalid("password must be at least 8 characters");
        String name = Validate.text(body, 120, "name");
        Role role = parseRole(Validate.text(body, 20, "role"));
        if (role == Role.ADMIN) throw ApiException.forbidden("Admin accounts cannot be self-registered");
        double[] at = null;
        if (role == Role.RESTAURANT || Validate.field(body, "location") != null) at = Validate.point(body.get("location"));
        int capacity = Validate.field(body, "capacity") == null ? 2 : (int) Validate.number(body, 1, 10, "capacity");
        String hash = Passwords.hash(password);
        double[] location = at;
        try {
            String id = db.tx(t -> insert(t, role, email, hash, name, location, capacity));
            return session(new Principal(id, role));
        } catch (Db.DbException e) {
            if (e.isDuplicateKey()) throw ApiException.conflict("EMAIL_TAKEN", "That email is already registered");
            throw e;
        }
    }

    public Map<String, Object> login(JsonNode body) {
        String email = Validate.text(body, 200, "email").toLowerCase(Locale.ROOT);
        String password = Validate.text(body, 100, "password");
        Db.Row user = db.tx(t -> t.one("SELECT id, role, password_hash FROM users WHERE email = ?", email)).orElse(null);
        if (user == null || !Passwords.matches(password, user.str("password_hash"))) {
            throw new ApiException(401, "BAD_CREDENTIALS", "Wrong email or password");
        }
        return session(new Principal(user.str("id"), Role.valueOf(user.str("role"))));
    }

    public void seedAdmin(String email, String password) {
        if (password.isEmpty()) return;
        db.tx(t -> {
            if (t.one("SELECT id FROM users WHERE email = ?", email).isEmpty()) {
                insert(t, Role.ADMIN, email, Passwords.hash(password), "Admin", null, 0);
            }
            return null;
        });
    }

    /** Test hook: POST /api/eval/actors. Restaurants sit exactly at "near"; customers within about 1.5 km. */
    public Map<String, Object> createEvalActors(JsonNode body) {
        int riders = count(body, "riders");
        int restaurants = count(body, "restaurants");
        int customers = count(body, "customers");
        double[] near = Validate.point(body.get("near"));
        int capacity = Validate.field(body, "rider_capacity") == null ? 2 : (int) Validate.number(body, 1, 10, "rider_capacity");
        return db.tx(t -> {
            List<Object> r = new ArrayList<>(), s = new ArrayList<>(), c = new ArrayList<>();
            for (int i = 0; i < riders; i++) {
                String id = insert(t, Role.RIDER, null, null, "Rider " + (i + 1), null, capacity);
                r.add(Json.obj("id", id, "token", jwt.issue(new Principal(id, Role.RIDER)), "capacity", capacity));
            }
            for (int i = 0; i < restaurants; i++) {
                String id = insert(t, Role.RESTAURANT, null, null, "Restaurant " + (i + 1), near, 0);
                s.add(Json.obj("id", id, "token", jwt.issue(new Principal(id, Role.RESTAURANT))));
            }
            for (int i = 0; i < customers; i++) {
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                double[] home = {near[0] + rnd.nextDouble(-0.01, 0.01), near[1] + rnd.nextDouble(-0.01, 0.01)};
                String id = insert(t, Role.CUSTOMER, null, null, "Customer " + (i + 1), home, 0);
                c.add(Json.obj("id", id, "token", jwt.issue(new Principal(id, Role.CUSTOMER))));
            }
            return Json.obj("riders", r, "restaurants", s, "customers", c);
        });
    }

    private static int count(JsonNode body, String name) {
        return Validate.field(body, name) == null ? 0 : (int) Validate.number(body, 0, 2000, name);
    }

    private static Role parseRole(String s) {
        try {
            return Role.valueOf(s.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw ApiException.invalid("role must be customer, restaurant or rider");
        }
    }

    private static String insert(Db.Tx t, Role role, String email, String hash, String name, double[] at, int capacity)
            throws SQLException {
        String id = Ids.next(role.name().substring(0, 4).toLowerCase(Locale.ROOT));
        t.exec("INSERT INTO users (id, role, email, password_hash, name, lat, lng, created_at) VALUES (?,?,?,?,?,?,?,?)",
                id, role.name(), email, hash, name, at == null ? null : at[0], at == null ? null : at[1],
                System.currentTimeMillis());
        if (role == Role.RIDER) t.exec("INSERT INTO riders (user_id, capacity, load) VALUES (?,?,0)", id, capacity);
        return id;
    }

    private Map<String, Object> session(Principal p) {
        return Json.obj("id", p.id(), "role", p.role().name().toLowerCase(Locale.ROOT), "token", jwt.issue(p));
    }
}
