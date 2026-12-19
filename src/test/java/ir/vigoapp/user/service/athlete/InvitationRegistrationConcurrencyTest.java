package ir.vigoapp.user.service.athlete;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import ir.vigoapp.contracts.user.v1.CompleteAthleteInvitationRequest;
import ir.vigoapp.contracts.user.v1.CreateUserRequest;
import ir.vigoapp.contracts.user.v1.ValidateAthleteInvitationRequest;
import ir.vigoapp.user.service.CredentialService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import javax.sql.DataSource;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static io.grpc.Status.Code.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Real PostgreSQL: H2's advisory-lock aliases cannot establish these concurrency guarantees. */
@Import(InvitationRegistrationConcurrencyTest.DatabaseConfig.class)
@TestPropertySource(properties = {"spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class InvitationRegistrationConcurrencyTest extends DashboardTestSupport {
    private static final String HASH = "{bcrypt}$2a$12$" + "A".repeat(53);

    @TestConfiguration
    static class DatabaseConfig {
        @Bean(destroyMethod = "close")
        EmbeddedPostgres postgres() throws IOException { return EmbeddedPostgres.builder().setPort(0).start(); }

        @Bean
        DataSource dataSource(EmbeddedPostgres postgres) { return postgres.getPostgresDatabase(); }
    }

    @Autowired InvitationAcceptanceService acceptance;
    @Autowired CredentialService credentials;

    @Override boolean usesH2() { return false; }

    private CompleteAthleteInvitationRequest issue(String email, long coachId) throws Exception {
        var invite = callAs(post(ROWS).content(ADD.replace(" Ali@Example.test ", email)), coachId, "COACH", 201)
                .get("invitation");
        var valid = acceptance.validate(ValidateAthleteInvitationRequest.newBuilder()
                .setEmail(email).setCode(invite.get("code").asString()).build());
        return CompleteAthleteInvitationRequest.newBuilder().setEmail(email)
                .setInvitationId(valid.getInvitationId()).setGeneration(valid.getGeneration())
                .setCompletionId(UUID.randomUUID().toString()).setNewPasswordHash(HASH).build();
    }

    @Test
    void simultaneousCompletionsOfDifferentInvitationsHaveOneWinner() throws Exception {
        String email = "parallel-invitations@example.test";
        var first = issue(email, coach);
        var second = issue(email, other);
        var outcomes = race(() -> acceptance.complete(first), () -> acceptance.complete(second));
        assertThat(outcomes).containsExactlyInAnyOrder(OK, FAILED_PRECONDITION);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM users WHERE email=?", Integer.class, email)).isOne();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM coach_athletes WHERE user_id IS NOT NULL", Integer.class)).isOne();
        assertThat(db.queryForList("SELECT status FROM athlete_invitations WHERE email=?", String.class, email))
                .containsExactlyInAnyOrder("ACCEPTED", "REVOKED");
        assertThat(db.queryForObject("SELECT revoke_reason FROM athlete_invitations WHERE status='REVOKED'", String.class))
                .isEqualTo("ACCOUNT_REGISTERED");
        var winner = outcomes.get(0) == OK ? first : second;
        var replay = acceptance.complete(winner);
        assertThat(replay.getUserId()).isEqualTo(db.queryForObject("SELECT id FROM users WHERE email=?", Long.class, email));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox", Integer.class)).isEqualTo(3);
    }

    @Test
    void ordinarySignupAndInvitationCompletionSerializeOnTheSameEmail() throws Exception {
        String email = "parallel-signup@example.test";
        var invite = issue(email, coach);
        var normal = CreateUserRequest.newBuilder().setEmail(email).setFirstName("Normal")
                .setLastName("Signup").setPasswordHash(HASH).build();
        var outcomes = race(() -> credentials.create(normal), () -> acceptance.complete(invite));
        assertThat(outcomes).contains(OK);
        assertThat(outcomes.stream().filter(code -> code == OK).count()).isOne();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM users WHERE email=?", Integer.class, email)).isOne();
        String status = db.queryForObject("SELECT status FROM athlete_invitations", String.class);
        if (outcomes.get(0) == OK) {
            assertThat(outcomes.get(1)).isEqualTo(FAILED_PRECONDITION);
            assertThat(status).isEqualTo("REVOKED");
            assertThat(db.queryForObject("SELECT revoke_reason FROM athlete_invitations", String.class))
                    .isEqualTo("ACCOUNT_REGISTERED");
            assertThat(db.queryForObject("SELECT user_id FROM coach_athletes", Long.class)).isNull();
        } else {
            assertThat(outcomes.get(0)).isEqualTo(ALREADY_EXISTS);
            assertThat(status).isEqualTo("ACCEPTED");
            assertThat(db.queryForObject("SELECT user_id FROM coach_athletes", Long.class)).isNotNull();
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox", Integer.class)).isEqualTo(2);
    }

    private static List<Status.Code> race(Callable<?> first, Callable<?> second) throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> trySignup(barrier, first));
            var b = pool.submit(() -> trySignup(barrier, second));
            return List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        }
    }

    private static Status.Code trySignup(CyclicBarrier barrier, Callable<?> work) throws Exception {
        barrier.await(5, TimeUnit.SECONDS);
        try {
            work.call();
            return OK;
        } catch (StatusRuntimeException rejected) {
            return rejected.getStatus().getCode();
        } catch (DataIntegrityViolationException duplicate) {
            // Same mapping used by UserGrpcEndpoint for a duplicate account.
            return ALREADY_EXISTS;
        }
    }
}
