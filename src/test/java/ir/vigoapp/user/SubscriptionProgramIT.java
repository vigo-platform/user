package ir.vigoapp.user;

import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import ir.vigoapp.contracts.storage.v1.*;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.AssignmentRequest;
import ir.vigoapp.user.service.plan.PlanPurchaseService;
import ir.vigoapp.user.service.plan.SubscriptionProgramService;
import ir.vigoapp.user.support.StorageTestTls;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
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
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.interfaces.RSAPublicKey;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real HTTP, Flyway/PostgreSQL and an mTLS Storage protocol harness. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=dev", "app.grpc.dev-plaintext-enabled=true", "app.grpc.port=0",
        "app.outbox.enabled=false", "management.server.port=0", "server.address=127.0.0.1",
        "app.jwt.issuer=https://auth.example.test", "app.jwt.audience=vigo-api",
        "spring.kafka.bootstrap-servers=127.0.0.1:1", "app.storage-grpc.timeout-ms=8000",
        "app.storage-grpc.upload-timeout-ms=5000", "app.subscription-program-upload.enabled=true"})
@AutoConfigureMockMvc
@Import(SubscriptionProgramIT.BodyContinueConfiguration.class)
@Testcontainers(disabledWithoutDocker = true)
class SubscriptionProgramIT {
    private static final String COACH_SUBSCRIPTIONS = "/api/v1/coaches/me/subscriptions";
    private static final String ATHLETE_SUBSCRIPTIONS = "/api/v1/users/me/subscriptions";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static final UUID SHARED_FILE = UUID.randomUUID();
    private static final UUID DETACHED_FILE = UUID.randomUUID();
    private static final UUID V17_ASSIGNED_FILE = UUID.randomUUID();
    private static final UUID CHECKOUT_KEY = UUID.randomUUID();
    private static final long CHECKOUT_ORDER = 810001L;
    private static final TestStorage STORAGE = new TestStorage();

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    @TempDir static Path certificates;
    @TempDir static Path stagingDirectory;
    private static Server storageServer;
    private static HttpServer jwks;
    private static KeyPair signingKey;
    private static Purchase existingPurchase;
    private static Purchase v17Delivery;
    private static Purchase v18Checkout;
    private static final UUID V20_REJECTION = UUID.randomUUID();

