package ir.vigoapp.user.service.plan;

import com.google.protobuf.Empty;
import com.google.protobuf.Timestamp;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

import ir.vigoapp.contracts.user.v1.ActivatePlanSubscriptionRequest;
import ir.vigoapp.contracts.user.v1.UserServiceGrpc;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import ir.vigoapp.user.dto.plan.PlanPurchases.Subscription;
import ir.vigoapp.user.entity.plan.subscription.PlanPurchase;
import ir.vigoapp.user.entity.UserAccount;
import ir.vigoapp.user.grpc.UserGrpcEndpoint;
import ir.vigoapp.user.repository.CoachPlanRepository;
import ir.vigoapp.user.repository.PlanSubscriptionRepository;
import ir.vigoapp.user.repository.PlanPurchaseRepository;
import ir.vigoapp.user.repository.UserRepository;
import ir.vigoapp.user.service.CredentialService;
import ir.vigoapp.user.repository.athlete.CoachAthleteRepository;
import ir.vigoapp.user.repository.athlete.AthleteInvitationRepository;
import ir.vigoapp.user.service.athlete.PurchaseRoster;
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

import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
    private static final long ATHLETE = 1;
    private static final long OTHER_ATHLETE = 2;
    private static final long PLAN = 10;
    private static final long SECOND_COACH = 4;
    private static final long SECOND_COACH_PLAN = 12;

    private OrderClient orders;
    private PlanPurchaseService purchases;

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
        db.update("delete from athlete_invitations; delete from coach_athletes; delete from plan_purchases; delete from plan_subscriptions; delete from coach_plans; delete from coach_profiles; delete from users");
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
        var store = transactional(new PlanPurchaseStore(repositories.getRepository(PlanPurchaseRepository.class), subscriptions, repositories.getRepository(CoachPlanRepository.class),
                repositories.getRepository(UserRepository.class), new PurchaseRoster(
                        repositories.getRepository(CoachAthleteRepository.class),
                        repositories.getRepository(AthleteInvitationRepository.class))));
        orders = mock(OrderClient.class);
        purchases = transactional(new PlanPurchaseService(store, orders, subscriptions));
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

        assertThatThrownBy(() -> purchases.purchase(ATHLETE, PLAN, key))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code).isEqualTo("ORDER_UNAVAILABLE"));
        db.update("update coach_plans set title = 'Edited plan', price = 120000, is_archived = true where id = 10");
        var result = purchases.purchase(ATHLETE, PLAN, key);
        assertThat(result.orderId()).isEqualTo(9001);
        assertThat(purchases.purchase(ATHLETE, PLAN, key)).isEqualTo(result);
        verify(orders, times(2)).create(any());
        assertThat(db.queryForObject("select count(*) from plan_subscriptions", Long.class)).isZero();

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
            var first = pool.submit(() -> purchases.purchase(ATHLETE, PLAN, key));
            var second = pool.submit(() -> purchases.purchase(ATHLETE, PLAN, key));
            assertThat(first.get(15, TimeUnit.SECONDS)).isEqualTo(second.get(15, TimeUnit.SECONDS));
        }
        assertThatThrownBy(() -> purchases.purchase(ATHLETE, 11, key))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code).isEqualTo("PURCHASE_KEY_REUSED"));
        assertThat(db.queryForObject("select count(*) from plan_purchases", Long.class)).isEqualTo(1);
    }

    @Test
    void concurrentGrpcSettlementsCanArriveBeforeTheCreateOrderResponse() throws Exception {
        var name = InProcessServerBuilder.generateName();
        var server = InProcessServerBuilder.forName(name).directExecutor()
                .addService(new UserGrpcEndpoint(mock(CredentialService.class), purchases)).build().start();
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
            assertThat(purchases.purchase(ATHLETE, PLAN, UUID.randomUUID()).orderId()).isEqualTo(9001);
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
    void athleteWithAnActiveCoachCannotBuyFromAnotherCoach() {
        activeSubscription(ATHLETE, 3);
        assertThatThrownBy(() -> purchases.purchase(ATHLETE, SECOND_COACH_PLAN, UUID.randomUUID()))
                .isInstanceOfSatisfying(ApiException.class,
                        error -> assertThat(error.code).isEqualTo("ATHLETE_HAS_ACTIVE_COACH"));
        verify(orders, never()).create(any());
        assertThat(db.queryForObject("select count(*) from plan_purchases", Long.class)).isZero();
    }

    @Test
    void theSameCoachMayHoldMoreThanOnePlan() {
        activeSubscription(ATHLETE, 3);
        when(orders.create(any())).thenReturn(9002L);
        assertThat(purchases.purchase(ATHLETE, 11, UUID.randomUUID()).orderId()).isEqualTo(9002L);
    }

    @Test
    void settlementCannotActivateASecondCoachEvenWhenBothPurchasesWereCreatedEarlier() {
        // Both purchases pass the purchase-time guard because neither is active yet;
        // only the settlement path can still enforce the rule.
        when(orders.create(any())).thenReturn(9101L, 9102L);
        var first = purchases.purchase(ATHLETE, PLAN, UUID.randomUUID());
        var second = purchases.purchase(ATHLETE, SECOND_COACH_PLAN, UUID.randomUUID());
        assertThat(first.orderId()).isEqualTo(9101L);
        assertThat(second.orderId()).isEqualTo(9102L);

        var settledAt = Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.SECONDS);
        purchases.activate(referenceOf(ATHLETE, PLAN), 9101L, settledAt);
        assertThatThrownBy(() -> purchases.activate(referenceOf(ATHLETE, SECOND_COACH_PLAN), 9102L, settledAt))
                .isInstanceOfSatisfying(ApiException.class,
                        error -> assertThat(error.code).isEqualTo("ATHLETE_HAS_ACTIVE_COACH"));

        assertThat(db.queryForObject(
                "select count(*) from plan_subscriptions where athlete_id = ? and status = 'ACTIVE'",
                Long.class, ATHLETE)).isEqualTo(1);
        assertThat(db.queryForObject(
                "select count(*) from plan_subscriptions where athlete_id = ? and coach_id = ? and status = 'PENDING_PAYMENT'",
                Long.class, ATHLETE, SECOND_COACH)).isZero();
    }

    private void activeSubscription(long athleteId, long coachId) {
        db.update("""
                insert into plan_subscriptions (plan_id, coach_id, athlete_id, status, starts_at, ends_at, created_at, updated_at)
                values (?, ?, ?, 'ACTIVE', now() - interval '1 day', now() + interval '29 days', now(), now())
                """, coachId == 3 ? PLAN : SECOND_COACH_PLAN, coachId, athleteId);
    }

    private long referenceOf(long athleteId, long planId) {
        return db.queryForObject("select id from plan_purchases where athlete_id = ? and plan_id = ?",
                Long.class, athleteId, planId);
    }

    @Test
    void historyCombinesExpiredAndCancelledRegardlessOfPlanArchiveStatus() {        db.update("update coach_plans set is_archived = true where id = 11");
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
