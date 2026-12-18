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
import ir.vigoapp.user.grpc.UserGrpcEndpoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;

import java.time.Instant;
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
        return ValidateAthleteInvitationRequest.newBuilder().setEmail(email)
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
        var lookup = ValidateAthleteInvitationRequest.newBuilder().setEmail("empty@example.test").setCode("123AB").build();
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(lookup));
        fails(INVALID_ARGUMENT, () -> auth.validateAthleteInvitation(lookup.toBuilder().setCode("!").build()));
        fails(INVALID_ARGUMENT, () -> auth.validateAthleteInvitation(lookup.toBuilder().setEmail("bad").build()));
        assertThat(db.queryForObject("SELECT count(*) FROM athlete_invitation_signing_key", Integer.class)).isZero();

        var code = issue(" Check@Example.test ");
        var valid = auth.validateAthleteInvitation(code);
        assertThat(auth.validateAthleteInvitation(code)).isEqualTo(valid);
        assertThat(valid.getEmail()).isEqualTo("check@example.test");
        assertThat(valid.getGeneration()).isOne();
        assertThat(Instant.ofEpochSecond(valid.getExpiresAt().getSeconds(), valid.getExpiresAt().getNanos()))
                .isAfter(Instant.now());
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(code.toBuilder().setEmail("other@example.test").build()));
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
    void resendAndRevokeInvalidateEarlierProofs() throws Exception {
        var code = issue("rotate@example.test");
        var first = registration(auth.validateAthleteInvitation(code));
        String url = MAIL + "/" + first.getInvitationId();
        var resend = call(post(url + "/resend"), 200);
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(code));
        fails(FAILED_PRECONDITION, () -> auth.completeAthleteInvitation(first));
        var rotated = code.toBuilder().setCode(resend.get("code").asString()).build();
        var second = registration(auth.validateAthleteInvitation(rotated));
        assertThat(second.getGeneration()).isEqualTo(2);
        call(post(url + "/revoke"), 204);
        fails(NOT_FOUND, () -> auth.validateAthleteInvitation(rotated));
        fails(FAILED_PRECONDITION, () -> auth.completeAthleteInvitation(second));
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
    void directAcceptanceOnlyConnectsTheSelectedCoach() throws Exception {
        String email = "shared@example.test";
        var first = registration(auth.validateAthleteInvitation(issue(email)));
        var second = callAs(post(ROWS).content(ADD.replace(" Ali@Example.test ", email)), other, "COACH", 201);
        var otherCode = ValidateAthleteInvitationRequest.newBuilder().setEmail(email)
                .setCode(second.get("invitation").get("code").asString()).build();
        var result = auth.completeAthleteInvitation(first);
        var remaining = auth.validateAthleteInvitation(otherCode);
        assertThat(remaining.getAthleteId()).isNotEqualTo(result.getAthleteId());
        assertThat(db.queryForObject("SELECT coach_id FROM coach_link_grants", Long.class)).isEqualTo(coach);
        assertThat(db.queryForObject("SELECT user_id FROM coach_athletes WHERE coach_id=?", Long.class, other)).isNull();
        var conflict = registration(remaining).toBuilder().setCompletionId(first.getCompletionId())
                .setExistingAccount(ExistingAccountProof.newBuilder().setUserId(result.getUserId()).setCredentialVersion(1));
        fails(ALREADY_EXISTS, () -> auth.completeAthleteInvitation(conflict.build()));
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
}
