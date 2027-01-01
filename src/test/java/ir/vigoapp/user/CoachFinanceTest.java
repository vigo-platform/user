package ir.vigoapp.user;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.dto.finance.CoachFinance.*;
import ir.vigoapp.user.grpc.GrpcServerLifecycle;
import ir.vigoapp.user.service.finance.CoachFinanceService;
import ir.vigoapp.user.service.storage.StorageClient;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.DayOfWeek;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.kafka.bootstrap-servers=localhost:9092", "app.outbox.enabled=false",
        "app.jwt.jwks-uri=https://auth.example.test/jwks", "app.jwt.issuer=https://auth.example.test", "app.jwt.audience=vigo-api"})
@AutoConfigureMockMvc
@DirtiesContext
class CoachFinanceTest {
    private static EmbeddedPostgres postgres;
    private static final String BASE = "/api/v1/coaches/me/finance/payments";
    private static final Instant FROM = Instant.parse("2025-01-03T20:30:00Z");
    private static final Instant TO = Instant.parse("2025-01-06T20:30:00Z");
    private static final Instant PAID = Instant.parse("2025-01-04T10:00:00Z");

    @MockitoBean GrpcServerLifecycle grpc;
    @MockitoBean JwtDecoder decoder;
    @MockitoBean StorageClient storage;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired CoachFinanceService finance;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        postgres = EmbeddedPostgres.builder().setPort(0).start();
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "");
    }

    @AfterAll
    static void stop() throws Exception {
        if (postgres != null) postgres.close();
    }

    @BeforeEach
    void fixture() {
        db.execute("""
                DELETE FROM coach_manual_receipts; DELETE FROM plan_purchases; DELETE FROM plan_subscriptions;
                DELETE FROM coach_athletes; DELETE FROM coach_plans; DELETE FROM coach_profiles; DELETE FROM users;
                INSERT INTO users (id,email,password_hash,display_name,role,status,credentials_changed_at,created_at,updated_at)
                VALUES (1,'coach@example.test','test','Coach','COACH','ACTIVE',now(),now(),now()),
                       (2,'athlete@example.test','test','Athlete','ATHLETE','ACTIVE',now(),now(),now()),
                       (3,'othercoach@example.test','test','Other Coach','COACH','ACTIVE',now(),now(),now()),
                       (4,'legacy@example.test','test','Legacy','ATHLETE','ACTIVE',now(),now(),now());
                INSERT INTO coach_profiles (user_id,display_name,bio,specialties,experience_years,certifications,
                                                result_image_urls,status,created_at,updated_at)
                VALUES (1,'Coach','Bio','[]',1,'[]','[]','APPROVED',now(),now()),
                       (3,'Other Coach','Bio','[]',1,'[]','[]','APPROVED',now(),now());
                INSERT INTO coach_athletes (id,coach_id,user_id,first_name,last_name,source,link_method,linked_at,created_at,updated_at)
                VALUES (81,1,2,null,null,'PURCHASE','PURCHASE',now(),now(),now()),
                       (82,1,null,'Manual','Athlete','COACH_ADDED',null,null,now(),now()),
                       (83,3,2,null,null,'PURCHASE','PURCHASE',now(),now(),now());
                INSERT INTO coach_plans(id,coach_user_id,title,price,duration_days,created_at,updated_at)
                VALUES (42,1,'Current title',9000,30,now(),now()), (43,3,'Foreign',123,30,now(),now());
                INSERT INTO plan_subscriptions(id,plan_id,coach_id,athlete_id,order_id,status,starts_at,ends_at,created_at,updated_at)
                VALUES (100,42,1,2,901,'CANCELLED','2025-01-04T10:00:00Z','2025-02-04T10:00:00Z',now(),now());
                UPDATE plan_subscriptions SET deleted_at=now() WHERE id=100;
                INSERT INTO plan_purchases(plan_id,coach_id,athlete_id,purchase_key,quote_title,quote_amount,
                    quote_currency,quote_duration_days,order_id,subscription_id,settled_at,settlement_kind)
                VALUES (42,1,2,gen_random_uuid(),'Original quote',5000000,'IRR',30,901,100,'2025-01-04T10:00:00Z','REAL'),
                       (42,1,2,gen_random_uuid(),'Test quote',1000000,'IRR',30,902,null,'2025-01-04T09:00:00Z','TEST'),
                       (42,1,4,gen_random_uuid(),'Legacy',800000,'IRR',30,903,null,'2025-01-05T10:00:00Z','UNKNOWN'),
                       (42,1,2,gen_random_uuid(),'Unpaid',900000,'IRR',30,904,null,null,null),
                       (43,3,2,gen_random_uuid(),'Foreign',99000000,'IRR',30,905,null,'2025-01-04T10:00:00Z','REAL'),
                       (42,1,2,gen_random_uuid(),'Outside',500,'IRR',30,906,null,'2025-01-06T20:30:00Z','REAL');
                """);
    }

    private static CreateManual create(long roster, long amount, UUID key) {
        return new CreateManual(roster, BigDecimal.valueOf(amount), "IRR", Method.CARD_TRANSFER, PAID, null, key);
    }

    private static Filter filter(Source source, Long roster, Method method, Status status, SettlementKind kind,
                                 Granularity granularity, int page, int size, int athletePage, int athleteSize) {
        return new Filter(source, FROM, TO, roster, method, status, kind, granularity, page, size, athletePage, athleteSize);
    }

    @Test
    void mergesExactAmountsAcrossPagesAndKeepsDeletedPaymentHistory() {
        // Exercise source-local ID collisions and equal paidAt ties.
        db.queryForObject("SELECT setval(pg_get_serial_sequence('coach_manual_receipts','id'),901,false)", Long.class);
        finance.create(1, create(81, 2500000, UUID.randomUUID()));
        var reversed = finance.create(1, create(81, 500000, UUID.randomUUID())).payment();
        finance.reverse(1, reversed.id(), new ReverseManual("Mistake", UUID.randomUUID()));
        finance.create(1, create(82, 1000, UUID.randomUUID()));
        finance.create(3, create(83, 8888, UUID.randomUUID()));
        var report = finance.report(1, filter(Source.ALL, null, null, null, null, Granularity.DAY, 50, 2, 50, 1));
        assertThat(report.summary()).isEqualTo(new Measures("7501000","3001000","500000","2501000",
                "5000000","1000000","800000",6,"0","2501000",0,3));
        assertThat(report.payments().page()).isEqualTo(2);
        assertThat(report.payments().totalElements()).isEqualTo(6);
        assertThat(report.byAthlete().totalElements()).isEqualTo(3);
        assertThat(report.byAthlete().page()).isEqualTo(2);
        assertThat(report.series().buckets()).hasSize(3);
        assertThat(report.series().buckets().getFirst().totalReceivedAmount()).isEqualTo("7501000");
        assertThat(report.series().buckets().get(1).vigoUnknownAmount()).isEqualTo("800000");
        assertThat(report.series().buckets().getLast().count()).isZero();
        var group = finance.report(1, filter(Source.ALL, 81L, null, null, null, Granularity.WEEK, 0, 20, 0, 20));
        assertThat(group.summary().totalReceivedAmount()).isEqualTo("7500000");
        assertThat(group.byAthlete().items()).hasSize(1);
        assertThat(group.payments().items().stream().map(p -> p instanceof ManualPayment m ? "MANUAL:" + m.id() : "VIGO:" + ((VigoPayment)p).id()).toList())
                .containsExactly("MANUAL:902", "MANUAL:901", "VIGO:901", "VIGO:902");
        assertThat(group.series().buckets()).hasSize(1);
        assertThat(group.series().buckets().getFirst().start()).isEqualTo(FROM);
        assertThat(group.series().buckets().getFirst().end()).isEqualTo(TO);
        assertThat(group.payments().items().stream().filter(p -> p instanceof VigoPayment)
                .map(p -> (VigoPayment) p).filter(p -> p.id() == 901).findFirst().orElseThrow())
                .satisfies(p -> {
                    assertThat(p.plan().title()).isEqualTo("Original quote");
                    assertThat(p.subscriptionActivationStatus()).isEqualTo("ACTIVATED");
                });
        assertThat(finance.report(1, filter(Source.VIGO, null, Method.CHECKOUT, Status.SETTLED, SettlementKind.TEST,
                Granularity.MONTH, 0, 20, 0, 20)).summary()).isEqualTo(new Measures("0","0","0","0","0","1000000","0",1,"0","0",0,0));
        assertThat(finance.report(1, filter(Source.MANUAL, null, Method.CHECKOUT, null, null,
                Granularity.DAY, 8, 20, 8, 20)).summary()).isEqualTo(Measures.ZERO);
        assertThat(finance.report(1, filter(Source.MANUAL, 81L, null, Status.REVERSED, null,
                Granularity.DAY, 0, 20, 0, 20)).summary()).isEqualTo(new Measures("0","500000","500000","0","0","0","0",1,"0","0",0,1));
    }

    @Test
    void assignmentIsAutomaticallyReportedWithoutCreatingOrInventingAReceipt() throws Exception {
        db.update("INSERT INTO coach_plan_includes(plan_id, include_id) SELECT 42, id FROM plan_include_catalog WHERE code='WORKOUT'");
        var coach = user("1").roles("COACH");
        String path = "/api/v1/coaches/me/athletes/82/subscriptions";
        String body = """
                {"planId":42,"assessmentRequired":false,"idempotencyKey":"%s","amount":400000,
                 "basicInfo":{"ageYears":28,"heightCm":178,"weightKg":75},"description":"Assigned plan"}
                """.formatted(UUID.randomUUID());
        Instant from = Instant.now().minusSeconds(60);
        var created = mvc.perform(post(path).with(coach).contentType("application/json").content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long id = com.jayway.jsonpath.JsonPath.<Number>read(created, "$.data.subscription_id").longValue();
        mvc.perform(post(path).with(coach).contentType("application/json").content(body))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.subscription_id").value(id));
        var filter = new Filter(Source.MANUAL, from, Instant.now().plusSeconds(60), 82L, null, null, null,
                Granularity.DAY, 0, 20, 0, 20, ManualType.PLAN_ASSIGNMENT, 42L, "UTC", DayOfWeek.MONDAY,
                false, PaymentSort.AMOUNT_DESC, AthleteSort.MANUAL_ACCOUNTING_DESC);
        var report = finance.report(1, filter);
        assertThat(report.summary()).isEqualTo(new Measures("0","0","0","0","0","0","0",1,"400000","400000",1,0));
        assertThat(report.payments().items()).singleElement().isInstanceOfSatisfying(AssignmentPayment.class, p -> {
            assertThat(p.id()).isEqualTo(id);
            assertThat(p.subscriptionId()).isEqualTo(id);
            assertThat(p.athleteId()).isNull();
            assertThat(p.plan().title()).isEqualTo("Current title");
            assertThat(p.paidAt()).isNull();
            assertThat(p.recordKey()).isEqualTo("PLAN_ASSIGNMENT:" + id);
        });
        assertThat(report.byAthlete().items().getFirst().planAssignmentAmount()).isEqualTo("400000");
        assertThat(finance.chart(1, filter).series()).isEqualTo(report.series());
        assertThat(db.queryForObject("SELECT count(*) FROM coach_manual_receipts", Long.class)).isZero();
        assertThatThrownBy(() -> finance.reverse(1, id, new ReverseManual("Not a receipt", UUID.randomUUID())))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status).isEqualTo(404));
        mvc.perform(patch("/api/v1/coaches/me/subscriptions/" + id).with(coach).contentType("application/json")
                .content("{\"amount\":450000}")).andExpect(status().isOk());
        mvc.perform(delete("/api/v1/coaches/me/subscriptions/" + id).with(coach)).andExpect(status().isNoContent());
        db.update("UPDATE coach_athletes SET user_id=4, linked_at=now(), link_method='EXISTING_ACCOUNT' WHERE id=82");
        var retained = finance.report(1, filter);
        assertThat(retained.summary().planAssignmentAmount()).isEqualTo("450000");
        assertThat(retained.payments().items()).singleElement().isInstanceOfSatisfying(AssignmentPayment.class,
                p -> assertThat(p.athleteId()).isEqualTo(4L));
        var other = new Filter(Source.MANUAL, from, Instant.now().plusSeconds(60), null, null, null, null,
                Granularity.DAY, 0, 20, 0, 20);
        assertThat(finance.report(3, other).summary()).isEqualTo(Measures.ZERO);
    }

    @Test
    void historicalAssignmentsAndManualReceiptWithSameIdRemainDistinct() {
        db.update("""
                INSERT INTO plan_subscriptions(id, plan_id, coach_id, roster_athlete_id, assignment_key,
                    assignment_fingerprint, status, starts_at, ends_at, created_at, updated_at, quote_title,
                    quote_amount, quote_currency, quote_duration_days)
                VALUES (901,42,1,82,gen_random_uuid(),'legacy','CANCELLED',now(),now(),?,?, 'Historical',0,'IRR',30)
                """, java.sql.Timestamp.from(PAID), java.sql.Timestamp.from(PAID));
        db.queryForObject("SELECT setval(pg_get_serial_sequence('coach_manual_receipts','id'),901,false)", Long.class);
        var receipt = finance.create(1, create(82, 2000, UUID.randomUUID())).payment();
        var report = finance.report(1, filter(Source.MANUAL, 82L, null, null, null, Granularity.DAY, 0, 20, 0, 20));
        assertThat(report.payments().items()).hasSize(2).anyMatch(p -> p instanceof AssignmentPayment a && a.id() == 901)
                .anyMatch(p -> p instanceof ManualPayment m && m.id() == 901);
        assertThat(report.summary().planAssignmentCount()).isEqualTo(1);
        assertThat(report.summary().manualEntryCount()).isEqualTo(1);
        assertThat(report.summary().totalReceivedAmount()).isEqualTo("2000");
        finance.reverse(1, receipt.id(), new ReverseManual("Mistake", UUID.randomUUID()));
        assertThat(finance.report(1, filter(Source.MANUAL, 82L, Method.ASSIGNMENT, Status.ASSIGNED, null,
                Granularity.DAY, 0, 20, 0, 20)).summary().planAssignmentCount()).isEqualTo(1);
    }

    @Test
    void concurrentWritesAreIdempotentAndReversalAuditsSurviveArchive() throws Exception {
        var key = UUID.randomUUID();
        var request = create(82, 2000, key);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var first = pool.submit(() -> { start.await(); return finance.create(1, request); });
            var second = pool.submit(() -> { start.await(); return finance.create(1, request); });
            start.countDown();
            var a = first.get(10, TimeUnit.SECONDS);
            var b = second.get(10, TimeUnit.SECONDS);
            assertThat(a.payment().id()).isEqualTo(b.payment().id());
            assertThat(a.created()).isNotEqualTo(b.created());
        }
        var original = finance.create(1, request).payment();
        assertThat(original.athleteId()).isNull();
        assertThatThrownBy(() -> finance.create(1, create(82, 2001, key)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("IDEMPOTENCY_CONFLICT"));
        db.update("""
                UPDATE coach_athletes SET user_id=4, linked_at=now(), link_method='EXISTING_ACCOUNT', archived_at=now()
                WHERE id=82
                """);
        assertThat(finance.create(1, request).payment().athleteId()).isEqualTo(4L);
        var linkedGroup = finance.report(1, filter(Source.ALL, 82L, null, null, null, Granularity.DAY, 0, 20, 0, 20));
        assertThat(linkedGroup.byAthlete().items()).hasSize(1);
        assertThat(linkedGroup.summary().count()).isEqualTo(2);
        assertThatThrownBy(() -> finance.create(1, create(82, 123, UUID.randomUUID())))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status).isEqualTo(404));
        var reversal = new ReverseManual("  Duplicate  ", UUID.randomUUID());
        var reversed = finance.reverse(1, original.id(), reversal);
        assertThat(reversed.status()).isEqualTo(Status.REVERSED);
        assertThat(reversed.reversalReason()).isEqualTo("Duplicate");
        assertThat(finance.reverse(1, original.id(), reversal)).isEqualTo(reversed);
        assertThatThrownBy(() -> finance.reverse(1, original.id(), new ReverseManual("Other", UUID.randomUUID())))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("PAYMENT_ALREADY_REVERSED"));
        assertThatThrownBy(() -> finance.reverse(3, original.id(), reversal))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status).isEqualTo(404));
        assertThat(db.queryForObject("SELECT reversed_by FROM coach_manual_receipts WHERE id=?", Long.class, original.id())).isEqualTo(1L);
    }

    @Test
    void httpContractAndSecurity() throws Exception {
        var coach = user("1").roles("COACH");
        var athlete = user("2").roles("ATHLETE");
        String url = BASE + "?from=" + FROM + "&to=" + TO;
        mvc.perform(get(url)).andExpect(status().isUnauthorized());
        mvc.perform(get(url).with(athlete)).andExpect(status().isForbidden());
        mvc.perform(post(BASE + "/manual").with(athlete)).andExpect(status().isForbidden());
        mvc.perform(post(BASE + "/manual/1/reverse").with(athlete)).andExpect(status().isForbidden());
        mvc.perform(get(url + "&coachAthleteId=83").with(coach)).andExpect(status().isNotFound());
        mvc.perform(get(url + "&size=101").with(coach)).andExpect(status().isBadRequest());
        mvc.perform(get(BASE).with(coach)).andExpect(status().isBadRequest());
        mvc.perform(get(BASE + "?from=2020-01-01T00:00:00Z&to=2025-01-01T00:00:00Z").with(coach))
                .andExpect(status().isBadRequest());
        String body = """
                {"coachAthleteId":81,"amount":2500000,"currency":"IRR","method":"CARD_TRANSFER",
                 "paidAt":"2025-01-04T10:00:00Z","idempotencyKey":"%s"}
                """.formatted(UUID.randomUUID());
        mvc.perform(post(BASE + "/manual").with(coach).contentType("application/json").content(body.replace("2500000","1.5")))
                .andExpect(status().isBadRequest());
        mvc.perform(post(BASE + "/manual").with(coach).contentType("application/json").content(body.replace("CARD_TRANSFER","CHECKOUT")))
                .andExpect(status().isBadRequest());
        mvc.perform(post(BASE + "/manual").with(coach).contentType("application/json").content(body.replace("81","83")))
                .andExpect(status().isNotFound());
        mvc.perform(post(BASE + "/manual").with(coach).contentType("application/json").content(body))
                .andExpect(status().isCreated()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.source").value("MANUAL")).andExpect(jsonPath("$.data.status").value("RECORDED"))
                .andExpect(jsonPath("$.data.amount").value("2500000")).andExpect(jsonPath("$.data.reversedAt").hasJsonPath());
        mvc.perform(post(BASE + "/manual").with(coach).contentType("application/json").content(body))
                .andExpect(status().isOk());
        mvc.perform(get(url).with(coach)).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.summary.totalReceivedAmount").value("7500000"))
                .andExpect(jsonPath("$.data.series.buckets.length()").value(3))
                .andExpect(jsonPath("$.data.payments.totalElements").value(4))
                .andExpect(jsonPath("$.data.byAthlete.totalElements").value(2));
        long id = db.queryForObject("SELECT id FROM coach_manual_receipts", Long.class);
        mvc.perform(post(BASE + "/manual/" + id + "/reverse").with(coach).contentType("application/json")
                        .content("{\"reason\":\"Wrong amount\",\"idempotencyKey\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("REVERSED"))
                .andExpect(jsonPath("$.data.reversalReason").value("Wrong amount"));
        mvc.perform(delete(BASE + "/manual/" + id).with(coach)).andExpect(status().isForbidden());
    }
}
