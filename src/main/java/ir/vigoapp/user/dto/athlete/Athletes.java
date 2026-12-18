package ir.vigoapp.user.dto.athlete;

import com.fasterxml.jackson.annotation.JsonInclude;
import ir.vigoapp.user.domain.athlete.*;
import ir.vigoapp.user.entity.UserAccount;
import jakarta.validation.constraints.NotBlank;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.Set;

public final class Athletes {
    private Athletes() {}

    public record LookupRequest(@NotBlank String email) {}

    public record Add(String firstName, String lastName, String email, String phoneNumber,
                      String description, boolean sendInvitation) {
        public static Add from(ObjectNode body) {
            requireFields(body, Set.of("firstName", "lastName", "email", "phoneNumber", "description", "sendInvitation"));
            if (!body.path("sendInvitation").isBoolean()) throw new IllegalArgumentException();
            return new Add(text(body, "firstName"), text(body, "lastName"), text(body, "email"),
                    text(body, "phoneNumber"), text(body, "description"), body.get("sendInvitation").booleanValue());
        }
    }

    /** PATCH must distinguish an absent attribute from an explicit null. */
    public record Edit(ObjectNode body) {
        public Edit {
            requireFields(body, Set.of("firstName", "lastName", "email", "phoneNumber", "description"));
            body.propertyNames().forEach(key -> text(body, key));
        }

        public boolean has(String key) { return body.has(key); }
        public String value(String key) { return text(body, key); }
        public boolean changesIdentity() { return body.size() > (has("description") ? 1 : 0); }
    }

    private static void requireFields(ObjectNode body, Set<String> allowed) {
        if (body.isEmpty() || !allowed.containsAll(body.propertyNames())) throw new IllegalArgumentException();
    }

    private static String text(ObjectNode body, String key) {
        var value = body.get(key);
        if (value == null || value.isNull()) return null;
        if (!value.isString()) throw new IllegalArgumentException();
        return value.stringValue();
    }

    public record Account(long id, String firstName, String lastName, String email, String phoneNumber) {
        public static Account of(UserAccount user) {
            return new Account(user.getId(), user.getFirstName() == null ? user.getDisplayName() : user.getFirstName(),
                    user.getLastName(), user.getEmail(), user.isPhoneVerified() ? user.getPhone() : null);
        }
    }

    public record Lookup(LookupStatus status, boolean canBeAdded, Account user, Long athleteId) {}
    public record Added(Athlete athlete, Invitation invitation) {}

    public record Athlete(long id, Long userId, String firstName, String lastName, String email,
                          String phoneNumber, String description, AthleteSource source, AthleteStatus status,
                          boolean archived, Instant createdAt) {}

    public record Invitation(long id, long athleteId, String firstName, String lastName, String email,
                             String phoneNumber, InvitationStatus status, Instant expiresAt, Instant createdAt,
                             @JsonInclude(JsonInclude.Include.NON_NULL) String code) {
        @Override public String toString() { return "Invitation[id=" + id + "]"; }
    }
}
