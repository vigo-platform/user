package ir.vigoapp.user.service.athlete;

import ir.vigoapp.user.entity.athlete.AthleteInvitation;
import ir.vigoapp.user.outbox.OutboxWriter;
import ir.vigoapp.user.service.Identifiers;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;

@Component
@RequiredArgsConstructor
class InvitationMail {
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();
    private final OutboxWriter outbox;
    private final InvitationSigningKey signingKey;

    String newCode() {
        var code = new StringBuilder(5);
        for (int i = 0; i < 5; i++) code.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        return code.toString();
    }

    String digest(String email, String code) {
        return issueDigests(code).forEmail(email);
    }

    CodeDigests issueDigests(String code) {
        return new CodeDigests(code, signingKey.get());
    }

    // Validation must not initialize a key on an empty database.
    CodeDigests lookupDigests(String code) {
        byte[] key = signingKey.stored();
        return key == null ? null : new CodeDigests(code, key);
    }

    static final class CodeDigests {
        private final String code;
        private final byte[] key;

        private CodeDigests(String code, byte[] key) {
            this.code = code;
            this.key = key;
        }

        String forEmail(String email) {
            return digest(email + "\n" + code, key);
        }

        String lookup() {
            // Separate domain from the original email-bound HMAC.
            return digest("athlete-invitation-code\n" + code, key);
        }

        boolean matchesLegacy(AthleteInvitation invite) {
            return forEmail(invite.getEmail()).equals(invite.getCodeHmac());
        }
    }

    private static String digest(String value, byte[] key) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Invitation signing unavailable");
        }
    }

    String requireDeliverable(String email) {
        String normalized = Identifiers.email(email);
        String localPart = normalized.substring(0, normalized.indexOf('@'));
        // Notification accepts a single strict mailbox; reject malformed dot-atoms here.
        if (localPart.length() > 64 || localPart.startsWith(".")
                || localPart.endsWith(".") || localPart.contains("..")) {
            throw new IllegalArgumentException("Invalid invitation email");
        }
        return normalized;
    }

    void queue(AthleteInvitation invite, String code) {
        outbox.emit(invite.getStreamId(), invite.getGeneration(), "AthleteInvitationRequested", 1, Map.of(
                "invitation_id", invite.getId(),
                "generation", invite.getGeneration(),
                "email", invite.getEmail(),
                "code", code,
                "expires_at", invite.getExpiresAt().toString()));
    }
}