    @LocalServerPort int httpPort;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired PlanPurchaseService purchases;
    @Autowired SubscriptionProgramService programs;
    @Autowired PlatformTransactionManager transactionManager;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(source).target("16").load().migrate();
        var legacyDb = new JdbcTemplate(source);
        existingPurchase = purchase(legacyDb, DETACHED_FILE);
        legacyDb.update("update coach_plans set file_id = ? where id = ?", SHARED_FILE, existingPurchase.plan());
        Flyway.configure().dataSource(source).target("17").load().migrate();
        v17Delivery = purchase(legacyDb, null);
        legacyDb.update("""
                insert into plan_file_assignments (file_id, subscription_id, revision, assigned_at)
                values (?, ?, 1, now())
                """, V17_ASSIGNED_FILE, v17Delivery.subscription());
        Flyway.configure().dataSource(source).target("18").load().migrate();
        v18Checkout = purchase(legacyDb, null);
        legacyDb.update("""
                update plan_subscriptions set status = 'PENDING_PAYMENT', purchase_key = ?, order_id = ?,
                    quote_title = 'Original quote',
                    quote_amount = 10000, quote_currency = 'IRR', quote_duration_days = 30
                where id = ?
                """, CHECKOUT_KEY, CHECKOUT_ORDER, v18Checkout.subscription());
        Flyway.configure().dataSource(source).target("19").load().migrate();
        Flyway.configure().dataSource(source).target("20").load().migrate();
        var v20Upload = purchase(legacyDb, null);
        legacyDb.update("""
                insert into subscription_program_uploads
                    (correlation_id, subscription_id, coach_id, size_bytes, checksum_sha256, state, finished_at)
                values (?, ?, ?, 1, ?, 'REJECTED', now())
                """, V20_REJECTION, v20Upload.subscription(), v20Upload.coach(), "a".repeat(64));
        var pki = new StorageTestTls(certificates);
        var user = pki.clientIdentity("user", StorageTestTls.USER_IDENTITY);
        storageServer = pki.startServer(pki.serverIdentity(), STORAGE);

        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        signingKey = generator.generateKeyPair();
        var publicKey = new RSAKey.Builder((RSAPublicKey) signingKey.getPublic()).keyID("synthetic").build();
        byte[] jwksBody = new JWKSet(publicKey).toString().getBytes(StandardCharsets.UTF_8);
        jwks = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwks.createContext("/jwks", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwksBody.length);
                exchange.getResponseBody().write(jwksBody);
            }
        });
        jwks.start();

        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("app.jwt.jwks-uri", () -> "http://127.0.0.1:" + jwks.getAddress().getPort() + "/jwks");
        registry.add("app.storage-grpc.host", () -> "localhost");
        registry.add("app.storage-grpc.port", storageServer::getPort);
        registry.add("app.storage-grpc.trust-certificate", () -> pki.ca().toString());
        registry.add("app.storage-grpc.certificate", () -> user.certificate().toString());
        registry.add("app.storage-grpc.private-key", () -> user.key().toString());
        registry.add("app.subscription-program-upload.staging-directory", stagingDirectory::toString);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class BodyContinueConfiguration {
        @Bean
        WebServerFactoryCustomizer<TomcatServletWebServerFactory> continueWhenTheApplicationReads() {
            return factory -> factory.addConnectorCustomizers(connector -> {
                connector.setProperty("continueResponseTiming", "onRead");
                connector.setProperty("connectionTimeout", "30000");
            });
        }
    }

    @AfterAll
    static void stopFixtures() throws InterruptedException {
        if (jwks != null) jwks.stop(0);
        if (storageServer != null) storageServer.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        HTTP.close();
    }

    @Test
    void paidTermRequiresItsOwnSubmittedFormAndProtectsDraftsAndHistory() throws Exception {
        var term = purchase(db, UUID.randomUUID());
        long id = term.subscription();
        String coach = token(term.coach(), "COACH");
        String path = COACH_SUBSCRIPTIONS + "/" + id + "/program-files";
        db.update("update plan_subscriptions set order_id = 910001 where id = ?", id);
        long purchaseId = db.queryForObject("""
                insert into plan_purchases (coach_id, athlete_id, plan_id, purchase_key, quote_title, quote_amount,
                    quote_currency, quote_duration_days, order_id, subscription_id)
                values (?,?,?,?,'Workout',10000,'IRR',30,910001,?) returning id
                """, Long.class, term.coach(), term.athlete(), term.plan(), UUID.randomUUID(), id);
        db.update("insert into plan_purchase_assessment_scopes (purchase_id, form_version, services, features) values (?,1,jsonb_build_array('WORKOUT'),'[]')", purchaseId);
        assertUploadError(uploadText(id, coach, "blocked.txt"), 409, "ASSESSMENT_REQUIRED");
        assign(term.coach(), id, STORAGE.fileOwnedBy(term.coach()), 0)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ASSESSMENT_REQUIRED"));
        db.update("insert into subscription_assessments (subscription_id,revision,answers) values (?,1,'{}')", id);
        assertUploadError(uploadText(id, coach, "draft-blocked.txt"), 409, "ASSESSMENT_REQUIRED");
        assertThat(db.queryForObject("select count(*) from subscription_program_uploads where subscription_id = ?",
                Long.class, id)).isZero();
        db.update("update subscription_assessments set submitted_at=now() where subscription_id=?", id);
        UUID discarded = uploadedId(uploadText(id, coach, "discarded.txt"));
        mvc.perform(get(path).with(actor(term.coach(),"COACH"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].original_filename").value("discarded.txt"))
                .andExpect(jsonPath("$.data.content[0].file_status").value("DRAFT"));
        mvc.perform(get(path + "/" + discarded + "/download-url").with(actor(term.coach(),"COACH")))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
        download(term.athlete(), id).andExpect(status().isNotFound());
        mvc.perform(delete(path + "/" + discarded).with(actor(term.coach(),"COACH"))).andExpect(status().isOk());
        assertThat(STORAGE.files).doesNotContainKey(discarded.toString());
        UUID first = uploadedId(uploadText(id, coach, "first.txt"));
        UUID next = uploadedId(uploadText(id, coach, "next.txt"));
        assign(term.coach(), id, first, 0).andExpect(status().isOk());
        assign(term.coach(), id, next, 1).andExpect(status().isOk());
        mvc.perform(delete(path + "/" + first).with(actor(term.coach(),"COACH")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROGRAM_FILE_ALREADY_ASSIGNED"));
        mvc.perform(get(path).with(actor(term.coach(),"COACH"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(2))
                .andExpect(jsonPath("$.data.content[0].file_status").value("CURRENT"))
                .andExpect(jsonPath("$.data.content[1].file_status").value("SUPERSEDED"));
        download(term.athlete(), id).andExpect(status().isOk()).andExpect(jsonPath("$.data.program_revision").value(2));
    }

    @Test
    void coachUploadsDistinctPrivateFilesThenAssignsAndAthleteGetsTemporaryLink() throws Exception {
        var purchase = purchase(db, null);
        long otherAthlete = account(db, "ATHLETE", "Other Athlete");
        long secondSubscription = subscription(db, purchase.plan(), purchase.coach(), otherAthlete, "ACTIVE");
        String coach = token(purchase.coach(), "COACH");
        byte[] contents = "training program\n".repeat(8_193).getBytes(StandardCharsets.UTF_8);
        var uploaded = upload(purchase.subscription(), coach, "program.txt", contents);
        var secondUpload = upload(secondSubscription, coach, "program.txt", contents);
        assertThat(uploaded.statusCode()).isEqualTo(201);
        assertThat(secondUpload.statusCode()).isEqualTo(201);
        assertThat(uploaded.headers().firstValue("Cache-Control")).hasValue("no-store");
        String fileId = JsonPath.read(uploaded.body(), "$.data.file_id");
        String secondFileId = JsonPath.read(secondUpload.body(), "$.data.file_id");
        assertThat(fileId).isNotEqualTo(secondFileId);
        assertThat(JsonPath.<Map<String, Object>>read(uploaded.body(), "$.data")).containsOnlyKeys("file_id", "service");
        for (String id : List.of(fileId, secondFileId)) {
            var received = STORAGE.uploads.get(id);
            assertThat(received.metadata().getOwnerUserId()).isEqualTo(purchase.coach());
            assertThat(received.metadata().getVisibility()).isEqualTo(FileVisibility.FILE_VISIBILITY_PRIVATE);
            assertThat(received.metadata().getPurpose()).isEqualTo(FilePurpose.ATHLETE_PROGRAM);
            assertThat(received.chunks()).isGreaterThan(1);
            assertThat(received.largestChunk()).isLessThanOrEqualTo(32 * 1024);
            assertThat(received.bytes()).isEqualTo(contents);
        }
        String downloadPath = ATHLETE_SUBSCRIPTIONS + "/" + purchase.subscription() + "/program/download-url";
        String athlete = token(purchase.athlete(), "ATHLETE");
        assertThat(getProgramLink(downloadPath, athlete).statusCode()).isEqualTo(404);
        var assigned = send(request(COACH_SUBSCRIPTIONS + "/" + purchase.subscription() + "/program", coach)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("""
                        {"file_id":"%s","expected_revision":0}
                        """.formatted(fileId))));
        assertThat(assigned.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<Integer>read(assigned.body(), "$.data.program_revision")).isEqualTo(1);
        var download = getProgramLink(downloadPath, athlete);
        assertThat(download.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<String>read(download.body(), "$.data.url")).isEqualTo(TestStorage.url(fileId));
        Instant expiry = Instant.parse(JsonPath.read(download.body(), "$.data.expires_at"));
        assertThat(expiry).isAfter(Instant.now()).isBefore(Instant.now().plusSeconds(601));
        assertThat(getProgramLink(downloadPath, token(otherAthlete, "ATHLETE")).statusCode()).isEqualTo(404);
    }

    @Test
    void rejectsUploadsBeforeStorageForOtherRolesOwnersAndInactiveSubscriptions() throws Exception {
        var purchase = purchase(db, null);
        var other = purchase(db, null);
        long admin = account(db, "ADMIN", "Test Admin");
        int callsBefore = STORAGE.uploadCalls.get();
        long id = purchase.subscription();
        assertThat(uploadText(id, null, "program.txt").statusCode()).isEqualTo(401);
        assertThat(uploadText(id, token(purchase.athlete(), "ATHLETE"), "program.txt").statusCode()).isEqualTo(403);
        assertThat(uploadText(id, token(purchase.athlete(), "COACH"), "program.txt").statusCode()).isEqualTo(403);
        assertThat(uploadText(id, token(admin, "ADMIN"), "program.txt").statusCode()).isEqualTo(403);
        assertThat(uploadText(id, token(other.coach(), "COACH"), "program.txt").statusCode()).isEqualTo(404);
        assertThat(uploadHeadersOnly(id, null, 20 * 1024 * 1024)).isEqualTo(401);
        assertThat(uploadHeadersOnly(id, token(other.coach(), "COACH"), 20 * 1024 * 1024)).isEqualTo(404);

        String coach = token(purchase.coach(), "COACH");
        for (String state : List.of("PENDING_PAYMENT", "EXPIRED", "CANCELLED")) {
            long inactive = subscription(db, purchase.plan(), purchase.coach(), purchase.athlete(), state);
            assertThat(uploadHeadersOnly(inactive, coach, 20 * 1024 * 1024)).isEqualTo(403);
        }
        db.update("update plan_subscriptions set starts_at = now() + interval '1 hour' where id = ?", id);
        assertThat(uploadText(id, coach, "program.txt").statusCode()).isEqualTo(403);
        db.update("""
                update plan_subscriptions
                set starts_at = now() - interval '1 hour', ends_at = now() - interval '1 minute' where id = ?
                """, id);
        assertThat(uploadText(id, coach, "program.txt").statusCode()).isEqualTo(403);
        assertThat(STORAGE.uploadCalls.get()).isEqualTo(callsBefore);
    }

    @Test
    void rejectsMalformedAndOversizedMultipartAndTranslatesStorageFailures() throws Exception {
        var purchase = purchase(db, null);
        String coach = token(purchase.coach(), "COACH");
        long id = purchase.subscription();
        int callsBefore = STORAGE.uploadCalls.get();
        assertUploadError(upload(id, coach, "empty.txt", new byte[0]), 400, "INVALID_PROGRAM_FILE");
        assertThat(uploadHeadersOnly(id, coach, 21 * 1024 * 1024 + 1)).isEqualTo(413);
        assertUploadError(upload(id, coach, "large.txt", new byte[20 * 1024 * 1024 + 1]), 413,
                "PROGRAM_FILE_TOO_LARGE");
        assertThat(STORAGE.uploadCalls.get()).isEqualTo(callsBefore);

        assertUploadError(uploadText(id, coach, "invalid.exe"), 415, "UNSUPPORTED_MEDIA_TYPE");
        assertUploadError(uploadText(id, coach, "too-large.txt"), 413, "PROGRAM_FILE_TOO_LARGE");
        assertThat(db.queryForList("select state from subscription_program_uploads where subscription_id = ?", String.class, id))
                .containsExactly("OPEN", "OPEN");
        assign(purchase.coach(), id, STORAGE.legacyFile(purchase.coach(), "different bytes"), 0).andExpect(status().isOk());
        assertUploadError(uploadText(id, coach, "unavailable.txt"), 503, "STORAGE_UNAVAILABLE");
        assertUploadError(uploadText(id, coach, "terminal-error.txt"), 503, "STORAGE_UNAVAILABLE");
        assertUploadError(uploadText(id, coach, "unexpected-owner.txt"), 503, "STORAGE_INVALID_FILE_METADATA");
        assertUploadError(uploadText(id, coach, "deadline.txt"), 503, "STORAGE_UNAVAILABLE");
        assertThat(STORAGE.uploadCalls.get()).isEqualTo(callsBefore + 6);
    }

    @Test
    void uploadedFileCanOnlyBeAssignedToItsOriginAtEveryRevision() throws Exception {
        var purchase = purchase(db, null);
        long otherAthlete = account(db, "ATHLETE", "Other athlete");
        long other = subscription(db, purchase.plan(), purchase.coach(), otherAthlete, "ACTIVE");
        String coach = token(purchase.coach(), "COACH");
        UUID first = uploadedId(uploadText(purchase.subscription(), coach, "origin.txt"));
        var persisted = uploadRecord(purchase.subscription(), first);
        assertThat(persisted).containsEntry("coach_id", purchase.coach()).containsEntry("state", "READY");
        assertThat(persisted.get("correlation_id").toString()).isEqualTo(
                STORAGE.uploads.get(first.toString()).metadata().getCorrelationId());
        assertThat(persisted.get("checksum_sha256")).isEqualTo(STORAGE.files.get(first.toString()).getChecksumSha256());
        assign(purchase.coach(), other, first, 0).andExpect(status().isConflict());
        assertThatThrownBy(() -> legacyAttach(purchase.plan(), first)).isInstanceOf(DataIntegrityViolationException.class);

        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var correct = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return assign(purchase.coach(), purchase.subscription(), first, 0).andReturn().getResponse().getStatus();
            });
            var wrong = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return assign(purchase.coach(), other, first, 0).andReturn().getResponse().getStatus();
            });
            assertThat(correct.get(10, TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(wrong.get(10, TimeUnit.SECONDS)).isEqualTo(409);
        }
        UUID legacy = STORAGE.fileOwnedBy(purchase.coach());
        assign(purchase.coach(), other, legacy, 0).andExpect(status().isOk());
        UUID replacement = uploadedId(uploadText(purchase.subscription(), coach, "revision.txt"));
        assign(purchase.coach(), other, replacement, 1).andExpect(status().isConflict());
        assign(purchase.coach(), purchase.subscription(), replacement, 1)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.program_revision").value(2));
        assign(purchase.coach(), purchase.subscription(), replacement, 1).andExpect(status().isOk());
        assertThat(db.queryForObject("select subscription_id from plan_file_assignments where file_id = ?", Long.class,
                replacement)).isEqualTo(purchase.subscription());
    }

    @Test
    void suspensionDuringRpcQuarantinesTheCommittedFileAndWithholdsTheId() throws Exception {
        var purchase = purchase(db, null);
        String coach = token(purchase.coach(), "COACH");
        String filename = "suspend-in-flight.txt";
        var gate = new UploadGate();
        STORAGE.uploadGates.put(filename, gate);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var uploading = pool.submit(() -> uploadText(purchase.subscription(), coach, filename));
            try {
                awaitGate(gate.entered());
                db.update("update users set status = 'SUSPENDED' where id = ?", purchase.coach());
            } finally {
                gate.release().countDown();
            }
            assertUploadError(uploading.get(10, TimeUnit.SECONDS), 403, "FORBIDDEN");
        } finally {
            STORAGE.uploadGates.remove(filename);
        }
        UUID fileId = STORAGE.findUploaded(filename);
        assertThat(uploadRecord(purchase.subscription(), fileId)).containsEntry("state", "QUARANTINED");
        db.update("update users set status = 'ACTIVE' where id = ?", purchase.coach());
        assign(purchase.coach(), purchase.subscription(), fileId, 0).andExpect(status().isConflict());
    }

    @Test
    void roleChangeAfterBodyReadBeginsIsDeniedBeforeTheRpc() throws Exception {
        var purchase = purchase(db, null);
        String coach = token(purchase.coach(), "COACH");
        byte[] body = socketMultipart();
        int calls = STORAGE.uploadCalls.get();
        try (var socket = new Socket("127.0.0.1", httpPort)) {
            var reader = sendUploadHeaders(socket, purchase.subscription(), coach, body.length);
            assertThat(readStatus(reader)).isEqualTo(100);
            db.update("update users set role = 'ATHLETE' where id = ?", purchase.coach());
            socket.getOutputStream().write(body);
            assertThat(readStatus(reader)).isEqualTo(403);
        }
        assertThat(STORAGE.uploadCalls.get()).isEqualTo(calls);
        assertThat(db.queryForObject("select count(*) from subscription_program_uploads where subscription_id = ?",
                Long.class, purchase.subscription())).isZero();
    }

    @Test
    void elapsedBodyBudgetRejectsInputThatArrivesTooLate() throws Exception {
        var purchase = purchase(db, null);
        String coach = token(purchase.coach(), "COACH");
        byte[] body = socketMultipart();
        int calls = STORAGE.uploadCalls.get();
        try (var socket = new Socket("127.0.0.1", httpPort)) {
            var reader = sendUploadHeaders(socket, purchase.subscription(), coach, body.length);
            assertThat(readStatus(reader)).isEqualTo(100);
            Thread.sleep(Duration.ofMillis(15_200));
            socket.getOutputStream().write(body);
            assertThat(readStatus(reader)).isEqualTo(408);
        }
        assertThat(STORAGE.uploadCalls.get()).isEqualTo(calls);
    }

    @Test
    void committedUploadWithLostReplyLeavesCorrelatedOpenAttemptAndBlocksUnboundAssignment() throws Exception {
        var purchase = purchase(db, null);
        String coach = token(purchase.coach(), "COACH");
        assertUploadError(uploadText(purchase.subscription(), coach, "commit-then-timeout.txt"), 503, "STORAGE_UNAVAILABLE");
        UUID fileId = STORAGE.findUploaded("commit-then-timeout.txt");
        var metadata = STORAGE.uploads.get(fileId.toString()).metadata();
        var attempt = db.queryForMap("""
                select state, file_id, subscription_id, coach_id, checksum_sha256
                from subscription_program_uploads where correlation_id = ?
                """, UUID.fromString(metadata.getCorrelationId()));
        assertThat(attempt).containsEntry("state", "OPEN").containsEntry("file_id", null)
                .containsEntry("subscription_id", purchase.subscription()).containsEntry("coach_id", purchase.coach())
                .containsEntry("checksum_sha256", STORAGE.files.get(fileId.toString()).getChecksumSha256());
        assign(purchase.coach(), purchase.subscription(), fileId, 0).andExpect(status().isConflict());
        assertThatThrownBy(() -> legacyAttach(purchase.plan(), fileId)).isInstanceOf(DataIntegrityViolationException.class);
        var other = purchase(db, null);
        assign(other.coach(), other.subscription(), STORAGE.fileOwnedBy(other.coach()), 0).andExpect(status().isOk());
    }

    @Test
    void oversizedStorageResponseKeepsTheCommittedFileOpenAndAllowsProvenUnrelatedLegacyOperations() throws Exception {
        var purchase = purchase(db, null);
        long otherAthlete = account(db, "ATHLETE", "Other athlete");
        long otherSubscription = subscription(db, purchase.plan(), purchase.coach(), otherAthlete, "ACTIVE");
        UUID existingShared = STORAGE.fileOwnedBy(purchase.coach());
        STORAGE.files.computeIfPresent(existingShared.toString(), (key, value) ->
                value.toBuilder().setPurpose(FilePurpose.INTERNAL_DOCUMENT).build());
        legacyAttach(purchase.plan(), existingShared);
        legacyAttach(purchase.plan(), null);
        assertUploadError(uploadText(purchase.subscription(), token(purchase.coach(), "COACH"), "oversized-response.txt"),
                503, "STORAGE_UNAVAILABLE");
        UUID ambiguous = STORAGE.findUploaded("oversized-response.txt");
        var received = STORAGE.uploads.get(ambiguous.toString());
        UUID correlation = UUID.fromString(received.metadata().getCorrelationId());
        assertThat(db.queryForMap("select state, file_id, checksum_sha256 from subscription_program_uploads where correlation_id = ?",
                correlation)).containsEntry("state", "OPEN").containsEntry("file_id", null)
                .containsEntry("checksum_sha256", STORAGE.files.get(ambiguous.toString()).getChecksumSha256());

        assign(purchase.coach(), otherSubscription, ambiguous, 0).andExpect(status().isConflict());
        attach(purchase, ambiguous).andExpect(status().isConflict());
        UUID identical = STORAGE.legacyFile(purchase.coach(), new String(received.bytes(), StandardCharsets.UTF_8));
        assign(purchase.coach(), otherSubscription, identical, 0).andExpect(status().isConflict());
        assign(purchase.coach(), otherSubscription, STORAGE.fileOwnedBy(purchase.coach()), 0)
                .andExpect(status().isConflict());
        attach(purchase, existingShared).andExpect(status().isConflict());
        assertThat(db.queryForObject("""
                select count(*) from plan_file_assignments
                where file_id = ? and subscription_id is null and upload_subscription_id is null
                """, Long.class, existingShared)).isEqualTo(1L);

        // Same-length different bytes exercise the digest check independently from the size check.
        String distinct = "x".repeat(received.bytes().length);
        UUID unrelated = STORAGE.legacyFile(purchase.coach(), distinct);
        assign(purchase.coach(), otherSubscription, unrelated, 0).andExpect(status().isOk());
        UUID document = STORAGE.legacyFile(purchase.coach(), distinct);
        STORAGE.files.computeIfPresent(document.toString(), (key, value) ->
                value.toBuilder().setPurpose(FilePurpose.INTERNAL_DOCUMENT).build());
        attach(purchase, document).andExpect(status().isOk());

        // Simulate an operator identifying the committed file and quarantining it under the coach lock.
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            db.queryForObject("select id from users where id = ? for update", Long.class, purchase.coach());
            db.update("""
                    update subscription_program_uploads set file_id = ?, state = 'QUARANTINED', finished_at = clock_timestamp()
                    where correlation_id = ?
                    """, ambiguous, correlation);
            db.update("insert into plan_file_assignments (file_id, upload_subscription_id) values (?, ?)",
                    ambiguous, purchase.subscription());
        });
        assign(purchase.coach(), otherSubscription, ambiguous, 1).andExpect(status().isConflict());
        attach(purchase, ambiguous).andExpect(status().isConflict());
        // With no unidentified attempt left, historic files lacking a digest work normally.
        attach(purchase, existingShared).andExpect(status().isOk());
        assign(purchase.coach(), purchase.subscription(), STORAGE.fileOwnedBy(purchase.coach()), 0)
                .andExpect(status().isOk());
    }

    @Test
    void bothDatabaseGuardsRejectWritersWithAPredatingRepeatableReadSnapshot() {
        for (boolean shared : List.of(false, true)) {
            var purchase = purchase(db, null);
            UUID file = STORAGE.fileOwnedBy(purchase.coach());
            var stale = new TransactionTemplate(transactionManager);
            stale.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            var fresh = new TransactionTemplate(transactionManager);
            fresh.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            fresh.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            Runnable write = shared ? () -> legacyAttach(purchase.plan(), file) : () -> db.update("""
                    insert into plan_file_assignments (file_id, subscription_id, revision, assigned_at)
                    values (?, ?, 1, now())
                    """, file, purchase.subscription());
            assertThatThrownBy(() -> stale.executeWithoutResult(status -> {
                assertThat(openAttempts(purchase.coach())).isZero();
                fresh.executeWithoutResult(insert -> db.update("""
                        insert into subscription_program_uploads
                            (correlation_id, subscription_id, coach_id, size_bytes, checksum_sha256)
                        values (?, ?, ?, 1, ?)
                        """, UUID.randomUUID(), purchase.subscription(), purchase.coach(), "a".repeat(64)));
                write.run();
            })).isInstanceOfSatisfying(DataIntegrityViolationException.class, failure -> {
                assertThat(failure.getMostSpecificCause()).isInstanceOfSatisfying(SQLException.class,
                        sql -> {
                            assertThat(sql.getSQLState()).isEqualTo("23514");
                            assertThat(sql.getMessage()).contains("Program file writes require READ COMMITTED isolation");
                        });
            });
            assertThat(openAttempts(purchase.coach())).isEqualTo(1);
            assertThatThrownBy(write::run).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(db.queryForObject("select count(*) from plan_file_assignments where file_id = ?", Long.class, file))
                    .isZero();
        }
    }

    @Test
    void v21ReopensV20RejectionsWhoseOutcomeCannotBeEstablished() {
        var attempt = db.queryForMap("""
                select state, finished_at from subscription_program_uploads where correlation_id = ?
                """, V20_REJECTION);
        assertThat(attempt).containsEntry("state", "OPEN").containsEntry("finished_at", null);
    }

    @Test
    void migratedCheckoutActivatesButCannotReceiveANewProgramWithoutAnAssessmentScope() throws Exception {
        long checkoutSubscription = v18Checkout.subscription();
        var checkout = db.queryForMap("""
                select purchase_key, subscription_id, order_id, quote_title from plan_purchases where id = ?
                """, checkoutSubscription);
        assertThat(checkout).containsEntry("purchase_key", CHECKOUT_KEY)
                .containsEntry("subscription_id", checkoutSubscription).containsEntry("order_id", CHECKOUT_ORDER)
                .containsEntry("quote_title", "Original quote");

        String coach = token(v18Checkout.coach(), "COACH");
        assertUploadError(uploadText(checkoutSubscription, coach, "checkout-program.txt"),
                403, "SUBSCRIPTION_NOT_ACTIVE");
        Instant settledAt = Instant.now().minusSeconds(1);
        purchases.activate(checkoutSubscription, CHECKOUT_ORDER, settledAt);
        purchases.activate(checkoutSubscription, CHECKOUT_ORDER, settledAt.plusSeconds(1));
        assertThat(db.queryForObject("select status from plan_subscriptions where id = ?", String.class,
                checkoutSubscription)).isEqualTo("ACTIVE");
        assertUploadError(uploadText(checkoutSubscription, coach, "checkout-program.txt"),
                409, "ASSESSMENT_SCOPE_UNAVAILABLE");
        assign(v18Checkout.coach(), checkoutSubscription, STORAGE.fileOwnedBy(v18Checkout.coach()), 0)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ASSESSMENT_SCOPE_UNAVAILABLE"));
    }

    @Test
    void profileImageMultipartStillUsesPublicStorageAndLinksTheCoach() throws Exception {
        var purchase = purchase(db, null);
        byte[] png = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aK3cAAAAASUVORK5CYII=");
        String path = "/api/v1/coaches/me/profile-image";
        var denied = multipartUpload(path, token(purchase.athlete(), "ATHLETE"), "avatar.png", "image/png", png);
        assertThat(denied.statusCode()).isEqualTo(403);

        var response = multipartUpload(path, token(purchase.coach(), "COACH"), "avatar.png", "image/png", png);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        String fileId = JsonPath.read(response.body(), "$.data.profile_image_file_id");
        assertThat(JsonPath.<String>read(response.body(), "$.data.profile_image_url"))
                .isEqualTo(TestStorage.publicImageUrl(fileId));
        var stored = STORAGE.uploads.get(fileId);
        assertThat(stored.metadata().getOwnerUserId()).isEqualTo(purchase.coach());
        assertThat(stored.metadata().getVisibility()).isEqualTo(FileVisibility.FILE_VISIBILITY_PUBLIC);
        assertThat(stored.metadata().getPurpose()).isEqualTo(FilePurpose.PROFILE_IMAGE);
        assertThat(stored.metadata().hasCorrelationId()).isFalse();
        assertThat(stored.bytes()).isEqualTo(png);
        assertThat(db.queryForObject("select profile_image_file_id from coach_profiles where user_id = ?", UUID.class,
                purchase.coach())).isEqualTo(UUID.fromString(fileId));
        assertThat(openAttempts(purchase.coach())).isZero();
    }

    private long openAttempts(long coachId) {
        return db.queryForObject("select count(*) from subscription_program_uploads where coach_id = ? and state = 'OPEN'",
                Long.class, coachId);
    }

    private ResultActions attach(Purchase purchase, UUID fileId) throws Exception {
        return mvc.perform(put("/api/v1/coaches/plans/{plan_id}/file", purchase.plan()).with(actor(purchase.coach(), "COACH"))
                .contentType("application/json").content("{\"file_id\":\"" + fileId + "\"}"));
    }

    @Test
    void aBindingConflictWithholdsTheFileAndRecordsTheKnownUuid() throws Exception {
        var purchase = purchase(db, null);
        String coach = token(purchase.coach(), "COACH");
        String filename = "reservation-conflict.txt";
        var gate = new UploadGate();
        STORAGE.uploadGates.put(filename, gate);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var uploading = pool.submit(() -> uploadText(purchase.subscription(), coach, filename));
            UUID fileId;
            try {
                awaitGate(gate.entered());
                fileId = STORAGE.findUploaded(filename);
                db.update("insert into plan_file_assignments (file_id) values (?)", fileId);
            } finally {
                gate.release().countDown();
            }
            assertUploadError(uploading.get(10, TimeUnit.SECONDS), 409, "PROGRAM_FILE_ALREADY_ASSIGNED");
            assertThat(uploadRecord(purchase.subscription(), fileId)).containsEntry("state", "QUARANTINED");
            assign(purchase.coach(), purchase.subscription(), fileId, 0).andExpect(status().isConflict());
            assertThatThrownBy(() -> legacyAttach(purchase.plan(), fileId)).isInstanceOf(DataIntegrityViolationException.class);
        } finally {
            STORAGE.uploadGates.remove(filename);
        }
    }

    @Test
    void failedReservationWriteKeepsTheValidatedIdInAnUnassignableOpenAttempt() throws Exception {
        var purchase = purchase(db, null);
        String coach = token(purchase.coach(), "COACH");
        String filename = "binding-write-failure.txt";
        var gate = new UploadGate();
        STORAGE.uploadGates.put(filename, gate);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var uploading = pool.submit(() -> uploadText(purchase.subscription(), coach, filename));
            try {
                awaitGate(gate.entered());
                UUID fileId = STORAGE.findUploaded(filename);
                db.execute("alter table plan_file_assignments add constraint fail_test_reservation "
                        + "check (file_id <> '" + fileId + "'::uuid)");
                gate.release().countDown();
                assertUploadError(uploading.get(10, TimeUnit.SECONDS), 503, "PROGRAM_UPLOAD_UNAVAILABLE");
                var attempt = db.queryForMap("select state, file_id from subscription_program_uploads where subscription_id = ?",
                        purchase.subscription());
                assertThat(attempt).containsEntry("state", "OPEN").containsEntry("file_id", fileId);
                assertThat(db.queryForObject("select count(*) from plan_file_assignments where file_id = ?", Long.class,
                        fileId)).isZero();
            } finally {
                gate.release().countDown();
                db.execute("alter table plan_file_assignments drop constraint if exists fail_test_reservation");
            }
        } finally {
            STORAGE.uploadGates.remove(filename);
        }
    }

    @Test
    void v17DeliveriesSurviveTheForwardMigrationAndCanBeReplaced() throws Exception {
        var purchase = v17Delivery;
        STORAGE.register(V17_ASSIGNED_FILE, purchase.coach());
        assign(purchase.coach(), purchase.subscription(), V17_ASSIGNED_FILE, 0)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.program_revision").value(1));
        download(purchase.athlete(), purchase.subscription())
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.url").value(TestStorage.url(V17_ASSIGNED_FILE.toString())));
        assign(purchase.coach(), purchase.subscription(), STORAGE.fileOwnedBy(purchase.coach()), 1)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.program_revision").value(2));
    }

    @Test
    void concurrentUploadsRejectExcessBeforeReadingAndLeaveOrdinaryRequestsAvailable() throws Exception {
        var purchase = purchase(db, null);
        String coach = token(purchase.coach(), "COACH");
        var first = new UploadGate();
        var second = new UploadGate();
        STORAGE.uploadGates.put("slot-one.txt", first);
        STORAGE.uploadGates.put("slot-two.txt", second);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var uploadingFirst = pool.submit(() -> uploadText(purchase.subscription(), coach, "slot-one.txt"));
            var uploadingSecond = pool.submit(() -> uploadText(purchase.subscription(), coach, "slot-two.txt"));
            try {
                awaitGate(first.entered());
                awaitGate(second.entered());
                assertThat(uploadHeadersOnly(purchase.subscription(), coach, 20 * 1024 * 1024)).isEqualTo(429);
                assertThat(send(request(COACH_SUBSCRIPTIONS, coach).GET()).statusCode()).isEqualTo(200);
            } finally {
                first.release().countDown();
                second.release().countDown();
            }
            uploadedId(uploadingFirst.get(10, TimeUnit.SECONDS));
            uploadedId(uploadingSecond.get(10, TimeUnit.SECONDS));
            uploadedId(uploadText(purchase.subscription(), coach, "slot-returned.txt"));
            try (var staged = java.nio.file.Files.list(stagingDirectory)) {
                assertThat(staged.toList()).isEmpty();
            }
        } finally {
            STORAGE.uploadGates.remove("slot-one.txt");
            STORAGE.uploadGates.remove("slot-two.txt");
        }
    }

    @Test
    void rejectsUnexpectedDuplicateAndAmbiguousMultipartParts() throws Exception {
        var purchase = purchase(db, null);
        String coach = token(purchase.coach(), "COACH");
        String path = COACH_SUBSCRIPTIONS + "/" + purchase.subscription() + "/program-files";
        String good = "--synthetic\r\nContent-Disposition: form-data; name=\"file\"; filename=\"p.txt\"\r\n\r\nbytes\r\n";
        String wrongName = good.replace("name=\"file\"", "name=\"unexpected\"");
        String close = "--synthetic--\r\n";
        int before = STORAGE.uploadCalls.get();
        assertUploadError(send(request(path, coach).header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("bytes"))), 415, "UNSUPPORTED_MEDIA_TYPE");
        for (String invalid : List.of(wrongName + close, good + good + close, good + wrongName + close,
                good.replace("name=\"file\"", "name=\"other\"; name=\"file\"") + close,
                good.replace("\r\n\r\n", "\r\nContent-Type: multipart/mixed; boundary=nested\r\n\r\n") + close,
                good + close + "trailer", good, close)) {
            assertUploadError(send(request(path, coach).header("Content-Type", "multipart/form-data; boundary=synthetic")
                    .POST(HttpRequest.BodyPublishers.ofString(invalid))), 400, "INVALID_MULTIPART");
        }
        assertUploadError(send(request(path, coach).header("Content-Type", "multipart/form-data; boundary=synthetic; boundary=other")
                .POST(HttpRequest.BodyPublishers.ofString(good + close))), 400, "INVALID_MULTIPART");
        assertThat(STORAGE.uploadCalls.get()).isEqualTo(before);
    }

    @Test
    void existingHttpErrorsRetainBaselineSemanticsWithUploadEnabled() throws Exception {
        var purchase = purchase(db, null);
        String athlete = token(purchase.athlete(), "ATHLETE");
        for (String mediaType : List.of("text/plain", "multipart/form-data")) {
            assertUploadError(send(request("/api/v1/users/me", athlete).header("Content-Type", mediaType)
                    .PUT(HttpRequest.BodyPublishers.ofString("invalid"))), 500, "INTERNAL_SERVER_ERROR");
        }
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
        mvc.perform(get("/api/v1/coaches/plans/{plan_id}/file/download-url", purchase.plan()).with(actor(purchase.athlete(), "ATHLETE")))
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

        mvc.perform(get("/api/v1/coaches/plans/{plan_id}/file/download-url", purchase.plan()).with(actor(otherAthlete, "ATHLETE")))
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

        mvc.perform(put("/api/v1/coaches/plans/{plan_id}/file", purchase.plan()).with(actor(purchase.coach(), "COACH"))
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

    private HttpResponse<String> uploadText(long subscription, String token, String filename) throws Exception {
        return upload(subscription, token, filename, "training program\n".getBytes(StandardCharsets.UTF_8));
    }

    private int uploadHeadersOnly(long subscription, String token, int length) throws Exception {
        try (var socket = new Socket("127.0.0.1", httpPort)) {
            var reader = sendUploadHeaders(socket, subscription, token, length);
            // The body is deliberately never written.
            return readStatus(reader);
        }
    }

    private BufferedReader sendUploadHeaders(Socket socket, long subscription, String token, int length) throws Exception {
        socket.setSoTimeout(4_000);
        String authorization = token == null ? "" : "Authorization: Bearer " + token + "\r\n";
        String request = "POST " + COACH_SUBSCRIPTIONS + "/" + subscription + "/program-files HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + httpPort + "\r\nConnection: close\r\nExpect: 100-continue\r\n"
                + "Content-Type: multipart/form-data; boundary=synthetic\r\nContent-Length: " + length + "\r\n"
                + authorization + "\r\n";
        socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
    }

    private static int readStatus(BufferedReader reader) throws Exception {
        String status = reader.readLine();
        assertThat(status).startsWith("HTTP/1.1 ");
        String header;
        while ((header = reader.readLine()) != null && !header.isEmpty()) {
            // Read through the headers so the next status can follow a 100 response.
        }
        return Integer.parseInt(status.substring(9, 12));
    }

    private static byte[] socketMultipart() {
        return ("--synthetic\r\nContent-Disposition: form-data; name=\"file\"; filename=\"program.txt\"\r\n\r\n"
                + "program bytes\r\n--synthetic--\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    private Map<String, Object> uploadRecord(long subscriptionId, UUID fileId) {
        return db.queryForMap("""
                select coach_id, correlation_id, state, checksum_sha256
                from subscription_program_uploads where subscription_id = ? and file_id = ?
                """, subscriptionId, fileId);
    }

    private static UUID uploadedId(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return UUID.fromString(JsonPath.read(response.body(), "$.data.file_id"));
    }

    private HttpResponse<String> upload(long subscription, String token, String filename, byte[] contents) throws Exception {
        return multipartUpload(COACH_SUBSCRIPTIONS + "/" + subscription + "/program-files", token,
                filename, "text/plain", contents);
    }

    private HttpResponse<String> multipartUpload(String path, String token, String filename, String contentType,
                                                 byte[] contents) throws Exception {
        String boundary = "synthetic-" + UUID.randomUUID();
        String header = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                + filename + "\"\r\nContent-Type: " + contentType + "\r\n\r\n";
        return send(request(path, token)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("X-User-Id", "999999").header("X-User-Role", "COACH")
                .POST(HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofString(header),
                        HttpRequest.BodyPublishers.ofByteArray(contents),
                        HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"))));
    }

    private HttpResponse<String> getProgramLink(String path, String token) throws Exception {
        return send(request(path, token).GET());
    }

    private HttpRequest.Builder request(String path, String token) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + httpPort + path))
                .timeout(Duration.ofSeconds(12));
        if (token != null) request.header("Authorization", "Bearer " + token);
        return request;
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String token(long id, String role) throws Exception {
        var claims = new JWTClaimsSet.Builder().subject(Long.toString(id)).claim("roles", List.of(role))
                .claim("token_use", "access").issuer("https://auth.example.test").audience("vigo-api")
                .expirationTime(Date.from(Instant.now().plusSeconds(600))).build();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).type(new JOSEObjectType("at+jwt"))
                .keyID("synthetic").build(), claims);
        jwt.sign(new RSASSASigner(signingKey.getPrivate()));
        return jwt.serialize();
    }

    private static void assertUploadError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JsonPath.<String>read(response.body(), "$.code")).isEqualTo(code);
        assertThat(JsonPath.<Object>read(response.body(), "$.data")).isNull();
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

    private record UploadGate(CountDownLatch entered, CountDownLatch release) {
        UploadGate() {
            this(new CountDownLatch(1), new CountDownLatch(1));
        }
    }

    private static class TestStorage extends StorageServiceGrpc.StorageServiceImplBase {
        final Map<String, FileMetadata> files = new ConcurrentHashMap<>();
        final Map<String, CreatePrivateDownloadUrlRequest> requests = new ConcurrentHashMap<>();
        final Map<String, Function<CreatePrivateDownloadUrlRequest, String>> expirations = new ConcurrentHashMap<>();
        final Map<String, ReceivedUpload> uploads = new ConcurrentHashMap<>();
        final AtomicInteger uploadCalls = new AtomicInteger();
        final Map<String, UploadGate> uploadGates = new ConcurrentHashMap<>();

        record ReceivedUpload(UploadMetadata metadata, byte[] bytes, int chunks, int largestChunk) { }

        UUID findUploaded(String filename) {
            return uploads.entrySet().stream().filter(upload -> filename.equals(upload.getValue().metadata().getOriginalFilename()))
                    .map(upload -> UUID.fromString(upload.getKey())).findFirst().orElseThrow();
        }

        @Override
        public StreamObserver<UploadFileRequest> uploadFile(StreamObserver<UploadFileResponse> response) {
            uploadCalls.incrementAndGet();
            return new StreamObserver<>() {
                private final ByteArrayOutputStream content = new ByteArrayOutputStream();
                private UploadMetadata metadata;
                private int chunks;
                private int largestChunk;
                private boolean rejected;

                @Override
                public void onNext(UploadFileRequest request) {
                    if (rejected) return;
                    if (metadata == null && request.hasMetadata()) {
                        metadata = request.getMetadata();
                        return;
                    }
                    if (metadata != null && request.hasChunk() && !request.getChunk().isEmpty()) {
                        byte[] chunk = request.getChunk().toByteArray();
                        content.writeBytes(chunk);
                        chunks++;
                        largestChunk = Math.max(largestChunk, chunk.length);
                        return;
                    }
                    rejected = true;
                    response.onError(Status.INVALID_ARGUMENT.asRuntimeException());
                }

                @Override
                public void onError(Throwable error) { }

                @Override
                public void onCompleted() {
                    if (rejected) return;
                    if (metadata == null || content.size() == 0) {
                        response.onError(Status.INVALID_ARGUMENT.asRuntimeException());
                        return;
                    }
                    String filename = metadata.getOriginalFilename();
                    String suffix = metadata.getPurpose() == FilePurpose.PROFILE_IMAGE ? ".png" : ".txt";
                    if (!filename.endsWith(suffix)) {
                        response.onError(Status.INVALID_ARGUMENT.withDescription("Unsupported file type").asRuntimeException());
                        return;
                    }
                    if ("too-large.txt".equals(filename)) {
                        response.onError(Status.RESOURCE_EXHAUSTED.withDescription("File exceeds the size limit").asRuntimeException());
                        return;
                    }
                    if ("unavailable.txt".equals(filename)) {
                        response.onError(Status.FAILED_PRECONDITION.asRuntimeException());
                        return;
                    }
                    if ("deadline.txt".equals(filename)) return;

                    String id = UUID.randomUUID().toString();
                    byte[] bytes = content.toByteArray();
                    var file = FileMetadata.newBuilder().setFileId(id)
                            .setOwnerUserId("unexpected-owner.txt".equals(filename) ? 1 : metadata.getOwnerUserId())
                            .setVisibility(metadata.getVisibility()).setPurpose(metadata.getPurpose())
                            .setOriginalFilename(filename).setContentType(metadata.getContentType())
                            .setStatus(FileStatus.FILE_STATUS_ACTIVE).setCreatedAt(Instant.now().toString())
                            .setSizeBytes(bytes.length).setChecksumSha256(sha256(bytes)).build();
                    if (!"terminal-error.txt".equals(filename)) {
                        files.put(id, file);
                        uploads.put(id, new ReceivedUpload(metadata, bytes, chunks, largestChunk));
                        var gate = uploadGates.get(filename);
                        if (gate != null) {
                            gate.entered().countDown();
                            awaitGate(gate.release());
                        }
                        if ("commit-then-timeout.txt".equals(filename)) return;
                        var reply = "oversized-response.txt".equals(filename)
                                ? file.toBuilder().setOriginalFilename("x".repeat(1024 * 1024 + 1)).build() : file;
                        response.onNext(UploadFileResponse.newBuilder().setFile(reply).build());
                        response.onCompleted();
                        return;
                    }
                    response.onNext(UploadFileResponse.newBuilder().setFile(file).build());
                    response.onError(Status.INTERNAL.asRuntimeException());
                }
            };
        }

        private static String sha256(byte[] bytes) {
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        UUID fileOwnedBy(long coach) {
            UUID id = UUID.randomUUID();
            register(id, coach);
            return id;
        }

        UUID legacyFile(long coach, String content) {
            UUID id = fileOwnedBy(coach);
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            files.computeIfPresent(id.toString(), (ignored, file) ->
                    file.toBuilder().setChecksumSha256(sha256(bytes)).setSizeBytes(bytes.length).build());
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
        public void deleteFile(DeleteFileRequest request, StreamObserver<DeleteFileResponse> response) {
            var file = files.get(request.getFileId());
            if (file == null || file.getOwnerUserId() != request.getOwnerUserId()) {
                response.onError(Status.NOT_FOUND.asRuntimeException());
                return;
            }
            files.remove(request.getFileId());
            response.onNext(DeleteFileResponse.newBuilder().setFileId(request.getFileId())
                    .setStatus(FileStatus.FILE_STATUS_DELETED).build());
            response.onCompleted();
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
        public void getPublicUrl(GetPublicUrlRequest request, StreamObserver<PublicUrlResponse> response) {
            response.onNext(PublicUrlResponse.newBuilder().setUrl(publicImageUrl(request.getFileId())).build());
            response.onCompleted();
        }

        static String publicImageUrl(String fileId) {
            return "https://storage.example.test/public/" + fileId;
        }

        @Override
        public void createPrivateDownloadUrl(CreatePrivateDownloadUrlRequest request,
                                            StreamObserver<PrivateDownloadUrlResponse> response) {
            requests.put(request.getFileId(), request);
            String expiresAt = expirations.getOrDefault(request.getFileId(),
                    link -> Instant.now().plusSeconds(link.getTtlSeconds()).toString()).apply(request);
            response.onNext(PrivateDownloadUrlResponse.newBuilder().setFileId(request.getFileId()).setUrl(url(request.getFileId()))
                    .setExpiresAt(expiresAt).build());
            response.onCompleted();
        }

        static String url(String fileId) {
            return "https://storage.example.test/signed/" + fileId;
        }
    }
}
