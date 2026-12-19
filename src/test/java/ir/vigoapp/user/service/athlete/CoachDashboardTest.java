package ir.vigoapp.user.service.athlete;

import ir.vigoapp.user.domain.AccountStatus;
import ir.vigoapp.user.domain.Role;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class CoachDashboardTest extends DashboardTestSupport {
    @Test
    void existingAthleteCanBeLookedUpAndAddedWithoutGrant() throws Exception {
        var user = account("ali@example.test", Role.ATHLETE);
        var lookup = call(post(ROWS + "/lookup").content("""
                {"email":" Ali@Example.test "}
                """), 200);
        assertThat(lookup.get("status").asString()).isEqualTo("FOUND");
        assertThat(lookup.get("canBeAdded").booleanValue()).isTrue();
        assertThat(lookup.get("user").get("id").asLong()).isEqualTo(user.getId());

        var added = call(post(ROWS).content(ADD), 201);
        var row = added.get("athlete");
        assertThat(row.get("userId").asLong()).isEqualTo(user.getId());
        assertThat(row.get("status").asString()).isEqualTo("CONNECTED");
        assertThat(row.get("firstName").asString()).isEqualTo("Registered");
        assertThat(added.get("invitation").isNull()).isTrue();
        assertThat(db.queryForObject("SELECT link_method FROM coach_athletes WHERE id=?", String.class,
                row.get("id").asLong())).isEqualTo("EXISTING_ACCOUNT");

        var duplicate = call(post(ROWS + "/lookup").content("""
                {"email":"ali@example.test"}
                """), 200);
        assertThat(duplicate.get("status").asString()).isEqualTo("ALREADY_ADDED");
        assertThat(duplicate.get("canBeAdded").booleanValue()).isFalse();
        assertThat(duplicate.get("athleteId")).isEqualTo(row.get("id"));
        call(post(ROWS).content(ADD), 409);

        // Roster membership is scoped to the owning coach, not exclusive across coaches.
        callAs(get(ROWS + "/" + row.get("id")), other, "COACH", 404);
        var second = callAs(post(ROWS).content(ADD.replace(":true", ":false")), other, "COACH", 201);
        assertThat(second.get("athlete").get("userId").asLong()).isEqualTo(user.getId());
        assertThat(second.get("athlete").get("status").asString()).isEqualTo("CONNECTED");
        assertThat(second.get("invitation").isNull()).isTrue();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM coach_link_grants", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM athlete_invitations", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox", Integer.class)).isZero();
    }

    @Test
    void wrongRoleSuspendedAndUnverifiedAccountsRemainIneligible(CapturedOutput output) throws Exception {
        account("coach-role@example.test", Role.COACH);
        account("admin@example.test", Role.ADMIN);
        var suspended = account("suspended@example.test", Role.ATHLETE);
        suspended.setStatus(AccountStatus.SUSPENDED);
        users.saveAndFlush(suspended);
        var unverified = account("unverified@example.test", Role.ATHLETE);
        unverified.setEmailVerified(false);
        users.saveAndFlush(unverified);

        for (String email : List.of("coach@example.test", "coach-role@example.test", "admin@example.test",
                "suspended@example.test", "unverified@example.test")) {
            var lookup = call(post(ROWS + "/lookup").content("{\"email\":\"" + email + "\"}"), 200);
            assertThat(lookup.get("status").asString()).isEqualTo("NOT_ELIGIBLE");
            assertThat(lookup.get("canBeAdded").booleanValue()).isFalse();
            assertThat(lookup.get("user").isNull()).isTrue();
            var error = call(post(ROWS).content(ADD.replace(" Ali@Example.test ", email)), 409);
            assertThat(error.get("code").asString()).isEqualTo("NOT_ELIGIBLE");
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM coach_athletes", Integer.class)).isZero();
        for (String reason : List.of("SELF_ACCOUNT", "ACCOUNT_ROLE_INVALID", "ACCOUNT_INACTIVE", "ACCOUNT_EMAIL_UNVERIFIED")) {
            assertThat(matchingLogs(output, Map.of("event", "coach_athlete_lookup", "coach_id", coach,
                    "lookup_status", "NOT_ELIGIBLE", "can_be_added", false, "reason", reason))).isNotEmpty();
            assertThat(matchingLogs(output, Map.of("event", "coach_athlete_write_completed", "coach_id", coach,
                    "result", "REJECTED", "error_code", "NOT_ELIGIBLE", "reason", reason))).isNotEmpty();
        }
    }

    @Test
    void editingManualAthleteCanConnectExistingAccountWithoutGrant() throws Exception {
        var manual = call(post(ROWS).content(ADD.replace(":true", ":false")), 201);
        var user = account("registered@example.test", Role.ATHLETE);
        var connected = call(patch(ROWS + "/" + manual.get("athlete").get("id")).content("""
                {"email":"registered@example.test"}
                """), 200);
        assertThat(connected.get("userId").asLong()).isEqualTo(user.getId());
        assertThat(connected.get("id")).isEqualTo(manual.get("athlete").get("id"));
        assertThat(connected.get("status").asString()).isEqualTo("CONNECTED");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM coach_link_grants", Integer.class)).isZero();
    }

    @Test
    void resendingInvitationLinksNewlyRegisteredAccountWithoutGrant() throws Exception {
        var added = call(post(ROWS).content(ADD.replace(" Ali@Example.test ", "late-account@example.test")), 201);
        var user = account("late-account@example.test", Role.ATHLETE);
        var failure = call(post(MAIL + "/" + added.get("invitation").get("id") + "/resend"), 409);
        assertThat(failure.get("code").asString()).isEqualTo("ACCOUNT_ALREADY_EXISTS");
        var connected = call(get(ROWS + "/" + added.get("athlete").get("id")), 200);
        assertThat(connected.get("userId").asLong()).isEqualTo(user.getId());
        assertThat(connected.get("status").asString()).isEqualTo("CONNECTED");
        assertThat(db.queryForObject("SELECT status FROM athlete_invitations", String.class)).isEqualTo("REVOKED");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM coach_link_grants", Integer.class)).isZero();
    }

    @Test
    void createsAndReadsAnInvitation() throws Exception {
        var added = call(post(ROWS).content(ADD), 201);
        var row = added.get("athlete");
        assertThat(row.get("status").asString()).isEqualTo("INVITED");
        assertThat(row.get("description").asString()).isEqualTo("private note");
        assertThat(call(get(ROWS + "/" + row.get("id")), 200)).isEqualTo(row);
        var invitation = added.get("invitation");
        assertThat(invitation.get("code").asString()).matches("[A-Z0-9]{5}");
        assertThat(call(get(MAIL + "/" + invitation.get("id")), 200).has("code")).isFalse();
        assertThat(call(get(ROWS).param("q","Ali"), 200).get("totalElements").asInt()).isOne();
    }

    @Test
    void publishesPlainNotificationContractWithoutEnvironmentKeysAndRotatesOnResend() throws Exception {
        var added = call(post(ROWS).content(ADD), 201);
        var row = added.get("athlete");
        var first = added.get("invitation");
        var invitationId = first.get("id").asLong();
        String stream = db.queryForObject("SELECT CAST(stream_id AS VARCHAR) FROM athlete_invitations WHERE id=?",
                String.class, invitationId);
        assertThat(stream).isEqualTo(UUID.fromString(stream).toString());
        assertInvitationEvent(event(1), first, stream, 1);
        assertThat(db.queryForObject("SELECT code_hmac FROM athlete_invitations WHERE id=?", String.class, invitationId))
                .isEqualTo(mail.digest("ali@example.test", first.get("code").asString()))
                .isNotEqualTo(first.get("code").asString());
        assertThat(db.queryForObject("SELECT code_lookup_hmac FROM athlete_invitations WHERE id=?", String.class, invitationId))
                .isEqualTo(mail.lookupDigests(first.get("code").asString()).lookup())
                .isNotEqualTo(first.get("code").asString());
        assertThat(db.queryForObject("SELECT COUNT(*) FROM athlete_invitation_signing_key", Integer.class)).isOne();
        call(post(ROWS + "/" + row.get("id") + "/invitations"), 409);

        var second = call(post(MAIL + "/" + invitationId + "/resend"), 200);
        assertThat(second.get("id")).isEqualTo(first.get("id"));
        assertThat(second.get("code")).isNotEqualTo(first.get("code"));
        assertThat(Instant.parse(second.get("expiresAt").asString()))
                .isAfterOrEqualTo(Instant.parse(first.get("expiresAt").asString()));
        assertInvitationEvent(event(2), second, stream, 2);
        assertThat(event(2).get("event_id")).isNotEqualTo(event(1).get("event_id"));
        assertThat(db.queryForObject("SELECT code_hmac FROM athlete_invitations WHERE id=?", String.class, invitationId))
                .isEqualTo(mail.digest("ali@example.test", second.get("code").asString()));
        assertThat(db.queryForObject("SELECT code_lookup_hmac FROM athlete_invitations WHERE id=?", String.class, invitationId))
                .isEqualTo(mail.lookupDigests(second.get("code").asString()).lookup());
        assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox", Integer.class)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT delivery_status FROM athlete_invitations WHERE id=?", String.class, invitationId))
                .isEqualTo("QUEUED");
        assertThat(db.queryForObject("SELECT sent_at FROM athlete_invitations WHERE id=?", java.sql.Timestamp.class, invitationId))
                .isNull();

        assertThat(call(get(MAIL + "/" + invitationId), 200).has("code")).isFalse();
        var history = call(get(ROWS + "/" + row.get("id") + "/invitations"), 200);
        assertThat(history.get("content").get(0).has("code")).isFalse();
        call(post(MAIL + "/" + invitationId + "/revoke"), 204);
        call(post(MAIL + "/" + invitationId + "/resend"), 409);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox", Integer.class)).isEqualTo(2);
    }

    @Test
    void manualAddDoesNotCreateAnEventOrKeyAndExplicitInvitationDoes() throws Exception {
        var manual = call(post(ROWS).content(ADD.replace(":true", ":false")), 201);
        assertThat(manual.get("invitation").isNull()).isTrue();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM athlete_invitation_signing_key", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox", Integer.class)).isZero();
        var issued = call(post(ROWS + "/" + manual.get("athlete").get("id") + "/invitations"), 201);
        String stream = db.queryForObject("SELECT CAST(stream_id AS VARCHAR) FROM athlete_invitations", String.class);
        assertInvitationEvent(event(1), issued, stream, 1);
    }

    @Test
    void malformedRecipientCannotCreateRosterOrQueueMail() throws Exception {
        for (String address : List.of("a..b@example.test", ".a@example.test", "a.@example.test",
                "a".repeat(65) + "@example.test")) {
            call(post(ROWS).content(ADD.replace(" Ali@Example.test ", address)), 400);
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM coach_athletes", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM athlete_invitations", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox", Integer.class)).isZero();
    }

    @Test
    void outboxFailureRollsBackInvitationAndRoster() {
        db.execute("ALTER TABLE outbox ADD CONSTRAINT reject_invitation_event CHECK (1 = 0)");
        try {
            // Call the real service transaction through the API. Data integrity maps to 409.
            org.assertj.core.api.Assertions.assertThatCode(() -> call(post(ROWS).content(ADD), 409))
                    .doesNotThrowAnyException();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM coach_athletes", Integer.class)).isZero();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM athlete_invitations", Integer.class)).isZero();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM athlete_invitation_signing_key", Integer.class)).isZero();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox", Integer.class)).isZero();
        } finally {
            db.execute("ALTER TABLE outbox DROP CONSTRAINT reject_invitation_event");
        }
    }

    @Test
    void producerFailureCannotLogInvitationPayload(CapturedOutput output) {
        // Verify Boot uses the sanitized listener, not its default content-logging listener.
        assertThat(ReflectionTestUtils.getField(kafkaTemplate, "producerListener")).isSameAs(producerListener);
        String payload = "{\"data\":{\"code\":\"PRIVATE-INVITE-PAYLOAD\"}}";
        producerListener.onError(new ProducerRecord<>("user.events", "stream", payload), null,
                new IllegalStateException("PRIVATE-INVITE-PAYLOAD"));
        assertThat(output.getAll()).doesNotContain("PRIVATE-INVITE-PAYLOAD");
    }

    private JsonNode event(long generation) {
        return json.readTree(db.queryForObject("SELECT payload FROM outbox WHERE aggregate_version=?",
                String.class, generation));
    }

    private void assertInvitationEvent(JsonNode event, JsonNode invitation, String stream, long generation) {
        assertThat(event.get("event_type").asString()).isEqualTo("AthleteInvitationRequested");
        assertThat(event.get("producer").asString()).isEqualTo("user-service");
        assertThat(event.get("event_version").isIntegralNumber()).isTrue();
        assertThat(event.get("event_version").intValue()).isEqualTo(1);
        assertThat(event.get("event_id").asString()).isEqualTo(UUID.fromString(event.get("event_id").asString()).toString());
        assertThat(event.get("aggregate_id").asString()).isEqualTo(stream);
        assertThat(event.get("aggregate_version").longValue()).isEqualTo(generation);
        var data = event.get("data");
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("invitation_id", "generation", "email", "code", "expires_at");
        assertThat(data.get("invitation_id").isIntegralNumber()).isTrue();
        assertThat(data.get("invitation_id").longValue()).isEqualTo(invitation.get("id").asLong());
        assertThat(data.get("generation").isIntegralNumber()).isTrue();
        assertThat(data.get("generation").longValue()).isEqualTo(generation);
        assertThat(data.get("email").asString()).isEqualTo("ali@example.test");
        assertThat(data.get("code").asString()).matches("[A-Z0-9]{5}").isEqualTo(invitation.get("code").asString());
        assertThat(Instant.parse(data.get("expires_at").asString())).isEqualTo(Instant.parse(invitation.get("expiresAt").asString()));
        assertThat(db.queryForObject("SELECT aggregate_id FROM outbox WHERE aggregate_version=?",
                String.class, generation)).isEqualTo(stream);
        assertThat(event.toString()).doesNotContain("private note", "phone_number", "nonce", "ciphertext", "code_hmac");
    }
}
