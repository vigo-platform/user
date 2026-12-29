package ir.vigoapp.user.service.plan;

import com.google.protobuf.Empty;
import com.google.protobuf.Timestamp;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

import ir.vigoapp.contracts.user.v1.ActivatePlanSubscriptionRequest;
import ir.vigoapp.contracts.user.v1.UserServiceGrpc;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.notification.NotificationCommands;
import ir.vigoapp.user.outbox.OutboxRelay;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.core.KafkaTemplate;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.mockito.ArgumentCaptor;
import java.util.concurrent.CompletableFuture;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import static java.nio.charset.StandardCharsets.UTF_8;
import tools.jackson.databind.JsonNode;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import ir.vigoapp.user.dto.plan.PlanPurchases.Subscription;
import ir.vigoapp.user.entity.plan.subscription.PlanPurchase;
import ir.vigoapp.user.entity.plan.subscription.AthleteBasicInfo;
import java.math.BigDecimal;
import ir.vigoapp.user.entity.UserAccount;
import ir.vigoapp.user.grpc.UserGrpcEndpoint;
import ir.vigoapp.user.repository.CoachPlanRepository;
import ir.vigoapp.user.repository.PlanSubscriptionRepository;
import ir.vigoapp.user.repository.PlanPurchaseRepository;
import ir.vigoapp.user.repository.UserRepository;
import ir.vigoapp.user.repository.athlete.AthleteInvitationRepository;
import ir.vigoapp.user.repository.athlete.CoachAthleteRepository;
import ir.vigoapp.user.service.CredentialService;
import ir.vigoapp.user.service.athlete.InvitationAcceptanceService;
import ir.vigoapp.user.service.athlete.PurchaseRoster;
import ir.vigoapp.user.service.plan.assessment.AssessmentChecks;
import ir.vigoapp.user.service.plan.assessment.AssessmentV1.Problem;
import ir.vigoapp.user.service.plan.assessment.SubscriptionAssessmentService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PlanPurchaseFlowTest {
    private static EmbeddedPostgres postgres;
    private static LocalContainerEntityManagerFactoryBean entityManagerFactory;
    private static JdbcTemplate db;
    private static final AthleteBasicInfo BASIC_INFO = new AthleteBasicInfo(29, new BigDecimal("178.5"), new BigDecimal("75.2"));
    private static final long ATHLETE = 1;
    private static final long OTHER_ATHLETE = 2;
    private static final long PLAN = 10;
    private static final long SECOND_COACH = 4;
    private static final long SECOND_COACH_PLAN = 12;

    private static final String SIGNING_KEY = "01".repeat(32);
    private OrderClient orders;
    private PlanPurchaseStore store;
    private PlanPurchaseService purchases;
    private SubscriptionAssessmentService assessments;

    @BeforeAll
    static void start() throws Exception {
        postgres = EmbeddedPostgres.start();
        var dataSource = postgres.getPostgresDatabase();
        Flyway.configure().dataSource(dataSource).load().migrate();
        db = new JdbcTemplate(dataSource);
        entityManagerFactory = new LocalContainerEntityManagerFactoryBean();
        entityManagerFactory.setDataSource(dataSource);
        entityManagerFactory.setPackagesToScan(UserAccount.class.getPackageName());
        entityManagerFactory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        entityManagerFactory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "validate"));
        entityManagerFactory.afterPropertiesSet();
    }

    @AfterAll
    static void stop() throws Exception {
        if (entityManagerFactory != null) entityManagerFactory.destroy();
        if (postgres != null) postgres.close();
    }

    @BeforeEach
    void setUp() {
        db.update("delete from outbox; delete from athlete_invitations; delete from plan_purchases; delete from plan_subscriptions; delete from coach_athletes; delete from coach_plans; delete from coach_profiles; delete from users");
        db.update("""
                insert into users (id, email, password_hash, display_name, role, status, credentials_changed_at, created_at, updated_at)
                values (1, 'athlete@example.test', 'hash', 'Athlete', 'ATHLETE', 'ACTIVE', now(), now(), now()),
                       (2, 'other@example.test', 'hash', 'Other Athlete', 'ATHLETE', 'ACTIVE', now(), now(), now()),
                       (3, 'coach@example.test', 'hash', 'Coach', 'COACH', 'ACTIVE', now(), now(), now()),
                       (4, 'coach2@example.test', 'hash', 'Second Coach', 'COACH', 'ACTIVE', now(), now(), now())
                """);
        db.update("""
                insert into coach_profiles (user_id, display_name, bio, specialties, experience_years,
                    certifications, result_image_urls, status, created_at, updated_at)
                values (3, 'Coach', 'Coach biography', '[]', 3, '[]', '[]', 'APPROVED', now(), now()),
                       (4, 'Second Coach', 'Second coach biography', '[]', 5, '[]', '[]', 'APPROVED', now(), now())
                """);
        db.update("""
                insert into coach_plans (id, coach_user_id, title, price, duration_days, is_active, created_at, updated_at)
                values (10, 3, 'Original plan', 100000, 30, true, now(), now()),
                       (11, 3, 'Another plan', 10000, 10, true, now(), now()),
                       (12, 4, 'Second coach plan', 50000, 20, true, now(), now())
                """);

        var emf = entityManagerFactory.getObject();
        var repositories = new JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(emf));
        var subscriptions = repositories.getRepository(PlanSubscriptionRepository.class);
        var roster = new PurchaseRoster(repositories.getRepository(CoachAthleteRepository.class),
                repositories.getRepository(AthleteInvitationRepository.class));
        var notifications = new NotificationCommands(db, JsonMapper.builder().build(), true, SIGNING_KEY);
        store = new PlanPurchaseStore(repositories.getRepository(PlanPurchaseRepository.class), subscriptions,
                repositories.getRepository(CoachPlanRepository.class), repositories.getRepository(UserRepository.class),
                roster, notifications);
        store.setAssessmentEnabled("true");
        includeWorkout(PLAN);
        includeWorkout(11);
        includeWorkout(SECOND_COACH_PLAN);
        orders = mock(OrderClient.class);
        purchases = transactional(new PlanPurchaseService(transactional(store), orders, subscriptions));
        assessments = transactional(new SubscriptionAssessmentService(db, JsonMapper.builder().build(), notifications));
    }

    private List<JsonNode> notificationPayloads() {
        var json = JsonMapper.builder().build();
        return db.queryForList("select payload from outbox where topic='notification.commands.v2' order by id", String.class)
                .stream().map(json::readTree).toList();
    }

    private static String notificationTitle(JsonNode event) {
        return event.at("/data/template_parameters/title").asString();
    }

    private static String notificationRecipient(JsonNode event) {
        return event.at("/data/deliveries/0/recipient/user_id").asString();
    }

    @Test
    void basicInfoIsRequiredBeforeOrderAndCopiedAtSettlement() {
        var key = UUID.randomUUID();
        assertThatThrownBy(() -> purchases.purchase(ATHLETE, PLAN, key, null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("BASIC_INFO_REQUIRED"));
        verifyNoInteractions(orders);
        when(orders.create(any())).thenReturn(9906L);
        purchases.purchase(ATHLETE, PLAN, key, BASIC_INFO);
        var equivalent = new AthleteBasicInfo(29, new BigDecimal("178.50"), new BigDecimal("75.20"));
        assertThat(purchases.purchase(ATHLETE, PLAN, key, equivalent).orderId()).isEqualTo(9906L);
        assertThatThrownBy(() -> purchases.purchase(ATHLETE, PLAN, key,
                new AthleteBasicInfo(29, new BigDecimal("178.5"), new BigDecimal("76"))))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("PURCHASE_KEY_REUSED"));
        verify(orders, times(1)).create(any());
        purchases.activate(referenceOf(ATHLETE, PLAN), 9906L, Instant.now().minusSeconds(1));
        var row = purchases.list(ATHLETE, true, 0, 20).content().getFirst();
        assertThat(row.basicInfoStatus()).isEqualTo("COMPLETED");
        assertThat(row.basicInfoResponder()).isEqualTo("ATHLETE");
        assertThat(row.assessmentStatus()).isEqualTo("REQUIRED");
        assertThat(db.queryForObject("SELECT basic_weight_kg FROM plan_subscriptions WHERE id=?", BigDecimal.class,
                row.subscriptionId())).isEqualByComparingTo("75.2");
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void signedNotificationCommandsRetryWithTheSameKeyPayloadAndHeader() throws Exception {
        when(orders.create(any())).thenReturn(9903L);
        purchases.purchase(ATHLETE, PLAN, UUID.randomUUID(), BASIC_INFO);
        purchases.activate(referenceOf(ATHLETE, PLAN), 9903L, Instant.now().minusSeconds(1));
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        when(kafka.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker unavailable")))
                .thenReturn(CompletableFuture.completedFuture(null));
        var relay = new OutboxRelay(db, kafka, new JpaTransactionManager(entityManagerFactory.getObject()),
                new SimpleMeterRegistry());
        relay.poll();
        assertThat(db.queryForObject("select count(*) from outbox where published_at is null", Integer.class)).isOne();
        db.update("update outbox set available_at=now()");
        relay.poll();
        assertThat(db.queryForObject("select count(*) from outbox where published_at is null", Integer.class)).isZero();
        ArgumentCaptor<ProducerRecord<String, String>> records = ArgumentCaptor.forClass((Class) ProducerRecord.class);
        verify(kafka, times(4)).send(records.capture());
        var first = records.getAllValues().getFirst();
        var last = records.getAllValues().getLast();
        assertThat(last.key()).isEqualTo(first.key());
        assertThat(last.value()).isEqualTo(first.value());
        assertThat(last.headers().lastHeader("notification-signature").value())
                .isEqualTo(first.headers().lastHeader("notification-signature").value());
        var json = JsonMapper.builder().build();
        for (var record : records.getAllValues()) {
            var event = json.readTree(record.value());
            assertThat(record.topic()).isEqualTo("notification.commands.v2");
            assertThat(record.key()).isEqualTo("user-service:" + UUID.fromString(event.get("event_id").asString()));
            assertThat(event.get("event_type").asString()).isEqualTo("NotificationRequested");
            assertThat(event.get("event_version").asInt()).isEqualTo(2);
            assertThat(event.at("/data/template_id").asString()).isEqualTo("notification.in_app.custom.v1");
            assertThat(event.at("/data/deliveries/0/channel").asString()).isEqualTo("IN_APP");
            assertThat(event.at("/data/deliveries").size()).isOne();
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(HexFormat.of().parseHex(SIGNING_KEY), "HmacSHA256"));
            String signature = HexFormat.of().formatHex(mac.doFinal(("notification.commands.v2\n" + record.value()).getBytes(UTF_8)));
            assertThat(new String(record.headers().lastHeader("notification-signature").value(), UTF_8)).isEqualTo(signature);
        }
    }

    @Test
    void notificationOutboxFailurePreservesSettlementEvidenceAndRetryStagesOnce() {
        when(orders.create(any())).thenReturn(9904L);
        purchases.purchase(ATHLETE, PLAN, UUID.randomUUID(), BASIC_INFO);
        long reference = referenceOf(ATHLETE, PLAN);
        db.execute("alter table outbox add constraint reject_notification check (topic <> 'notification.commands.v2')");
        try {
            assertThatThrownBy(() -> purchases.activate(reference, 9904L, Instant.now().minusSeconds(1)))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(purchases.list(ATHLETE, true, 0, 20).content()).isEmpty();
            assertThat(notificationPayloads()).isEmpty();
            assertThat(db.queryForObject("SELECT settlement_kind FROM plan_purchases WHERE id=?", String.class, reference))
                    .isEqualTo("TEST");
            assertThat(db.queryForObject("SELECT activation_status FROM coach_finance_payments WHERE source='VIGO' AND id=9904", String.class))
                    .isEqualTo("PENDING");
        } finally {
            db.execute("alter table outbox drop constraint reject_notification");
        }
        purchases.activate(reference, 9904L, Instant.now().minusSeconds(1));
        purchases.activate(reference, 9904L, Instant.now().minusSeconds(1));
        assertThat(notificationPayloads()).hasSize(3);
    }

    @Test
    void retriesKeepTheQuoteAndOnlySettlementActivatesAccess() {
        var key = UUID.randomUUID();
        var reference = new AtomicReference<Long>();
        when(orders.create(any())).thenAnswer(call -> {
            PlanPurchase purchase = call.getArgument(0);
            assertThat(db.queryForObject("select quote_amount from plan_purchases where id = ?",
                    Long.class, purchase.getId())).isEqualTo(100000);
            if (reference.compareAndSet(null, purchase.getId())) throw OrderClient.unavailable();
            assertThat(purchase.getId()).isEqualTo(reference.get());
            assertThat(purchase.getQuoteDurationDays()).isEqualTo(30);
            return 9001L;
        });

        assertThatThrownBy(() -> purchases.purchase(ATHLETE, PLAN, key, BASIC_INFO))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code).isEqualTo("ORDER_UNAVAILABLE"));
        db.update("update coach_plans set title = 'Edited plan', price = 120000, is_archived = true where id = 10");
        var result = purchases.purchase(ATHLETE, PLAN, key, BASIC_INFO);
        assertThat(result.orderId()).isEqualTo(9001);
        assertThat(purchases.purchase(ATHLETE, PLAN, key, BASIC_INFO)).isEqualTo(result);
        verify(orders, times(2)).create(any());
        assertThat(db.queryForObject("select count(*) from plan_subscriptions", Long.class)).isZero();
        assertThat(db.queryForObject("select count(*) from plan_purchase_assessment_scopes", Long.class)).isEqualTo(1);

        var settledAt = Instant.now().minusSeconds(10).truncatedTo(ChronoUnit.SECONDS);
        assertThatThrownBy(() -> purchases.activate(reference.get(), 9002, settledAt))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code).isEqualTo("ORDER_ID_MISMATCH"));
        purchases.activate(reference.get(), 9001, settledAt);
        db.update("update coach_athletes set archived_at = now() where coach_id = 3 and user_id = 1");
        purchases.activate(reference.get(), 9001, settledAt.plusSeconds(5));
        assertThat(db.queryForObject("""
                select count(*) from coach_athletes where coach_id = 3 and user_id = 1
                and source = 'PURCHASE' and archived_at is not null
                """, Long.class)).isOne();

        assertThat(purchases.list(ATHLETE, true, 0, 20).content()).singleElement().satisfies(row -> {
            assertThat(row.planArchived()).isTrue();
            assertThat(row.planTitle()).isEqualTo("Original plan");
            assertThat(row.startsAt()).isEqualTo(settledAt);
            assertThat(row.endsAt()).isEqualTo(settledAt.plus(30, ChronoUnit.DAYS));
        });
        assertThat(purchases.list(ATHLETE, false, 0, 20).content()).isEmpty();
        assertThat(purchases.list(OTHER_ATHLETE, true, 0, 20).content()).isEmpty();
    }

    @Test
    void concurrentSubmissionsUseOnePurchaseReference() throws Exception {
        var key = UUID.randomUUID();
        var inOrder = new CountDownLatch(2);
        var reference = new AtomicReference<Long>();
        when(orders.create(any())).thenAnswer(call -> {
            PlanPurchase purchase = call.getArgument(0);
            reference.compareAndSet(null, purchase.getId());
            assertThat(purchase.getId()).isEqualTo(reference.get());
            inOrder.countDown();
            assertThat(inOrder.await(10, TimeUnit.SECONDS)).isTrue();
            return 9001L;
        });
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> purchases.purchase(ATHLETE, PLAN, key, BASIC_INFO));
            var second = pool.submit(() -> purchases.purchase(ATHLETE, PLAN, key, BASIC_INFO));
            assertThat(first.get(15, TimeUnit.SECONDS)).isEqualTo(second.get(15, TimeUnit.SECONDS));
        }
        assertThatThrownBy(() -> purchases.purchase(ATHLETE, 11, key, BASIC_INFO))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code).isEqualTo("PURCHASE_KEY_REUSED"));
        assertThat(db.queryForObject("select count(*) from plan_purchases", Long.class)).isEqualTo(1);
    }

    @Test
    void concurrentGrpcSettlementsCanArriveBeforeTheCreateOrderResponse() throws Exception {
        var name = InProcessServerBuilder.generateName();
        var server = InProcessServerBuilder.forName(name).directExecutor()
                .addService(new UserGrpcEndpoint(mock(CredentialService.class), purchases, mock(InvitationAcceptanceService.class))).build().start();
        var channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        var settledAt = Instant.now().minusSeconds(1).truncatedTo(ChronoUnit.SECONDS);
        try (var pool = Executors.newFixedThreadPool(2)) {
            when(orders.create(any())).thenAnswer(call -> {
                PlanPurchase purchase = call.getArgument(0);
                var request = ActivatePlanSubscriptionRequest.newBuilder().setPurchaseReference(purchase.getId())
                        .setOrderId(9001).setSettledAt(Timestamp.newBuilder().setSeconds(settledAt.getEpochSecond())).build();
                var client = UserServiceGrpc.newBlockingStub(channel);
                var first = pool.submit(() -> client.activatePlanSubscription(request));
                var second = pool.submit(() -> client.activatePlanSubscription(request));
                assertThat(first.get(15, TimeUnit.SECONDS)).isEqualTo(Empty.getDefaultInstance());
                assertThat(second.get(15, TimeUnit.SECONDS)).isEqualTo(Empty.getDefaultInstance());
                return 9001L;
            });
            assertThat(purchases.purchase(ATHLETE, PLAN, UUID.randomUUID(), BASIC_INFO).orderId()).isEqualTo(9001);
            assertThat(purchases.list(ATHLETE, true, 0, 20).content()).singleElement().satisfies(row -> {
                assertThat(row.startsAt()).isEqualTo(settledAt);
                assertThat(row.endsAt()).isEqualTo(settledAt.plus(30, ChronoUnit.DAYS));
            });
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void softDeletedPurchaseCanBeBoughtAgainAndSettlementReplayDoesNotRestoreAccess() {
        when(orders.create(any())).thenReturn(9801L, 9802L);
        var oldKey = UUID.randomUUID();
        purchases.purchase(ATHLETE, PLAN, oldKey, BASIC_INFO);
        long oldReference = referenceOf(ATHLETE, PLAN);
        Instant settled = Instant.now().minusSeconds(5);
        purchases.activate(oldReference, 9801L, settled);
        long oldTerm = purchases.list(ATHLETE, true, 0, 20).content().getFirst().subscriptionId();
        assertThatThrownBy(() -> purchases.purchase(ATHLETE, PLAN, UUID.randomUUID(), BASIC_INFO))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code).isEqualTo("PLAN_PURCHASE_ALREADY_OPEN"));
        db.update("update plan_subscriptions set status='CANCELLED', deleted_at=now(), updated_at=now() where id=?", oldTerm);
        assertThat(purchases.list(ATHLETE, true, 0, 20).content()).isEmpty();
        assertThat(purchases.list(ATHLETE, false, 0, 20).content()).isEmpty();
        assertThatThrownBy(() -> assessments.athlete(ATHLETE, oldTerm)).hasMessage("NOT_FOUND");
        assertThatThrownBy(() -> assessments.coach(3, oldTerm)).hasMessage("NOT_FOUND");
        assertThatThrownBy(() -> assessments.write(ATHLETE, oldTerm, Map.of())).hasMessage("NOT_FOUND");
        var notificationsBefore = notificationPayloads().size();
        purchases.activate(oldReference, 9801L, settled);
        assertThat(notificationPayloads()).hasSize(notificationsBefore);
        assertThat(purchases.purchase(ATHLETE, PLAN, oldKey, BASIC_INFO).orderId()).isEqualTo(9801);
        assertThat(purchases.purchase(ATHLETE, PLAN, UUID.randomUUID(), BASIC_INFO).orderId()).isEqualTo(9802);
        long nextReference = db.queryForObject("select id from plan_purchases where order_id=9802", Long.class);
        purchases.activate(nextReference, 9802L, Instant.now().minusSeconds(1));
        purchases.activate(oldReference, 9801L, settled);
        assertThat(purchases.list(ATHLETE, true, 0, 20).content()).singleElement().satisfies(term -> {
            assertThat(term.subscriptionId()).isNotEqualTo(oldTerm);
            assertThat(term.orderId()).isEqualTo(9802);
        });
        assertThat(db.queryForObject("select count(*) from plan_subscriptions where id=? and deleted_at is not null",Long.class,oldTerm)).isOne();
        assertThat(db.queryForObject("select count(*) from plan_purchases where id=? and subscription_id=?",Long.class,oldReference,oldTerm)).isOne();
    }

    @Test
    void earlyEndedPurchaseRemainsInHistoryAndCanBeBoughtAgainWithoutResurrection() {
        when(orders.create(any())).thenReturn(9801L, 9802L);
        var key = UUID.randomUUID();
        purchases.purchase(ATHLETE, PLAN, key, BASIC_INFO);
        long oldReference = referenceOf(ATHLETE, PLAN);
        Instant settled = Instant.now().minusSeconds(5);
        purchases.activate(oldReference, 9801L, settled);
        var old = purchases.list(ATHLETE, true, 0, 20).content().getFirst();
        assertThat(old.scheduledEndsAt()).isEqualTo(old.endsAt());
        assertThat(old.endReason()).isNull();
        assertThat(old.endedAt()).isNull();
        db.update("""
                update plan_subscriptions set scheduled_ends_at=ends_at, ends_at=now(),
                    status='EXPIRED', updated_at=now() where id=?
                """, old.subscriptionId());
        var history = purchases.list(ATHLETE, false, 0, 20).content().getFirst();
        assertThat(history.status()).isEqualTo(SubscriptionStatus.EXPIRED);
        assertThat(history.endReason()).isEqualTo(ir.vigoapp.user.domain.plan.subscription.SubscriptionLifecycle.EndReason.COACH_ENDED);
        assertThat(history.endedAt()).isEqualTo(history.endsAt()).isBefore(old.endsAt());
        assertThat(history.scheduledEndsAt()).isEqualTo(old.endsAt());
        assertThat(purchases.list(ATHLETE, true, 0, 20).content()).isEmpty();
        assertThatThrownBy(() -> assessments.athlete(ATHLETE, old.subscriptionId())).hasMessage("SUBSCRIPTION_NOT_ACTIVE");
        assertThatThrownBy(() -> assessments.write(ATHLETE, old.subscriptionId(), Map.of())).hasMessage("SUBSCRIPTION_NOT_ACTIVE");
        var notificationsBefore = notificationPayloads().size();
        purchases.activate(oldReference, 9801L, settled);
        assertThat(notificationPayloads()).hasSize(notificationsBefore);
        assertThat(purchases.purchase(ATHLETE, PLAN, key, BASIC_INFO).orderId()).isEqualTo(9801);
        assertThat(purchases.purchase(ATHLETE, PLAN, UUID.randomUUID(), BASIC_INFO).orderId()).isEqualTo(9802);
        long nextReference = db.queryForObject("select id from plan_purchases where order_id=9802", Long.class);
        purchases.activate(nextReference, 9802L, Instant.now().minusSeconds(1));
        purchases.activate(oldReference, 9801L, settled);
        assertThat(purchases.list(ATHLETE, true, 0, 20).content()).singleElement().satisfies(term -> {
            assertThat(term.subscriptionId()).isNotEqualTo(old.subscriptionId());
            assertThat(term.orderId()).isEqualTo(9802);
        });
        assertThat(purchases.list(ATHLETE, false, 0, 20).content()).containsExactly(history);
    }

    @Test
    void athleteWithAnActiveCoachCanBuyFromAnotherCoach() {
        activeSubscription(ATHLETE, 3);
        when(orders.create(any())).thenReturn(9102L);
        assertThat(purchases.purchase(ATHLETE, SECOND_COACH_PLAN, UUID.randomUUID(), BASIC_INFO).orderId()).isEqualTo(9102);
    }

    @Test
    void theSameCoachMayHoldMoreThanOnePlan() {
        activeSubscription(ATHLETE, 3);
        when(orders.create(any())).thenReturn(9002L);
        assertThat(purchases.purchase(ATHLETE, 11, UUID.randomUUID(), BASIC_INFO).orderId()).isEqualTo(9002L);
    }

    @Test
    void independentCoachesCanBothSettleAndReplay() {
        when(orders.create(any())).thenReturn(9101L, 9102L);
        var first = purchases.purchase(ATHLETE, PLAN, UUID.randomUUID(), BASIC_INFO);
        var second = purchases.purchase(ATHLETE, SECOND_COACH_PLAN, UUID.randomUUID(), BASIC_INFO);
        assertThat(first.orderId()).isEqualTo(9101L);
        assertThat(second.orderId()).isEqualTo(9102L);

        var settledAt = Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.SECONDS);
        purchases.activate(referenceOf(ATHLETE, PLAN), 9101L, settledAt);
        purchases.activate(referenceOf(ATHLETE, SECOND_COACH_PLAN), 9102L, settledAt);
        purchases.activate(referenceOf(ATHLETE, SECOND_COACH_PLAN), 9102L, settledAt);
        assertThat(purchases.list(ATHLETE, true, 0, 20).content())
                .extracting(row -> row.coachId()).containsExactlyInAnyOrder(3L, SECOND_COACH);
    }

    private void activeSubscription(long athleteId, long coachId) {
        db.update("""
                insert into plan_subscriptions (plan_id, coach_id, athlete_id, status, starts_at, ends_at, created_at, updated_at)
                values (?, ?, ?, 'ACTIVE', now() - interval '1 day', now() + interval '29 days', now(), now())
                """, coachId == 3 ? PLAN : SECOND_COACH_PLAN, coachId, athleteId);
    }

    @Test
    void assessmentUsesThePurchasedSelectionAndKeepsDraftsPrivate() {
        store.setAssessmentEnabled("true");
        includeWorkout(PLAN);
        db.update("insert into coach_plan_features(plan_id,feature_id) select 10,id from plan_feature_catalog where code='HOME_WORKOUT_ADAPTATION'");
        when(orders.create(any())).thenReturn(9901L);
        var key = UUID.randomUUID();
        purchases.purchase(ATHLETE, PLAN, key, BASIC_INFO);
        // A coach edit between checkout and settlement must not change the quoted questions.
        db.update("delete from coach_plan_includes where plan_id=10");
        db.update("delete from coach_plan_features where plan_id=10");
        purchases.purchase(ATHLETE, PLAN, key, BASIC_INFO);
        assertThat(db.queryForObject("select count(*) from plan_purchase_assessment_scopes", Long.class)).isEqualTo(1);
        assertThat(purchases.list(ATHLETE, true, 0, 20).content()).isEmpty();
        var settledAt = Instant.now().minusSeconds(5);
        assertThatThrownBy(() -> purchases.activate(referenceOf(ATHLETE, PLAN), 9999L, settledAt))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code).isEqualTo("ORDER_ID_MISMATCH"));
        assertThat(purchases.list(ATHLETE, true, 0, 20).content()).isEmpty();
        assertThat(notificationPayloads()).isEmpty();
        purchases.activate(referenceOf(ATHLETE, PLAN), 9901L, settledAt);
        purchases.activate(referenceOf(ATHLETE, PLAN), 9901L, settledAt);
        assertThat(notificationPayloads()).extracting(PlanPurchaseFlowTest::notificationTitle)
                .containsExactly("تأیید خرید", "خرید برنامه", "درخواست ارزیابی");
        assertThat(notificationPayloads()).extracting(PlanPurchaseFlowTest::notificationRecipient)
                .containsExactly("1", "3", "1");
        assertThat(notificationPayloads()).extracting(n -> n.get("correlation_id").asString())
                .containsOnly(notificationPayloads().getFirst().get("correlation_id").asString());
        long id = subscriptionId(ATHLETE, PLAN);
        var empty = assessments.athlete(ATHLETE, id);
        assertThat(empty.status()).isEqualTo("NOT_STARTED");
        assertThat(empty.questions()).extracting(q -> q.code()).contains("trainingDays", "homeEquipment");
        assertThat(db.queryForObject("select count(*) from subscription_assessments", Long.class)).isZero();
        assertThatThrownBy(() -> assessments.athlete(OTHER_ATHLETE, id)).hasMessage("NOT_FOUND");
        var save = AssessmentChecks.request(0, false, Map.of("trainingDays", 3));
        assertThatThrownBy(() -> assessments.write(OTHER_ATHLETE, id, save)).hasMessage("NOT_FOUND");
        assertThat(assessments.write(ATHLETE, id, save).revision()).isEqualTo(1);
        assertThat(notificationPayloads()).hasSize(3);
        assertThatThrownBy(() -> assessments.coach(3, id)).hasMessage("NOT_FOUND");

        var send = AssessmentChecks.request(1, true, Map.of("primaryGoal","STRENGTH",
                "experience","BEGINNER","limitations","SKIP","trainingDays",3,"homeEquipment","BASIC"));
        assertThat(assessments.write(ATHLETE, id, send).revision()).isEqualTo(2);
        assertThat(assessments.write(ATHLETE, id, send).revision()).isEqualTo(2);
        assertThat(assessments.coach(3, id).answers()).isEqualTo(send.get("answers"));
        assertThat(notificationPayloads()).hasSize(4);
        assertThat(notificationTitle(notificationPayloads().getLast())).isEqualTo("تکمیل فرم ارزیابی");
        assertThat(notificationRecipient(notificationPayloads().getLast())).isEqualTo("3");
        assertThat(notificationPayloads().getLast().toString()).doesNotContain("primaryGoal", "limitations");
        assertThatThrownBy(() -> assessments.coach(SECOND_COACH, id)).hasMessage("NOT_FOUND");
        db.update("update coach_profiles set status='PENDING' where user_id=3");
        assertThatThrownBy(() -> assessments.coach(3, id)).hasMessage("NOT_FOUND");
        db.update("update coach_profiles set status='APPROVED' where user_id=3");

        includeWorkout(11);
        when(orders.create(any())).thenReturn(9902L);
        purchases.purchase(ATHLETE, 11, UUID.randomUUID(), BASIC_INFO);
        purchases.activate(referenceOf(ATHLETE, 11), 9902L, settledAt);
        long secondPlan = subscriptionId(ATHLETE, 11);
        assertThat(assessments.athlete(ATHLETE, secondPlan).status()).isEqualTo("NOT_STARTED");
        assertThatThrownBy(() -> assessments.coach(3, secondPlan)).hasMessage("NOT_FOUND");
        assertThatThrownBy(() -> assessments.write(ATHLETE, id, AssessmentChecks.with(send,
                "answers", Map.of("primaryGoal","OTHER","experience","BEGINNER","limitations","NO",
                        "trainingDays",2,"homeEquipment","NONE")))).hasMessage("ASSESSMENT_REVISION_CONFLICT");
        db.update("update plan_subscriptions set starts_at=now()+interval '1 minute' where id=?", id);
        assertThatThrownBy(() -> assessments.athlete(ATHLETE, id)).hasMessage("SUBSCRIPTION_NOT_ACTIVE");
        assertThatThrownBy(() -> assessments.coach(3, id)).hasMessage("NOT_FOUND");
        db.update("update plan_subscriptions set starts_at=now()-interval '1 minute', ends_at=now() where id=?", id);
        assertThatThrownBy(() -> assessments.athlete(ATHLETE, id)).hasMessage("SUBSCRIPTION_NOT_ACTIVE");
        assertThatThrownBy(() -> assessments.coach(3, id)).hasMessage("NOT_FOUND");
        db.update("update plan_subscriptions set ends_at=now()+interval '1 day' where id=?", id);
        db.update("update plan_subscriptions set status='CANCELLED' where id=?", id);
        assertThatThrownBy(() -> assessments.coach(3, id)).hasMessage("NOT_FOUND");
        assertThatThrownBy(() -> assessments.write(ATHLETE, id, send)).hasMessage("SUBSCRIPTION_NOT_ACTIVE");
    }

    @Test
    void newCheckoutNeverCreatesAnOrderWithoutAssessment() {
        var key = UUID.randomUUID();
        store.setAssessmentEnabled("false");
        assertThatThrownBy(() -> purchases.purchase(ATHLETE, PLAN, key, BASIC_INFO))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code).isEqualTo("ASSESSMENT_DISABLED"));
        store.setAssessmentEnabled("true");
        db.update("delete from coach_plan_includes where plan_id = ?", PLAN);
        assertThatThrownBy(() -> purchases.purchase(ATHLETE, PLAN, key, BASIC_INFO))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code).isEqualTo("ASSESSMENT_SCOPE_UNAVAILABLE"));
        assertThat(db.queryForObject("select count(*) from plan_purchases", Long.class)).isZero();
        verifyNoInteractions(orders);
    }

    @Test
    void assessmentNeverCreatesASnapshotForAPreviousPurchase() {
        when(orders.create(any())).thenReturn(9910L);
        var key = UUID.randomUUID();
        purchases.purchase(ATHLETE, PLAN, key, BASIC_INFO);
        // Simulate a checkout from the old version that did not capture a scope.
        db.update("delete from plan_purchase_assessment_scopes");
        purchases.purchase(ATHLETE, PLAN, key, BASIC_INFO);
        purchases.activate(referenceOf(ATHLETE, PLAN), 9910L, Instant.now().minusSeconds(5));
        long id = subscriptionId(ATHLETE, PLAN);
        assertThatThrownBy(() -> assessments.athlete(ATHLETE, id)).hasMessage("ASSESSMENT_SCOPE_UNAVAILABLE");
        assertThatThrownBy(() -> assessments.write(ATHLETE, id, AssessmentChecks.request(0, false, Map.of())))
                .hasMessage("ASSESSMENT_SCOPE_UNAVAILABLE");
        assertThatThrownBy(() -> assessments.coach(3, id)).hasMessage("NOT_FOUND");
        assertThat(db.queryForObject("select count(*) from plan_purchase_assessment_scopes", Long.class)).isZero();
    }

    @Test
    void concurrentAssessmentWritesAllowOnlyOneChangePerRevision() throws Exception {
        store.setAssessmentEnabled("true");
        includeWorkout(PLAN);
        when(orders.create(any())).thenReturn(9920L);
        purchases.purchase(ATHLETE, PLAN, UUID.randomUUID(), BASIC_INFO);
        purchases.activate(referenceOf(ATHLETE, PLAN), 9920L, Instant.now().minusSeconds(5));
        long id = subscriptionId(ATHLETE, PLAN);

        Map<String, Object> initial = AssessmentChecks.request(0, false, Map.of("trainingDays", 3));
        try (var pool = Executors.newFixedThreadPool(2)) {
            var readyForFirstSave = new CountDownLatch(2);
            var first = pool.submit(() -> writeAssessmentTogether(readyForFirstSave, id, initial));
            var retry = pool.submit(() -> writeAssessmentTogether(readyForFirstSave, id, initial));
            assertThat(List.of(first.get(15, TimeUnit.SECONDS), retry.get(15, TimeUnit.SECONDS)))
                    .containsExactly("revision 1", "revision 1");
            var readyForEdits = new CountDownLatch(2);
            var edit = pool.submit(() -> writeAssessmentTogether(readyForEdits, id,
                    AssessmentChecks.request(1, false, Map.of("trainingDays", 4))));
            var competing = pool.submit(() -> writeAssessmentTogether(readyForEdits, id,
                    AssessmentChecks.request(1, false, Map.of("trainingDays", 5))));
            assertThat(List.of(edit.get(15, TimeUnit.SECONDS), competing.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("revision 2", "ASSESSMENT_REVISION_CONFLICT");
        }
        assertThat(assessments.athlete(ATHLETE, id).revision()).isEqualTo(2);
        assertThat(db.queryForObject("select count(*) from subscription_assessments", Long.class)).isEqualTo(1);
    }

    private String writeAssessmentTogether(CountDownLatch ready, long id, Map<String, Object> body)
            throws InterruptedException {
        ready.countDown();
        assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
        try {
            return "revision " + assessments.write(ATHLETE, id, body).revision();
        } catch (Problem error) {
            return error.getMessage();
        }
    }

    @Test
    void verifiedSignupAttachesTheOriginalTermAndItsAssessmentWithoutAnOrder() {
        includeWorkout(PLAN);
        String email = "athlete@example.test";
        db.update("""
                insert into coach_athletes (coach_id, first_name, last_name, email, source, created_at, updated_at)
                values (3,'Test','Athlete',?,'COACH_ADDED',now(),now()), (4,'Another','Entry',?,'COACH_ADDED',now(),now())
                """, email, email);
        long term = db.queryForObject("""
                insert into plan_subscriptions (coach_id, plan_id, roster_athlete_id, assignment_key, assignment_fingerprint,
                     assessment_required, status, starts_at, ends_at, created_at, updated_at)
                select 3, 10, id, ?, 'sample', true, 'ACTIVE', now(), now()+interval '30 days', now(), now()
                from coach_athletes where coach_id=3 returning id
                """, Long.class, UUID.randomUUID());
        var emf = entityManagerFactory.getObject();
        var factory = new JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(emf));
        var users = factory.getRepository(UserRepository.class);
        new TransactionTemplate(new JpaTransactionManager(emf)).executeWithoutResult(tx -> {
            assertThat(factory.getRepository(PlanPurchaseRepository.class).saveManualAssessmentScope(term)).isOne();
            assertThat(users.linkAssignedAthlete(email, ATHLETE)).isZero();
            db.update("update coach_athletes set archived_at=now() where coach_id=4");
            assertThat(users.linkAssignedAthlete(email, ATHLETE)).isOne();
            assertThat(users.linkAssignedAthlete(email, ATHLETE)).isZero();
        });
        assertThat(assessments.athlete(ATHLETE, term).status()).isEqualTo("NOT_STARTED");
        assertThat(purchases.list(ATHLETE, true, 0, 20).content()).singleElement().satisfies(row -> {
            assertThat(row.subscriptionId()).isEqualTo(term);
            assertThat(row.orderId()).isNull();
            assertThat(row.source()).isEqualTo("COACH_ASSIGNED");
            assertThat(row.workflowStatus()).isEqualTo("WAITING_FOR_ASSESSMENT");
            assertThat(row.requiredServices()).containsExactly("WORKOUT");
        });
        verifyNoInteractions(orders);
    }

    private void includeWorkout(long plan) {
        db.update("insert into coach_plan_includes(plan_id,include_id) select ?,id from plan_include_catalog where code='WORKOUT' on conflict do nothing", plan);
    }

    private long subscriptionId(long athlete, long plan) {
        return db.queryForObject("select subscription_id from plan_purchases where athlete_id=? and plan_id=?",
                Long.class, athlete, plan);
    }

    private long referenceOf(long athleteId, long planId) {
        return db.queryForObject("select id from plan_purchases where athlete_id = ? and plan_id = ?",
                Long.class, athleteId, planId);
    }

    @Test
    void historyCombinesExpiredAndCancelledRegardlessOfPlanArchiveStatus() {
        db.update("update coach_plans set is_archived = true where id = 11");
        db.update("""
                insert into plan_subscriptions (plan_id, coach_id, athlete_id, status, starts_at, ends_at, created_at, updated_at)
                values (11, 3, 1, 'ACTIVE', now() - interval '20 days', now() - interval '10 days', now(), now()),
                       (10, 3, 1, 'CANCELLED', null, null, now(), now()),
                       (11, 3, 1, 'PENDING_PAYMENT', null, null, now(), now()),
                       (11, 3, 1, 'ACTIVE', now() + interval '10 days', now() + interval '20 days', now(), now())
                """);
        assertThat(purchases.list(ATHLETE, true, 0, 20).content()).isEmpty();
        assertThat(purchases.list(ATHLETE, false, 0, 1).totalElements()).isEqualTo(2);
        assertThat(purchases.list(ATHLETE, false, 0, 20).content()).extracting(Subscription::status)
                .containsExactlyInAnyOrder(SubscriptionStatus.CANCELLED, SubscriptionStatus.EXPIRED);
    }

    @SuppressWarnings("unchecked")
    private static <T> T transactional(T service) {
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(new JpaTransactionManager(entityManagerFactory.getObject()));
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(service);
        proxy.addAdvice(interceptor);
        return (T) proxy.getProxy();
    }
}
