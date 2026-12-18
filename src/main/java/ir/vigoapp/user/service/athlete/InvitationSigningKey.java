package ir.vigoapp.user.service.athlete;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.util.Base64;

/** A single durable HMAC key shared by every User instance using this database. */
@Component
class InvitationSigningKey {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcTemplate db;
    private final String legacyKey;

    InvitationSigningKey(JdbcTemplate db,
                         @Value("${app.athlete-invitations.hmac-key:}") String legacyKey) {
        this.db = db;
        this.legacyKey = legacyKey;
    }

    byte[] get() {
        var existing = stored();
        if (existing != null) return existing;

        // Preserve the key if an earlier deployment explicitly configured one.
        byte[] candidate = initialKey();
        db.update("""
                INSERT INTO athlete_invitation_signing_key (id, secret)
                VALUES (1, ?) ON CONFLICT DO NOTHING
                """, candidate);
        // A concurrent first issuer may have inserted its key instead.
        var persisted = stored();
        if (persisted == null) throw new IllegalStateException("Invitation signing key unavailable");
        return persisted;
    }

    private byte[] stored() {
        return db.query("SELECT secret FROM athlete_invitation_signing_key WHERE id = 1",
                (rs, row) -> rs.getBytes(1)).stream().findFirst().orElse(null);
    }

    private byte[] initialKey() {
        if (legacyKey.isBlank()) {
            byte[] generated = new byte[32];
            RANDOM.nextBytes(generated);
            return generated;
        }

        try {
            byte[] configured = Base64.getDecoder().decode(legacyKey.strip());
            if (configured.length == 32) return configured;
        } catch (IllegalArgumentException ignored) {
            // Never include malformed secret material in an error or log.
        }
        throw new IllegalStateException("Invalid legacy invitation signing key");
    }
}
