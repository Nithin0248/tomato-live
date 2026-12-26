package tomato.payments;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tomato.core.*;
import tomato.orders.Orders;
import tomato.tracking.TrackingHub;

/** Signed webhook: X-Signature: t=unix-seconds,v1=hex(HMAC-SHA256(secret, t + "." + rawBody)). */
public final class PaymentService {
    private final Db db;
    private final Config config;
    private final TrackingHub hub;

    public PaymentService(Db db, Config config, TrackingHub hub) {
        this.db = db;
        this.config = config;
        this.hub = hub;
    }

    public String sign(long timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(config.webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public void verify(String header, byte[] body) {
        ApiException bad = new ApiException(401, "INVALID_SIGNATURE", "Webhook signature is missing, wrong or expired");
        if (header == null) throw bad;
        String t = null, v1 = null;
        for (String part : header.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length == 2 && kv[0].equals("t")) t = kv[1];
            if (kv.length == 2 && kv[0].equals("v1")) v1 = kv[1];
        }
        if (t == null || v1 == null || !t.matches("\\d{1,12}")) throw bad;
        long timestamp = Long.parseLong(t);
        boolean matches = MessageDigest.isEqual(
                sign(timestamp, body).getBytes(StandardCharsets.UTF_8), v1.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
        // The timestamp is part of the signed text, so an old capture cannot be replayed with a new time.
        if (!matches || Math.abs(System.currentTimeMillis() / 1000 - timestamp) > config.webhookToleranceSeconds) throw bad;
    }

    public Map<String, Object> handle(String signature, byte[] raw) {
        verify(signature, raw);
        JsonNode body = Json.parse(raw);
        String eventId = Validate.text(body, 200, "id");
        String type = Validate.text(body, 100, "type");
        if (!type.equals("payment.succeeded")) return Json.obj("received", true, "ignored", true);
        JsonNode data = body.path("data");
        String orderId = Validate.text(data, 40, "order_id");
        JsonNode amountNode = data.get("amount");
        if (amountNode == null || !amountNode.isNumber()) throw ApiException.invalid("data.amount must be a number");
        BigDecimal amount = amountNode.decimalValue();

        Map<String, Object> result;
        try {
            result = db.tx(t -> {
                Db.Row order = Orders.lock(t, orderId);
                if (t.one("SELECT id FROM webhook_events WHERE id = ?", eventId).isPresent()) {
                    return Json.obj("received", true, "duplicate", true);
                }
                if (amount.compareTo((BigDecimal) order.get("total")) != 0) {
                    throw new ApiException(422, "AMOUNT_MISMATCH", "Paid amount does not match the order total");
                }
                t.exec("INSERT INTO webhook_events (id, order_id, received_at) VALUES (?,?,?)", eventId, orderId, System.currentTimeMillis());
                if (!"PENDING".equals(order.str("payment_status"))) return Json.obj("received", true, "duplicate", true);
                boolean cancelled = "CANCELLED".equals(order.str("status"));
                t.exec("UPDATE orders SET payment_status = ?, paid_at = ? WHERE id = ?",
                        cancelled ? "REFUND_PENDING" : "PAID", System.currentTimeMillis(), orderId);
                Orders.event(t, orderId, cancelled ? "PAID_AFTER_CANCEL" : "PAYMENT_SUCCEEDED", eventId);
                return Json.obj("received", true, "duplicate", false);
            });
        } catch (Db.DbException e) {
            if (!e.isDuplicateKey()) throw e;
            return Json.obj("received", true, "duplicate", true);
        }
        hub.publishStatus(orderId);
        return result;
    }
}
