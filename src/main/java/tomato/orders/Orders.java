package tomato.orders;

import java.sql.SQLException;
import tomato.core.ApiException;
import tomato.core.Db;

/** Shared order queries. Every writer locks the order row first, which gives one consistent lock order. */
public final class Orders {
    private Orders() {}

    public static Db.Row lock(Db.Tx t, String orderId) throws SQLException {
        return t.one("SELECT * FROM orders WHERE id = ? FOR UPDATE", orderId)
                .orElseThrow(() -> ApiException.notFound("Order"));
    }

    public static Db.Row find(Db.Tx t, String orderId) throws SQLException {
        return t.one("SELECT * FROM orders WHERE id = ?", orderId).orElseThrow(() -> ApiException.notFound("Order"));
    }

    public static void event(Db.Tx t, String orderId, String type, String detail) throws SQLException {
        t.exec("INSERT INTO order_events (order_id, type, detail, at) VALUES (?,?,?,?)",
                orderId, type, detail, System.currentTimeMillis());
    }
}
