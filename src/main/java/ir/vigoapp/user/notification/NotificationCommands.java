package ir.vigoapp.user.notification;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Stages signed IN_APP commands in the same transaction as the business operation. */
@Component
public class NotificationCommands {
    public static final String TOPIC = "notification.commands.v2";
    public static final String SIGNATURE_HEADER = "notification-signature";
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final boolean enabled;
    private final byte[] key;

    public NotificationCommands(JdbcTemplate db, ObjectMapper json,
                                @Value("${app.notification.in-app.enabled:false}") boolean enabled,
                                @Value("${app.notification.signing-key:}") String signingKey) {
        this.db = db;
        this.json = json;
        this.enabled = enabled;
        if (enabled) {
            // Validate at startup; never echo the secret (including in exception causes).
            if (signingKey == null || !signingKey.matches("[0-9a-fA-F]{2,}") || signingKey.length() % 2 != 0) {
                throw new IllegalStateException("NOTIFICATION_SIGNING_KEY must be a non-empty hexadecimal key");
            }
            this.key = HexFormat.of().parseHex(signingKey);
        } else {
            this.key = null;
        }
    }

    public boolean enabled() {
        return enabled;
    }

    /** The first publication is revision 1 across both file and dynamic deliveries. */
    public void programPublished(Long athleteId, int revision, List<String> kinds) {
        if (!enabled || athleteId == null) return;
        var labels = new ArrayList<String>();
        if (kinds.contains("WORKOUT")) labels.add("تمرینی");
        if (kinds.contains("NUTRITION")) labels.add("غذایی");
        if (kinds.contains("SUPPLEMENT")) labels.add("مکمل");
        String program = labels.isEmpty() ? "برنامه" : "برنامه " + String.join(" و ", labels);
        boolean first = revision == 1;
        enqueue(athleteId, UUID.randomUUID(), first ? "انتشار برنامه جدید" : "به‌روزرسانی برنامه",
                first ? "مربی شما " + program + " شما را منتشر کرد."
                        : "مربی شما " + program + " شما را به‌روزرسانی کرد.");
    }

    /** One command per notification and recipient, with one correlation ID for the settlement. */
    public void purchaseConfirmed(long athleteId, long coachId, String athleteName, String planTitle,
                                  boolean assessmentRequired) {
        if (!enabled) return;
        UUID correlation = UUID.randomUUID();
        String plan = named(planTitle, "برنامه");
        enqueue(athleteId, correlation, "تأیید خرید", "خرید برنامه «" + plan + "» با موفقیت انجام شد.");
        enqueue(coachId, correlation, "خرید برنامه",
                "«" + named(athleteName, "شاگرد شما") + "» برنامه «" + plan + "» را خریداری کرد.");
        if (assessmentRequired) assessmentRequested(athleteId, plan, correlation);
    }

    public void assessmentRequested(Long athleteId, String planTitle) {
        if (!enabled || athleteId == null) return;
        assessmentRequested(athleteId, named(planTitle, "برنامه"), UUID.randomUUID());
    }

    private void assessmentRequested(long athleteId, String planTitle, UUID correlation) {
        enqueue(athleteId, correlation, "درخواست ارزیابی",
                "برای آماده‌سازی برنامه «" + planTitle + "»، پس از شروع اشتراک فرم ارزیابی را تکمیل کنید.");
    }

    public void assessmentSubmitted(long coachId, long athleteId) {
        if (!enabled) return;
        String athlete = db.queryForObject("SELECT display_name FROM users WHERE id = ?", String.class, athleteId);
        enqueue(coachId, UUID.randomUUID(), "تکمیل فرم ارزیابی",
                "«" + named(athlete, "شاگرد شما") + "» فرم ارزیابی خود را تکمیل کرد.");
    }

    private void enqueue(long recipient, UUID correlation, String title, String body) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Notification outbox requires transaction");
        }
        Instant now = Instant.now();
        UUID eventId = UUID.randomUUID();
        String payload = json.writeValueAsString(Map.of(
                "event_id", eventId.toString(),
                "event_type", "NotificationRequested",
                "event_version", 2,
                "occurred_at", now.toString(),
                "producer", "user-service",
                "correlation_id", correlation.toString(),
                "data", Map.of(
                        "locale", "fa",
                        "template_id", "notification.in_app.custom.v1",
                        "template_parameters", Map.of("title", truncate(title, 200), "body", truncate(body, 256)),
                        "deliveries", List.of(Map.of("channel", "IN_APP",
                                "recipient", Map.of("user_id", Long.toString(recipient)))))));
        String signature = sign(key, payload);
        // Keep the payload and signature byte-for-byte unchanged on every relay retry.
        // Each command has its own stream; do not mutate a User account aggregate version.
        db.update("""
                INSERT INTO outbox(event_id, aggregate_id, aggregate_version, payload, occurred_at, topic,
                                   notification_signature)
                VALUES (?, ?, 1, ?, ?, ?, ?)
                """, statement -> {
            statement.setObject(1, eventId);
            statement.setString(2, eventId.toString());
            statement.setString(3, payload);
            statement.setTimestamp(4, Timestamp.from(now));
            statement.setString(5, TOPIC);
            statement.setString(6, signature);
        });
    }

    static String sign(byte[] key, String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((TOPIC + "\n" + payload).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException impossible) {
            throw new IllegalStateException("Notification signing failed");
        }
    }

    private static String named(String value, String fallback) {
        // User-entered names/titles are text, not markup. Retain Persian half-spaces.
        String clean = value == null ? "" : value.replaceAll("[\\p{Cc}<>]", " ").strip();
        return truncate(clean.isBlank() ? fallback : clean, 100);
    }

    private static String truncate(String value, int limit) {
        if (value.codePointCount(0, value.length()) <= limit) return value;
        return value.substring(0, value.offsetByCodePoints(0, limit - 1)) + "…";
    }
}
