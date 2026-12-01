package ir.vigoapp.user;

import com.jayway.jsonpath.JsonPath;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import ir.vigoapp.contracts.storage.v1.*;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.AssignmentRequest;
import ir.vigoapp.user.service.plan.SubscriptionProgramService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real Flyway/PostgreSQL and a TCP gRPC Storage test double. */
@SpringBootTest(properties = {"spring.profiles.active=dev", "app.grpc.dev-plaintext-enabled=true", "app.grpc.port=0",
        "app.outbox.enabled=false", "management.server.port=0", "app.jwt.jwks-uri=https://auth.example.test/jwks",
        "app.jwt.issuer=https://auth.example.test", "app.jwt.audience=vigo-api",
        "spring.kafka.bootstrap-servers=127.0.0.1:1", "app.storage-grpc.plaintext=true", "app.storage-grpc.timeout-ms=8000"})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class SubscriptionProgramIT {
    private static final String COACH_SUBSCRIPTIONS = "/api/v1/coaches/me/subscriptions";
    private static final String ATHLETE_SUBSCRIPTIONS = "/api/v1/users/me/subscriptions";
    private static final UUID SHARED_FILE = UUID.randomUUID();
    private static final UUID DETACHED_FILE = UUID.randomUUID();
    private static final TestStorage STORAGE = new TestStorage();

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    private static Server storageServer;
    private static Purchase existingPurchase;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired SubscriptionProgramService programs;
    @Autowired PlatformTransactionManager transactionManager;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws IOException {
        var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(source).target("16").load().migrate();
        var legacyDb = new JdbcTemplate(source);
        existingPurchase = purchase(legacyDb, DETACHED_FILE);
        legacyDb.update("update coach_plans set file_id = ? where id = ?", SHARED_FILE, existingPurchase.plan());
        storageServer = ServerBuilder.forPort(0).addService(STORAGE).build().start();
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("app.storage-grpc.port", storageServer::getPort);
    }

    @AfterAll
    static void stopStorage() {
        if (storageServer != null) storageServer.shutdownNow();
    }

    @Test
    void listIsCoachScopedAndSharedFilesDoNotBecomeProgramsOnUpgrade() throws Exception {
        var purchase = existingPurchase;
        var second = subscription(db, purchase.plan(), purchase.coach(), purchase.athlete(), "PENDING_PAYMENT");
        var other = purchase(db, null);
        STORAGE.register(SHARED_FILE, purchase.coach());

        mvc.perform(get(COACH_SUBSCRIPTIONS).with(actor(purchase.coach(), "COACH")).param("size", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(2))
                .andExpect(jsonPath("$.data.content[0].subscription_id").value(second))
                .andExpect(jsonPath("$.data.content[0].subscription_status").value("PENDING_PAYMENT"));
        mvc.perform(get(COACH_SUBSCRIPTIONS).with(actor(purchase.coach(), "COACH")).param("size", "1").param("page", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.content[0].athlete_id").value(purchase.athlete()))
                .andExpect(jsonPath("$.data.content[0].athlete_display_name").value("Test Athlete"))
                .andExpect(jsonPath("$.data.content[0].plan_title").value("Test plan"))
                .andExpect(jsonPath("$.data.content[0].ends_at").isNotEmpty())
                .andExpect(jsonPath("$.data.content[0].delivery_status").value("WAITING_FOR_PROGRAM"));
        mvc.perform(get(COACH_SUBSCRIPTIONS).with(actor(other.coach(), "COACH")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(1));
        mvc.perform(get(COACH_SUBSCRIPTIONS).with(actor(purchase.athlete(), "ATHLETE")))
                .andExpect(status().isForbidden());
        download(purchase.athlete(), purchase.subscription()).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PROGRAM_NOT_ASSIGNED"));
        assign(purchase.coach(), purchase.subscription(), SHARED_FILE, 0).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROGRAM_FILE_ALREADY_ASSIGNED"));
        mvc.perform(get("/api/v1/plans/{plan_id}/file/download-url", purchase.plan()).with(actor(purchase.athlete(), "ATHLETE")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.url").value(TestStorage.url(SHARED_FILE.toString())));

        STORAGE.register(DETACHED_FILE, purchase.coach(), Instant.now().minus(Duration.ofDays(1)));
        assertThat(db.queryForObject("select count(*) from plan_file_assignments where file_id = ?", Long.class,
                DETACHED_FILE)).isZero();
        assign(purchase.coach(), purchase.subscription(), DETACHED_FILE, 0).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROGRAM_FILE_BEFORE_CUTOVER"));
    }

    @Test
    void legacyWritesAfterMigrationReserveSharedFilesAndPreserveAthleteIsolation() throws Exception {
        var purchase = purchase(db, null);
        long otherAthlete = account(db, "ATHLETE", "Other athlete");
        long otherSubscription = subscription(db, purchase.plan(), purchase.coach(), otherAthlete, "ACTIVE");
        UUID shared = STORAGE.fileOwnedBy(purchase.coach());
        UUID individual = STORAGE.fileOwnedBy(purchase.coach());

        legacyAttach(purchase.plan(), shared);
        assertThat(plan(db, purchase.coach(), shared)).isPositive();
        assign(purchase.coach(), purchase.subscription(), shared, 0).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROGRAM_FILE_ALREADY_ASSIGNED"));
        assign(purchase.coach(), purchase.subscription(), individual, 0).andExpect(status().isOk());
        assertThatThrownBy(() -> legacyAttach(purchase.plan(), individual))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> plan(db, purchase.coach(), individual))
                .isInstanceOf(DataIntegrityViolationException.class);

        mvc.perform(get("/api/v1/plans/{plan_id}/file/download-url", purchase.plan()).with(actor(otherAthlete, "ATHLETE")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.url").value(TestStorage.url(shared.toString())));
        download(otherAthlete, purchase.subscription()).andExpect(status().isNotFound());
        download(otherAthlete, otherSubscription).andExpect(status().isNotFound());
        assertThat(STORAGE.requests).doesNotContainKey(individual.toString());

        legacyAttach(purchase.plan(), null);
        assign(purchase.coach(), purchase.subscription(), shared, 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROGRAM_FILE_ALREADY_ASSIGNED"));
    }

    @Test
    void reservationsRollBackWithLegacyAndIndividualWrites() throws Exception {
        var purchase = purchase(db, null);
        UUID shared = STORAGE.fileOwnedBy(purchase.coach());
        UUID replacement = STORAGE.fileOwnedBy(purchase.coach());
        var transactions = new TransactionTemplate(transactionManager);

        transactions.executeWithoutResult(status -> {
            legacyAttach(purchase.plan(), shared);
            status.setRollbackOnly();
        });
        assign(purchase.coach(), purchase.subscription(), shared, 0).andExpect(status().isOk());

        transactions.executeWithoutResult(status -> {
            programs.assign(purchase.coach(), purchase.subscription(), new AssignmentRequest(replacement, 1));
            status.setRollbackOnly();
        });
        legacyAttach(purchase.plan(), replacement);
        assertThat(db.queryForList("select revision from plan_file_assignments where subscription_id = ?",
                Integer.class, purchase.subscription())).containsExactly(1);
        download(purchase.athlete(), purchase.subscription()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.url").value(TestStorage.url(shared.toString())));
    }

    @Test
    void concurrentLegacyAndIndividualWritesSerializeInBothDirections() throws Exception {
        raceAgainstOpenReservation(true);
        raceAgainstOpenReservation(false);
    }

    private void raceAgainstOpenReservation(boolean legacyFirst) throws Exception {
        var purchase = purchase(db, null);
        UUID file = STORAGE.fileOwnedBy(purchase.coach());
        Runnable legacy = () -> legacyAttach(purchase.plan(), file);
        Runnable individual = () -> programs.assign(purchase.coach(), purchase.subscription(), new AssignmentRequest(file, 0));
        Runnable first = legacyFirst ? legacy : individual;
        Runnable second = legacyFirst ? individual : legacy;
        var reserved = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        var competing = new CountDownLatch(1);

        try (var workers = Executors.newFixedThreadPool(2)) {
            try {
                var winner = workers.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    first.run();
                    reserved.countDown();
                    awaitGate(commit);
                }));
                awaitGate(reserved);
                var loser = workers.submit(() -> {
                    competing.countDown();
                    second.run();
                });
                awaitGate(competing);
                assertThatThrownBy(() -> loser.get(250, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                commit.countDown();
                winner.get(5, TimeUnit.SECONDS);
                assertThatThrownBy(() -> loser.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(
                        legacyFirst ? ApiException.class : DataIntegrityViolationException.class);
            } finally {
                commit.countDown();
            }
        }

        assertThat(db.queryForObject("select subscription_id from plan_file_assignments where file_id = ?", Long.class, file))
                .isEqualTo(legacyFirst ? null : Long.valueOf(purchase.subscription()));
        assertThat(db.queryForObject("select file_id from coach_plans where id = ?", UUID.class, purchase.plan()))
                .isEqualTo(legacyFirst ? file : null);
    }

    @Test
    void assignmentIsScopedVersionedAndIdempotent() throws Exception {
        var purchase = purchase(db, null);
        var other = purchase(db, null);
        long secondSubscription = subscription(db, purchase.plan(), purchase.coach(), other.athlete(), "ACTIVE");
        UUID first = STORAGE.fileOwnedBy(purchase.coach());
        UUID latest = STORAGE.fileOwnedBy(purchase.coach());
        UUID secondProgram = STORAGE.fileOwnedBy(purchase.coach());

        assign(other.coach(), purchase.subscription(), first, 0).andExpect(status().isNotFound());
        assign(purchase.coach(), purchase.subscription(), STORAGE.fileOwnedBy(other.coach()), 0)
                .andExpect(status().isForbidden());
        var firstResponse = assign(purchase.coach(), purchase.subscription(), first, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.program_revision").value(1)).andReturn().getResponse();
        String firstTimestamp = JsonPath.read(firstResponse.getContentAsString(), "$.data.program_assigned_at");
        Instant persistedTimestamp = db.queryForObject("select assigned_at from plan_file_assignments where file_id = ?",
                (rs, row) -> rs.getObject(1, OffsetDateTime.class).toInstant(), first);
        assertThat(persistedTimestamp).isEqualTo(Instant.parse(firstTimestamp));
        assign(purchase.coach(), purchase.subscription(), first, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.program_revision").value(1))
                .andExpect(jsonPath("$.data.program_assigned_at").value(firstTimestamp));
        assign(purchase.coach(), purchase.subscription(), latest, 0).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROGRAM_REVISION_CONFLICT"));
        assign(purchase.coach(), purchase.subscription(), latest, 1).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.program_revision").value(2));
        assign(purchase.coach(), secondSubscription, first, 0).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROGRAM_FILE_ALREADY_ASSIGNED"));
        assign(purchase.coach(), secondSubscription, secondProgram, 0).andExpect(status().isOk());

        download(purchase.athlete(), secondSubscription).andExpect(status().isNotFound());
        download(other.athlete(), purchase.subscription()).andExpect(status().isNotFound());
        mvc.perform(get(ATHLETE_SUBSCRIPTIONS + "/{id}/program/download-url", purchase.subscription())
                        .with(actor(purchase.coach(), "COACH"))).andExpect(status().isForbidden());
        download(other.athlete(), secondSubscription).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.url").value(TestStorage.url(secondProgram.toString())));
        download(purchase.athlete(), purchase.subscription()).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.program_revision").value(2))
                .andExpect(jsonPath("$.data.url").value(TestStorage.url(latest.toString())));
        assertThat(STORAGE.requests.get(latest.toString()).getTtlSeconds()).isEqualTo(600);

        mvc.perform(put("/api/v1/plans/{plan_id}/file", purchase.plan()).with(actor(purchase.coach(), "COACH"))
                        .contentType("application/json").content("{\"file_id\":\"" + first + "\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROGRAM_FILE_ALREADY_ASSIGNED"));
    }

    @Test
    void missingAndInactiveFilesOrSubscriptionsDoNotGrantAccess() throws Exception {
        var purchase = purchase(db, null);
        long pending = subscription(db, purchase.plan(), purchase.coach(), purchase.athlete(), "PENDING_PAYMENT");
        long cancelled = subscription(db, purchase.plan(), purchase.coach(), purchase.athlete(), "CANCELLED");
        long expired = subscription(db, purchase.plan(), purchase.coach(), purchase.athlete(), "EXPIRED");
        UUID missing = UUID.randomUUID();
        UUID file = STORAGE.fileOwnedBy(purchase.coach());

        for (long inactive : new long[]{pending, cancelled, expired}) {
            assign(purchase.coach(), inactive, missing, 0).andExpect(status().isForbidden());
            download(purchase.athlete(), inactive).andExpect(status().isForbidden());
        }
        assign(purchase.coach(), purchase.subscription(), missing, 0).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("STORAGE_NOT_FOUND"));
        UUID otherPurpose = STORAGE.fileOwnedBy(purchase.coach());
        STORAGE.files.computeIfPresent(otherPurpose.toString(), (id, metadata) ->
                metadata.toBuilder().setPurpose(FilePurpose.COACH_CERTIFICATE).build());
        assign(purchase.coach(), purchase.subscription(), otherPurpose, 0).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PROGRAM_FILE"));
        assign(purchase.coach(), purchase.subscription(), file, 0).andExpect(status().isOk());
        STORAGE.files.remove(file.toString());
        download(purchase.athlete(), purchase.subscription()).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("STORAGE_NOT_FOUND"));
        assertThat(STORAGE.requests).doesNotContainKey(file.toString());

        db.update("update plan_subscriptions set ends_at = now() where id = ?", purchase.subscription());
        download(purchase.athlete(), purchase.subscription()).andExpect(status().isForbidden());
        assign(purchase.coach(), purchase.subscription(), missing, 1).andExpect(status().isForbidden());
        mvc.perform(get(COACH_SUBSCRIPTIONS).with(actor(purchase.coach(), "COACH")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.content[3].subscription_status").value("EXPIRED"))
                .andExpect(jsonPath("$.data.content[3].delivery_status").value("DELIVERED"));
    }

    @Test
    void concurrentRequestsCannotPublishTheSameRevisionOrShareAFile() throws Exception {
        var purchase = purchase(db, null);
        long otherAthlete = account(db, "ATHLETE", "Other athlete");
        long otherSubscription = subscription(db, purchase.plan(), purchase.coach(), otherAthlete, "ACTIVE");
        UUID file = STORAGE.fileOwnedBy(purchase.coach());
        UUID replacementA = STORAGE.fileOwnedBy(purchase.coach());
        UUID replacementB = STORAGE.fileOwnedBy(purchase.coach());

        try (var workers = Executors.newFixedThreadPool(2)) {
            var start = new CyclicBarrier(2);
            var claimA = workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return assign(purchase.coach(), purchase.subscription(), file, 0).andReturn().getResponse().getStatus();
            });
            var claimB = workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return assign(purchase.coach(), otherSubscription, file, 0).andReturn().getResponse().getStatus();
            });
            int first = claimA.get(10, TimeUnit.SECONDS);
            assertThat(new int[]{first, claimB.get(10, TimeUnit.SECONDS)}).containsExactlyInAnyOrder(200, 409);
            long claimedSubscription = first == 200 ? purchase.subscription() : otherSubscription;

            var replaceA = workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return assign(purchase.coach(), claimedSubscription, replacementA, 1).andReturn().getResponse().getStatus();
            });
            var replaceB = workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return assign(purchase.coach(), claimedSubscription, replacementB, 1).andReturn().getResponse().getStatus();
            });
            assertThat(new int[]{replaceA.get(10, TimeUnit.SECONDS), replaceB.get(10, TimeUnit.SECONDS)})
                    .containsExactlyInAnyOrder(200, 409);
            assertThat(db.queryForList("select revision from plan_file_assignments where subscription_id = ? order by revision",
                    Integer.class, claimedSubscription)).containsExactly(1, 2);
        }
    }

    @Test
    void signingEnforcesAbsoluteExpiryAndWholeSecondTtl() throws Exception {
        var purchase = purchase(db, null);
        UUID file = STORAGE.fileOwnedBy(purchase.coach());
        assign(purchase.coach(), purchase.subscription(), file, 0).andExpect(status().isOk());
        Instant end = setSubscriptionEnd(purchase.subscription(), 12_000);
        String validExpiry = end.minusSeconds(1).toString();
        STORAGE.expirations.put(file.toString(), request -> validExpiry);

        download(purchase.athlete(), purchase.subscription()).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.expires_at").value(validExpiry));
        assertThat(STORAGE.requests.get(file.toString()).getTtlSeconds()).isBetween(1, 11);

        for (String invalid : new String[]{end.plusSeconds(1).toString(), "2026-12-01T12:34:56", "", Instant.EPOCH.toString()}) {
            STORAGE.expirations.put(file.toString(), request -> invalid);
            download(purchase.athlete(), purchase.subscription()).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("STORAGE_INVALID_LINK"))
                    .andExpect(jsonPath("$.data.url").doesNotExist());
        }

        STORAGE.requests.remove(file.toString());
        setSubscriptionEnd(purchase.subscription(), 800);
        download(purchase.athlete(), purchase.subscription()).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SUBSCRIPTION_NOT_ACTIVE"));
        assertThat(STORAGE.requests).doesNotContainKey(file.toString());
    }

    @Test
    void signingThatFinishesPastSubscriptionEndReturnsNoLink() throws Exception {
        var purchase = purchase(db, null);
        UUID file = STORAGE.fileOwnedBy(purchase.coach());
        assign(purchase.coach(), purchase.subscription(), file, 0).andExpect(status().isOk());
        Instant end = setSubscriptionEnd(purchase.subscription(), 3_500);
        STORAGE.expirations.put(file.toString(), request -> {
            try {
                long waitMillis = Math.max(0, Duration.between(Instant.now(), end).toMillis());
                Thread.sleep(waitMillis + 100);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
            return Instant.now().plusSeconds(request.getTtlSeconds()).toString();
        });

        download(purchase.athlete(), purchase.subscription()).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SUBSCRIPTION_NOT_ACTIVE"))
                .andExpect(jsonPath("$.data.url").doesNotExist());
        assertThat(STORAGE.requests.get(file.toString()).getTtlSeconds()).isBetween(1, 3);
    }

    @Test
    void cancellationCommittedDuringSigningReturnsNoLink() throws Exception {
        var purchase = purchase(db, null);
        UUID file = STORAGE.fileOwnedBy(purchase.coach());
        assign(purchase.coach(), purchase.subscription(), file, 0).andExpect(status().isOk());

        downloadDuringChange(purchase, file,
                () -> db.update("update plan_subscriptions set status = 'CANCELLED' where id = ?", purchase.subscription()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SUBSCRIPTION_NOT_ACTIVE"))
                .andExpect(jsonPath("$.data.url").doesNotExist());
    }

    @Test
    void replacementCommittedDuringSigningReturnsNoSupersededLink() throws Exception {
        var purchase = purchase(db, null);
        UUID first = STORAGE.fileOwnedBy(purchase.coach());
        UUID next = STORAGE.fileOwnedBy(purchase.coach());
        assign(purchase.coach(), purchase.subscription(), first, 0).andExpect(status().isOk());

        downloadDuringChange(purchase, first,
                () -> programs.assign(purchase.coach(), purchase.subscription(), new AssignmentRequest(next, 1)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROGRAM_REVISION_CONFLICT"))
                .andExpect(jsonPath("$.data.url").doesNotExist());
        download(purchase.athlete(), purchase.subscription()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.url").value(TestStorage.url(next.toString())));
    }

    private ResultActions downloadDuringChange(Purchase purchase, UUID file, Runnable change) throws Exception {
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        STORAGE.expirations.put(file.toString(), request -> {
            started.countDown();
            awaitGate(finish);
            return Instant.now().plusSeconds(request.getTtlSeconds()).toString();
        });
        try (var workers = Executors.newSingleThreadExecutor()) {
            var result = workers.submit(() -> download(purchase.athlete(), purchase.subscription()));
            try {
                awaitGate(started);
                change.run();
            } finally {
                finish.countDown();
            }
            return result.get(5, TimeUnit.SECONDS);
        }
    }

    private Instant setSubscriptionEnd(long subscriptionId, long millisFromNow) {
        return db.queryForObject("""
                update plan_subscriptions set ends_at = now() + (? * interval '1 millisecond') where id = ? returning ends_at
                """, (rs, row) -> rs.getObject(1, OffsetDateTime.class).toInstant(), millisFromNow, subscriptionId);
    }

    private void legacyAttach(long planId, UUID fileId) {
        db.update("update coach_plans set file_id = ? where id = ?", fileId, planId);
    }

    private static void awaitGate(CountDownLatch gate) {
        try {
            if (!gate.await(5, TimeUnit.SECONDS)) throw new AssertionError("Timed out waiting for the other test thread");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private ResultActions assign(long coach, long subscription, UUID fileId, int expectedRevision) throws Exception {
        return mvc.perform(put(COACH_SUBSCRIPTIONS + "/{id}/program", subscription).with(actor(coach, "COACH"))
                .contentType("application/json").content("{\"file_id\":\"%s\",\"expected_revision\":%d}"
                        .formatted(fileId, expectedRevision)));
    }

    private ResultActions download(long athlete, long subscription) throws Exception {
        return mvc.perform(get(ATHLETE_SUBSCRIPTIONS + "/{id}/program/download-url", subscription).with(actor(athlete, "ATHLETE")));
    }

    private static RequestPostProcessor actor(long user, String role) {
        return jwt().jwt(token -> token.subject(Long.toString(user))).authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private record Purchase(long coach, long athlete, long plan, long subscription) { }

    private static Purchase purchase(JdbcTemplate db, UUID sharedFile) {
        long coach = account(db, "COACH", "Test Coach");
        long athlete = account(db, "ATHLETE", "Test Athlete");
        db.update("""
                insert into coach_profiles (user_id, display_name, bio, specialties, experience_years,
                    certifications, result_image_urls, status, created_at, updated_at)
                values (?, 'Test Coach', 'Test bio', '[]', 1, '[]', '[]', 'APPROVED', now(), now())
                """, coach);
        long plan = plan(db, coach, sharedFile);
        return new Purchase(coach, athlete, plan, subscription(db, plan, coach, athlete, "ACTIVE"));
    }

    private static long plan(JdbcTemplate db, long coach, UUID sharedFile) {
        return db.queryForObject("""
                insert into coach_plans (coach_user_id, title, price, duration_days, created_at, updated_at, file_id)
                values (?, 'Test plan', 10000, 30, now(), now(), ?) returning id
                """, Long.class, coach, sharedFile);
    }

    private static long account(JdbcTemplate db, String role, String displayName) {
        return db.queryForObject("""
                insert into users (email, password_hash, display_name, role, status, credentials_changed_at, created_at, updated_at)
                values (?, 'test-password-hash', ?, ?, 'ACTIVE', now(), now(), now()) returning id
                """, Long.class, UUID.randomUUID() + "@example.test", displayName, role);
    }

    private static long subscription(JdbcTemplate db, long plan, long coach, long athlete, String status) {
        return db.queryForObject("""
                insert into plan_subscriptions (plan_id, coach_id, athlete_id, status, starts_at, ends_at, created_at, updated_at)
                values (?, ?, ?, ?, now() - interval '1 day', now() + interval '1 day', now(), now()) returning id
                """, Long.class, plan, coach, athlete, status);
    }

    private static class TestStorage extends StorageServiceGrpc.StorageServiceImplBase {
        final Map<String, FileMetadata> files = new ConcurrentHashMap<>();
        final Map<String, CreatePrivateDownloadUrlRequest> requests = new ConcurrentHashMap<>();
        final Map<String, Function<CreatePrivateDownloadUrlRequest, String>> expirations = new ConcurrentHashMap<>();

        UUID fileOwnedBy(long coach) {
            UUID id = UUID.randomUUID();
            register(id, coach);
            return id;
        }

        void register(UUID id, long coach) {
            register(id, coach, Instant.now());
        }

        void register(UUID id, long coach, Instant createdAt) {
            files.put(id.toString(), FileMetadata.newBuilder().setFileId(id.toString()).setOwnerUserId(coach)
                    .setVisibility(FileVisibility.FILE_VISIBILITY_PRIVATE).setPurpose(FilePurpose.ATHLETE_PROGRAM)
                    .setStatus(FileStatus.FILE_STATUS_ACTIVE).setCreatedAt(createdAt.toString()).build());
        }

        @Override
        public void getFileMetadata(GetFileMetadataRequest request, StreamObserver<FileMetadataResponse> response) {
            var metadata = files.get(request.getFileId());
            if (metadata == null) {
                response.onError(Status.NOT_FOUND.asRuntimeException());
                return;
            }
            response.onNext(FileMetadataResponse.newBuilder().setFile(metadata).build());
            response.onCompleted();
        }

        @Override
        public void createPrivateDownloadUrl(CreatePrivateDownloadUrlRequest request,
                                            StreamObserver<PrivateDownloadUrlResponse> response) {
            requests.put(request.getFileId(), request);
            String expiresAt = expirations.getOrDefault(request.getFileId(),
                    link -> Instant.now().plusSeconds(link.getTtlSeconds()).toString()).apply(request);
            response.onNext(PrivateDownloadUrlResponse.newBuilder().setUrl(url(request.getFileId()))
                    .setExpiresAt(expiresAt).build());
            response.onCompleted();
        }

        static String url(String fileId) {
            return "https://storage.example.test/signed/" + fileId;
        }
    }
}
