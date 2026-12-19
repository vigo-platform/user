package ir.vigoapp.user.service.athlete;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import ir.vigoapp.contracts.user.v1.*;
import ir.vigoapp.contracts.user.v1.CompleteAthleteInvitationRequest.ExistingAccountProof;
import ir.vigoapp.user.domain.AccountStatus;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.entity.CoachInvitation;
import ir.vigoapp.user.grpc.UserGrpcEndpoint;
import ir.vigoapp.user.repository.CoachInvitationRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static io.grpc.Status.Code.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class InvitationAcceptanceTest extends DashboardTestSupport {
    private static final String HASH = "{bcrypt}$2a$12$" + "A".repeat(53);
    @Autowired UserGrpcEndpoint endpoint;
    @Autowired CoachInvitationRepository coachInvitations;
    private Server server;
    private ManagedChannel channel;
    private UserServiceGrpc.UserServiceBlockingStub auth;

    @BeforeEach
    void start() throws Exception {
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).directExecutor().addService(endpoint).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        auth = UserServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void stop() {
        channel.shutdownNow();
        server.shutdownNow();
    }

    private ValidateAthleteInvitationRequest issue(String email) throws Exception {
        var invite = call(post(ROWS).content(ADD.replace(" Ali@Example.test ", email)), 201).get("invitation");
        return ValidateAthleteInvitationRequest.newBuilder()
                .setCode(invite.get("code").asString()).build();
    }

    private CompleteAthleteInvitationRequest registration(ValidateAthleteInvitationResponse valid) {
        return CompleteAthleteInvitationRequest.newBuilder().setEmail(valid.getEmail())
                .setInvitationId(valid.getInvitationId()).setGeneration(valid.getGeneration())
                .setCompletionId(UUID.randomUUID().toString()).setNewPasswordHash(HASH).build();
    }

    private void fails(Status.Code code, Runnable rpc) {
        assertThatThrownBy(rpc::run).isInstanceOfSatisfying(StatusRuntimeException.class,
                e -> assertThat(e.getStatus().getCode()).isEqualTo(code));
    }

    @Test
    void validationIsReadOnlyAndCompletionRequiresWellFormedProof() throws Exception {
        var lookup = ValidateAthleteInvitationRequest.newBuilder().setCode("123AB").build();
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(lookup));
        fails(INVALID_ARGUMENT, () -> auth.validateAthleteInvitation(lookup.toBuilder().setCode("!").build()));
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(lookup.toBuilder().setEmail("bad").build()));
        assertThat(db.queryForObject("SELECT count(*) FROM athlete_invitation_signing_key", Integer.class)).isZero();

        var code = issue(" Check@Example.test ");
        var valid = auth.validateAthleteInvitation(code);
        assertThat(auth.validateAthleteInvitation(code)).isEqualTo(valid);
        assertThat(valid.getEmail()).isEqualTo("check@example.test");
        assertThat(valid.getGeneration()).isOne();
        assertThat(Instant.ofEpochSecond(valid.getExpiresAt().getSeconds(), valid.getExpiresAt().getNanos()))
                .isAfter(Instant.now());
        for (String ignoredEmail : new String[]{"", " ", "bad", "other@example.test"}) {
            assertThat(auth.validateAthleteInvitation(code.toBuilder().setEmail(ignoredEmail).build())).isEqualTo(valid);
        }
        var request = registration(valid);
        fails(INVALID_ARGUMENT, () -> auth.completeAthleteInvitation(request.toBuilder().clearAccountProof().build()));
        fails(INVALID_ARGUMENT, () -> auth.completeAthleteInvitation(request.toBuilder().setGeneration(0).build()));
        fails(INVALID_ARGUMENT, () -> auth.completeAthleteInvitation(request.toBuilder().setCompletionId(" ").build()));
        fails(INVALID_ARGUMENT, () -> auth.completeAthleteInvitation(request.toBuilder().setNewPasswordHash("").build()));
        fails(INVALID_ARGUMENT, () -> auth.completeAthleteInvitation(request.toBuilder()
                .setExistingAccount(ExistingAccountProof.newBuilder().setUserId(1)).build()));
        fails(NOT_FOUND, () -> auth.completeAthleteInvitation(request.toBuilder().setInvitationId(999999).build()));
        fails(FAILED_PRECONDITION, () -> auth.completeAthleteInvitation(request.toBuilder().setEmail("other@example.test").build()));
        assertThat(users.existsByEmail(valid.getEmail())).isFalse();
        assertThat(db.queryForObject("SELECT status FROM athlete_invitations", String.class)).isEqualTo("PENDING");
        assertThat(db.queryForObject("SELECT user_id FROM coach_athletes", Long.class)).isNull();
    }

    @Test
    void preMigrationCodeWorksWithoutEmailAndResendUpgradesLookup() throws Exception {
        var code = issue("legacy@example.test");
        var valid = auth.validateAthleteInvitation(code);
        db.update("UPDATE athlete_invitations SET code_lookup_hmac=NULL WHERE id=?", valid.getInvitationId());
        assertThat(auth.validateAthleteInvitation(code)).isEqualTo(valid);
        assertThat(auth.validateAthleteInvitation(code.toBuilder().setEmail("wrong@example.test").build())).isEqualTo(valid);

        var resend = call(post(MAIL + "/" + valid.getInvitationId() + "/resend"), 200);
        assertThat(db.queryForObject("SELECT code_lookup_hmac FROM athlete_invitations WHERE id=?", String.class,
                valid.getInvitationId())).isNotBlank();
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(code));
        var rotated = auth.validateAthleteInvitation(code.toBuilder().setCode(resend.get("code").asString()).build());
        assertThat(rotated.getGeneration()).isEqualTo(2);
        assertThat(rotated.getEmail()).isEqualTo(valid.getEmail());
    }

    @Test
    void ambiguousLegacyCodesAreRejectedInsteadOfChoosingAnEmail(CapturedOutput output) throws Exception {
        var code = issue("legacy-one@example.test");
        var first = auth.validateAthleteInvitation(code);
        var second = auth.validateAthleteInvitation(issue("legacy-two@example.test"));
        // The pre-migration email-scoped index permitted the same raw code for different recipients.
        db.update("UPDATE athlete_invitations SET code_lookup_hmac=NULL WHERE id=?", first.getInvitationId());
        db.update("UPDATE athlete_invitations SET code_lookup_hmac=NULL, code_hmac=? WHERE id=?",
                mail.digest(second.getEmail(), code.getCode()), second.getInvitationId());
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(code));
        assertThat(output.getAll()).contains("AMBIGUOUS_INVITATION_CODE").doesNotContain(code.getCode());

        db.update("UPDATE athlete_invitations SET expires_at=now() WHERE id=?", second.getInvitationId());
        assertThat(auth.validateAthleteInvitation(code)).isEqualTo(first);
    }

    @Test
    void resendAndRevokeInvalidateEarlierProofs(CapturedOutput output) throws Exception {
        var code = issue("rotate@example.test");
        var first = registration(auth.validateAthleteInvitation(code));
        String url = MAIL + "/" + first.getInvitationId();
        var resend = call(post(url + "/resend"), 200);
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(code));
        fails(FAILED_PRECONDITION, () -> auth.completeAthleteInvitation(first));
        assertThat(matchingLogs(output, Map.of("event", "athlete_invitation_rejected", "stage", "COMPLETE",
                "invitation_id", first.getInvitationId(), "requested_generation", 1, "generation", 2,
                "reason", "INVITATION_GENERATION_MISMATCH", "grpc_status", "FAILED_PRECONDITION",
                "phase", "INVITATION_STATE", "result", "REJECTED"))).hasSize(1);
        var rotated = code.toBuilder().setCode(resend.get("code").asString()).build();
        var second = registration(auth.validateAthleteInvitation(rotated));
        assertThat(second.getGeneration()).isEqualTo(2);
        call(post(url + "/revoke"), 204);
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(rotated));
        fails(FAILED_PRECONDITION, () -> auth.completeAthleteInvitation(second));
        assertThat(matchingLogs(output, Map.of("event", "athlete_invitation_rejected", "stage", "COMPLETE",
                "invitation_id", second.getInvitationId(), "reason", "INVITATION_REVOKED",
                "invitation_status", "REVOKED", "revoke_reason", "COACH_REVOKED"))).hasSize(1);
    }

    @Test
    void archivedRosterAndExpiredInvitationCannotBeUsed() throws Exception {
        var code = issue("expired@example.test");
        var request = registration(auth.validateAthleteInvitation(code));
        db.update("UPDATE coach_athletes SET archived_at = now()");
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(code));
        fails(FAILED_PRECONDITION, () -> auth.completeAthleteInvitation(request));
        db.update("UPDATE coach_athletes SET archived_at = NULL");
        db.update("UPDATE athlete_invitations SET expires_at = now()");
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(code));
        fails(FAILED_PRECONDITION, () -> auth.completeAthleteInvitation(request));
    }

    @Test
    void registrationIsAtomicAndConcurrentRetriesReturnTheOriginalResult(CapturedOutput output) throws Exception {
        var code = issue("new@example.test");
        var valid = auth.validateAthleteInvitation(code);
        var request = registration(valid);
        CompleteAthleteInvitationResponse result;
        try (var pool = Executors.newFixedThreadPool(2)) {
            var barrier = new CyclicBarrier(2);
            java.util.concurrent.Callable<CompleteAthleteInvitationResponse> attempt = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return auth.completeAthleteInvitation(request);
            };
            var first = pool.submit(attempt);
            var second = pool.submit(attempt);
            result = first.get(10, TimeUnit.SECONDS);
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(result);
        }
        assertThat(result.getAccountCreated()).isTrue();
        assertThat(result.getAthleteId()).isEqualTo(valid.getAthleteId());
        var user = users.findByEmail(valid.getEmail()).orElseThrow();
        assertThat(result.getUserId()).isEqualTo(user.getId());
        assertThat(user.getDisplayName()).isEqualTo("Ali Amini");
        assertThat(user.getRole()).isEqualTo(Role.ATHLETE);
        assertThat(user.isEmailVerified()).isTrue();
        assertThat(user.getPhone()).isNull();
        assertThat(user.passwordHash()).isEqualTo(HASH);
        assertThat(call(get(ROWS + "/" + valid.getAthleteId()), 200).get("status").asString()).isEqualTo("CONNECTED");
        assertThat(call(get(MAIL + "/" + valid.getInvitationId()), 200).get("status").asString()).isEqualTo("ACCEPTED");
        assertThat(db.queryForObject("SELECT coach_id FROM coach_link_grants", Long.class)).isEqualTo(coach);
        assertThat(db.queryForObject("SELECT count(*) FROM outbox", Integer.class)).isEqualTo(2);
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(code));
        db.update("UPDATE athlete_invitations SET expires_at=now()");
        assertThat(auth.completeAthleteInvitation(request)).isEqualTo(result);
        fails(ALREADY_EXISTS, () -> auth.completeAthleteInvitation(request.toBuilder().setNewPasswordHash(HASH + "x").build()));
        fails(FAILED_PRECONDITION, () -> auth.completeAthleteInvitation(request.toBuilder().setCompletionId("another").build()));
        assertThat(matchingLogs(output, Map.of("event", "athlete_invitation_acceptance_completed",
                "invitation_id", valid.getInvitationId(), "result", "SUCCESS", "transaction_status", "COMMITTED",
                "idempotent_replay", false))).hasSize(1);
        assertThat(matchingLogs(output, Map.of("event", "athlete_invitation_acceptance_completed",
                "invitation_id", valid.getInvitationId(), "result", "SUCCESS", "transaction_status", "COMMITTED",
                "idempotent_replay", true))).hasSize(2);
        assertThat(output.getAll()).doesNotContain(HASH, request.getCompletionId(), code.getCode());
    }

    @Test
    void existingAccountMustMatchVerifiedEmailAndCurrentCredentials() throws Exception {
        var request = registration(auth.validateAthleteInvitation(issue("existing@example.test")));
        var user = account(request.getEmail(), Role.ATHLETE);
        var proof = ExistingAccountProof.newBuilder().setUserId(user.getId()).setCredentialVersion(user.getCredentialVersion());
        var existing = request.toBuilder().setExistingAccount(proof).build();
        fails(ALREADY_EXISTS, () -> auth.completeAthleteInvitation(request));
        fails(ABORTED, () -> auth.completeAthleteInvitation(request.toBuilder()
                .setExistingAccount(proof.clone().setCredentialVersion(proof.getCredentialVersion() + 1)).build()));
        fails(NOT_FOUND, () -> auth.completeAthleteInvitation(request.toBuilder()
                .setExistingAccount(proof.clone().setUserId(999999)).build()));
        fails(FAILED_PRECONDITION, () -> auth.completeAthleteInvitation(request.toBuilder()
                .setExistingAccount(proof.clone().setUserId(other)).build()));
        user.setEmailVerified(false);
        user = users.saveAndFlush(user);
        fails(FAILED_PRECONDITION, () -> auth.completeAthleteInvitation(existing));
        user.setEmailVerified(true);
        users.saveAndFlush(user);
        var result = auth.completeAthleteInvitation(existing);
        assertThat(result.getAccountCreated()).isFalse();
        assertThat(result.getUserId()).isEqualTo(user.getId());
        assertThat(auth.completeAthleteInvitation(existing)).isEqualTo(result);
        var unchanged = users.findById(user.getId()).orElseThrow();
        assertThat(unchanged.passwordHash()).isEqualTo("test");
        assertThat(unchanged.getDisplayName()).isEqualTo("Registered User");
        assertThat(db.queryForObject("SELECT count(*) FROM outbox", Integer.class)).isOne();
    }

    @Test
    void directAcceptanceRevokesOtherInvitationsAndAllowsExplicitLaterLink() throws Exception {
        String email = "shared@example.test";
        var first = registration(auth.validateAthleteInvitation(issue(email)));
        var second = callAs(post(ROWS).content(ADD.replace(" Ali@Example.test ", email)), other, "COACH", 201);
        var otherCode = ValidateAthleteInvitationRequest.newBuilder().setEmail(email)
                .setCode(second.get("invitation").get("code").asString()).build();
        var remaining = auth.validateAthleteInvitation(otherCode);
        var result = auth.completeAthleteInvitation(first);
        assertThat(remaining.getAthleteId()).isNotEqualTo(result.getAthleteId());
        assertThat(db.queryForObject("SELECT coach_id FROM coach_link_grants", Long.class)).isEqualTo(coach);
        assertThat(db.queryForObject("SELECT user_id FROM coach_athletes WHERE coach_id=?", Long.class, other)).isNull();
        assertThat(db.queryForObject("SELECT status FROM athlete_invitations WHERE id=?", String.class,
                remaining.getInvitationId())).isEqualTo("REVOKED");
        assertThat(db.queryForObject("SELECT revoke_reason FROM athlete_invitations WHERE id=?", String.class,
                remaining.getInvitationId())).isEqualTo("ACCOUNT_REGISTERED");
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(otherCode));
        var conflict = registration(remaining).toBuilder()
                .setExistingAccount(ExistingAccountProof.newBuilder().setUserId(result.getUserId()).setCredentialVersion(1));
        fails(FAILED_PRECONDITION, () -> auth.completeAthleteInvitation(conflict.build()));
        fails(ALREADY_EXISTS, () -> auth.completeAthleteInvitation(conflict.setCompletionId(first.getCompletionId()).build()));
        assertThat(auth.completeAthleteInvitation(first)).isEqualTo(result);

        // The other coach explicitly connects the existing account using the same roster ID and history.
        var lookup = callAs(post(ROWS + "/lookup").content("{\"email\":\"" + email + "\"}"), other, "COACH", 200);
        assertThat(lookup.get("status").asString()).isEqualTo("FOUND");
        assertThat(lookup.get("canBeAdded").booleanValue()).isTrue();
        assertThat(lookup.get("athleteId").asLong()).isEqualTo(remaining.getAthleteId());
        var linked = callAs(post(ROWS).content(ADD.replace(" Ali@Example.test ", email)), other, "COACH", 201);
        assertThat(linked.get("athlete").get("id").asLong()).isEqualTo(remaining.getAthleteId());
        assertThat(linked.get("athlete").get("userId").asLong()).isEqualTo(result.getUserId());
        assertThat(linked.get("invitation").isNull()).isTrue();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM athlete_invitations", Integer.class)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT revoke_reason FROM athlete_invitations WHERE id=?", String.class,
                remaining.getInvitationId())).isEqualTo("ACCOUNT_REGISTERED");
    }

    @Test
    void historicalRevokedAndExpiredInvitationsDoNotBlockTheSelectedIssuance() throws Exception {
        String email = "history@example.test";
        var revokedCode = issue(email);
        var revoked = auth.validateAthleteInvitation(revokedCode);
        call(post(MAIL + "/" + revoked.getInvitationId() + "/revoke"), 204);
        var expired = call(post(ROWS + "/" + revoked.getAthleteId() + "/invitations"), 201);
        db.update("UPDATE athlete_invitations SET status='EXPIRED', expires_at=now() WHERE id=?", expired.get("id").asLong());
        var fresh = call(post(ROWS + "/" + revoked.getAthleteId() + "/invitations"), 201);
        var chosen = auth.validateAthleteInvitation(revokedCode.toBuilder().setCode(fresh.get("code").asString()).build());
        var other = callAs(post(ROWS).content(ADD.replace(" Ali@Example.test ", email)), this.other, "COACH", 201);
        // Expired by clock but still PENDING in the database must also be revoked on registration.
        db.update("UPDATE athlete_invitations SET expires_at=now() WHERE id=?", other.get("invitation").get("id").asLong());
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(revokedCode));
        var request = registration(chosen);
        fails(FAILED_PRECONDITION, () -> auth.completeAthleteInvitation(request.toBuilder().setGeneration(2).build()));
        var result = auth.completeAthleteInvitation(request);
        assertThat(result.getAthleteId()).isEqualTo(revoked.getAthleteId());
        assertThat(db.queryForList("SELECT status FROM athlete_invitations ORDER BY id", String.class))
                .containsExactly("REVOKED", "EXPIRED", "ACCEPTED", "REVOKED");
        assertThat(db.queryForList("SELECT revoke_reason FROM athlete_invitations WHERE status='REVOKED' ORDER BY id", String.class))
                .containsExactly("COACH_REVOKED", "ACCOUNT_REGISTERED");
    }

    @Test
    void ordinarySignupRevokesAllPendingInvitationsWithoutLinkingAnyCoach() throws Exception {
        String email = "ordinary@example.test";
        var code = issue(email);
        callAs(post(ROWS).content(ADD.replace(" Ali@Example.test ", email)), other, "COACH", 201);
        var response = auth.createUser(CreateUserRequest.newBuilder().setEmail(email).setFirstName("Normal")
                .setLastName("Signup").setPasswordHash(HASH).build());
        assertThat(response.getUser().getRolesList()).containsExactly("ATHLETE");
        assertThat(db.queryForList("SELECT status FROM athlete_invitations ORDER BY id", String.class))
                .containsExactly("REVOKED", "REVOKED");
        assertThat(db.queryForList("SELECT revoke_reason FROM athlete_invitations ORDER BY id", String.class))
                .containsOnly("ACCOUNT_REGISTERED");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM coach_athletes WHERE user_id IS NOT NULL", Integer.class)).isZero();
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(code));
    }

    @Test
    void earlyEligibilityChecksReportSafeReasonsBeforeOtp(CapturedOutput output) throws Exception {
        var code = issue("preflight@example.test");
        var request = registration(auth.validateAthleteInvitation(code));
        var approval = new CoachInvitation();
        approval.setEmail(request.getEmail());
        approval.setApplicationId(UUID.randomUUID());
        approval.setTokenHash("a".repeat(64));
        approval.setExpiresAt(Instant.now().plusSeconds(3600));
        coachInvitations.saveAndFlush(approval);
        fails(FAILED_PRECONDITION, () -> auth.validateAthleteInvitation(code));
        fails(FAILED_PRECONDITION, () -> auth.completeAthleteInvitation(request));
        assertThat(users.existsByEmail(request.getEmail())).isFalse();
        coachInvitations.deleteById(approval.getId());
        var user = account(request.getEmail(), Role.COACH);
        fails(FAILED_PRECONDITION, () -> auth.validateAthleteInvitation(code));
        user.setRole(Role.ATHLETE);
        user.setStatus(AccountStatus.SUSPENDED);
        user = users.saveAndFlush(user);
        fails(FAILED_PRECONDITION, () -> auth.validateAthleteInvitation(code));
        user.setStatus(AccountStatus.ACTIVE);
        user.setEmailVerified(false);
        user = users.saveAndFlush(user);
        fails(FAILED_PRECONDITION, () -> auth.validateAthleteInvitation(code));
        user.setEmailVerified(true);
        user.setCredentialsChangedAt(Instant.now().minus(java.time.Duration.ofDays(91)));
        users.saveAndFlush(user);
        fails(FAILED_PRECONDITION, () -> auth.validateAthleteInvitation(code));
        assertThat(output.getAll()).contains("ACTIVE_COACH_APPROVAL_INVITATION", "ACCOUNT_ROLE_INVALID",
                "ACCOUNT_INACTIVE", "ACCOUNT_EMAIL_UNVERIFIED", "ACCOUNT_CREDENTIALS_EXPIRED")
                .doesNotContain(request.getEmail(), code.getCode(), HASH, request.getCompletionId());
    }

    @Test
    void suspendedCoachOrIneligibleAccountCannotAccept() throws Exception {
        var code = issue("ineligible@example.test");
        var request = registration(auth.validateAthleteInvitation(code));
        var user = account(request.getEmail(), Role.COACH);
        var link = request.toBuilder().setExistingAccount(ExistingAccountProof.newBuilder()
                .setUserId(user.getId()).setCredentialVersion(user.getCredentialVersion())).build();
        fails(FAILED_PRECONDITION, () -> auth.completeAthleteInvitation(link));
        user.setRole(Role.ATHLETE);
        user.setStatus(AccountStatus.SUSPENDED);
        users.saveAndFlush(user);
        fails(FAILED_PRECONDITION, () -> auth.completeAthleteInvitation(link));
        db.update("UPDATE users SET status='ACTIVE' WHERE id=?", user.getId());
        db.update("UPDATE users SET status='SUSPENDED' WHERE id=?", coach);
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(code));
        fails(FAILED_PRECONDITION, () -> auth.completeAthleteInvitation(link));
    }

    @Test
    void failedLinkRollsBackRegistrationEventAndCompletion() throws Exception {
        var code = issue("rollback@example.test");
        var request = registration(auth.validateAthleteInvitation(code));
        db.execute("ALTER TABLE coach_link_grants ADD CONSTRAINT reject_grant CHECK (1 = 0)");
        try {
            fails(ALREADY_EXISTS, () -> auth.completeAthleteInvitation(request));
            assertThat(users.existsByEmail(request.getEmail())).isFalse();
            assertThat(db.queryForObject("SELECT count(*) FROM outbox", Integer.class)).isOne();
            assertThat(db.queryForObject("SELECT completion_hash FROM athlete_invitations", String.class)).isNull();
        } finally {
            db.execute("ALTER TABLE coach_link_grants DROP CONSTRAINT reject_grant");
        }
        assertThat(auth.completeAthleteInvitation(request).getAccountCreated()).isTrue();
    }

    @Test
    void failureRevokingOtherInvitationsRollsBackTheEntireAcceptance(CapturedOutput output) throws Exception {
        String email = "cleanup-rollback@example.test";
        var request = registration(auth.validateAthleteInvitation(issue(email)));
        callAs(post(ROWS).content(ADD.replace(" Ali@Example.test ", email)), other, "COACH", 201);
        db.execute("ALTER TABLE athlete_invitations ADD CONSTRAINT reject_registration_cleanup "
                + "CHECK (revoke_reason IS NULL OR revoke_reason <> 'ACCOUNT_REGISTERED')");
        try {
            fails(ALREADY_EXISTS, () -> auth.completeAthleteInvitation(request));
            assertThat(users.existsByEmail(email)).isFalse();
            assertThat(db.queryForList("SELECT status FROM athlete_invitations ORDER BY id", String.class))
                    .containsExactly("PENDING", "PENDING");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM coach_athletes WHERE user_id IS NOT NULL", Integer.class)).isZero();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM coach_link_grants", Integer.class)).isZero();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox", Integer.class)).isEqualTo(2);
            assertThat(matchingLogs(output, Map.of("event", "athlete_invitation_failed", "result", "FAILURE",
                    "invitation_id", request.getInvitationId(), "phase", "REVOKE_COMPETING_INVITATIONS",
                    "sql_state", "23513", "constraint_name", "reject_registration_cleanup"))).hasSize(1);
            assertThat(matchingLogs(output, Map.of("event", "athlete_invitation_acceptance_completed",
                    "invitation_id", request.getInvitationId(), "result", "SUCCESS"))).isEmpty();
            assertThat(output.getAll()).doesNotContain("org.hibernate.orm.jdbc.error", "SQL statement:");
        } finally {
            db.execute("ALTER TABLE athlete_invitations DROP CONSTRAINT reject_registration_cleanup");
        }
        assertThat(auth.completeAthleteInvitation(request).getAccountCreated()).isTrue();
        assertThat(db.queryForList("SELECT status FROM athlete_invitations ORDER BY id", String.class))
                .containsExactly("ACCEPTED", "REVOKED");
        assertThat(matchingLogs(output, Map.of("event", "athlete_invitation_acceptance_completed",
                "invitation_id", request.getInvitationId(), "result", "SUCCESS", "transaction_status", "COMMITTED",
                "revoked_invitation_count", 1))).hasSize(1);
    }
}
