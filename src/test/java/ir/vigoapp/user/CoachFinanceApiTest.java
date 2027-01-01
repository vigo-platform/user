package ir.vigoapp.user;

import ir.vigoapp.user.api.finance.CoachFinanceController;
import ir.vigoapp.user.dto.finance.CoachFinance.*;
import ir.vigoapp.user.repository.UserRepository;
import ir.vigoapp.user.security.SecurityConfig;
import ir.vigoapp.user.service.finance.CoachFinanceService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.DayOfWeek;
import java.util.List;

import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = CoachFinanceController.class, properties = {
        "app.jwt.jwks-uri=https://auth.example.test/jwks", "app.jwt.issuer=https://auth.example.test", "app.jwt.audience=vigo-api"})
@Import(SecurityConfig.class)
class CoachFinanceApiTest {
    private static final String BASE = CoachFinanceController.PATH;
    private static final String FROM = "2025-01-03T20:30:00Z", TO = "2025-01-04T20:30:00Z";
    private static final String BODY = """
            {"coachAthleteId":81,"amount":2500000,"currency":"IRR","method":"CARD_TRANSFER",
             "paidAt":"2025-01-04T10:00:00Z","idempotencyKey":"07c4cf5d-49ff-45d2-8e02-bb4d04e3df9e"}
            """;
    @Autowired MockMvc mvc;
    @MockitoBean UserRepository users;
    @MockitoBean JwtDecoder decoder;
    @MockitoBean CoachFinanceService finance;

    @Test
    void authAndValidation() throws Exception {
        var coach = user("1").roles("COACH");
        var athlete = user("2").roles("ATHLETE");
        String url = BASE + "?from=" + FROM + "&to=" + TO;
        mvc.perform(get(url)).andExpect(status().isUnauthorized());
        mvc.perform(post(BASE + "/manual")).andExpect(status().isUnauthorized());
        mvc.perform(post(BASE + "/manual/1/reverse")).andExpect(status().isUnauthorized());
        mvc.perform(get(url).with(athlete)).andExpect(status().isForbidden());
        mvc.perform(get(BASE + "/series?from=" + FROM + "&to=" + TO).with(athlete)).andExpect(status().isForbidden());
        mvc.perform(post(BASE + "/manual").with(athlete)).andExpect(status().isForbidden());
        mvc.perform(post(BASE + "/manual/1/reverse").with(athlete)).andExpect(status().isForbidden());
        mvc.perform(get(url).with(user("3").roles("ADMIN"))).andExpect(status().isForbidden());
        mvc.perform(get(BASE).with(coach)).andExpect(status().isBadRequest());
        for (String invalid : List.of("&size=101", "&page=-1", "&source=OTHER", "&coachAthleteId=0", "&athleteSize=0",
                "&manualType=OTHER", "&planId=0", "&weekStartsOn=NOPE", "&paymentSort=BAD", "&athleteSort=BAD")) {
            mvc.perform(get(url + invalid).with(coach)).andExpect(status().isBadRequest());
        }
        for (String invalid : List.of(BODY.replace("2500000", "1.2"), BODY.replace("2500000", "0"),
                BODY.replace("2500000", "9007199254740992"), BODY.replace("IRR", "USD"),
                BODY.replace("07c4cf5d-49ff-45d2-8e02-bb4d04e3df9e", "bad-key"))) {
            mvc.perform(post(BASE + "/manual").with(coach).contentType("application/json").content(invalid))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post(BASE + "/manual/1/reverse").with(coach).contentType("application/json")
                .content("{\"reason\":\" \",\"idempotencyKey\":\"07c4cf5d-49ff-45d2-8e02-bb4d04e3df9e\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(delete(BASE + "/manual/1").with(coach)).andExpect(status().isForbidden());
        verifyNoInteractions(finance);
    }

    @Test
    void bindsFilterAndSerializesReceiptWithExplicitNulls() throws Exception {
        Instant from = Instant.parse(FROM), to = Instant.parse(TO);
        var filter = new Filter(Source.ALL, from, to, null, null, null, null, Granularity.DAY, 0, 20, 0, 20);
        var row = new ManualPayment(901, Source.MANUAL, 81, null, "Manual Athlete", "2500000", "IRR",
                Method.CARD_TRANSFER, Instant.parse("2025-01-04T10:00:00Z"), to, Status.RECORDED, null, null, null);
        var measures = new Measures("2500000", "2500000", "0", "2500000", "0", "0", "0", 1, "0", "2500000", 0, 1);
        when(finance.report(1, filter)).thenReturn(new Report("IRR", measures,
                new Series("Asia/Tehran", Granularity.DAY, DayOfWeek.SATURDAY, true, List.of(new Bucket(from, to, measures))),
                new Page<>(List.of(row), 0, 20, 1, 1),
                new Page<>(List.of(new AthleteGroup(81L, null, "Manual Athlete", measures)), 0, 20, 1, 1)));
        when(finance.create(eq(1L), any())).thenReturn(new ManualResult(row, true), new ManualResult(row, false));
        var coach = user("1").roles("COACH");
        mvc.perform(get(BASE + "?from=" + FROM + "&to=" + TO).with(coach).header("X-User-Id", "3"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.summary.totalReceivedAmount").value("2500000"))
                .andExpect(jsonPath("$.data.payments.items[0].athleteId").hasJsonPath())
                .andExpect(jsonPath("$.data.payments.items[0].reversedAt").hasJsonPath())
                .andExpect(jsonPath("$.data.payments.items[0].manualType").value("MANUAL_ENTRY"))
                .andExpect(jsonPath("$.data.payments.items[0].recordKey").value("MANUAL_ENTRY:901"))
                .andExpect(jsonPath("$.data.payments.items[0].occurredAt").value("2025-01-04T10:00:00Z"))
                .andExpect(jsonPath("$.data.series.buckets[0].start").value(FROM))
                .andExpect(jsonPath("$.data.byAthlete.items[0].count").value(1));
        mvc.perform(post(BASE + "/manual").with(coach).contentType("application/json").content(BODY))
                .andExpect(status().isCreated()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.amount").value("2500000"));
        mvc.perform(post(BASE + "/manual").with(coach).contentType("application/json").content(BODY))
                .andExpect(status().isOk());
        verify(finance).report(1, filter);
        verify(finance, times(2)).create(eq(1L), any());
    }

    @Test
    void bindsChartOptionsWithoutFetchingReport() throws Exception {
        Instant from = Instant.parse(FROM), to = Instant.parse(TO);
        var filter = new Filter(Source.MANUAL, from, to, 81L, Method.ASSIGNMENT, Status.ASSIGNED, null,
                Granularity.QUARTER, 0, 20, 0, 20, ManualType.PLAN_ASSIGNMENT, 42L, "UTC", DayOfWeek.MONDAY,
                false, PaymentSort.NEWEST, AthleteSort.RECEIVED_DESC);
        when(finance.chart(1, filter)).thenReturn(new SeriesReport("IRR",
                new Series("UTC", Granularity.QUARTER, DayOfWeek.MONDAY, false, List.of())));
        mvc.perform(get(BASE + "/series?from=" + FROM + "&to=" + TO + "&source=MANUAL&coachAthleteId=81"
                        + "&manualType=PLAN_ASSIGNMENT&planId=42&method=ASSIGNMENT&status=ASSIGNED"
                        + "&granularity=QUARTER&timezone=UTC&weekStartsOn=MONDAY&includeEmpty=false")
                        .with(user("1").roles("COACH")))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.series.timezone").value("UTC"))
                .andExpect(jsonPath("$.data.series.includeEmpty").value(false))
                .andExpect(jsonPath("$.data.payments").doesNotExist());
        verify(finance).chart(1, filter);
        verifyNoMoreInteractions(finance);
    }

    @Test
    void assignmentAndCheckoutHaveDistinctKeysAndAccountingDates() throws Exception {
        Instant from = Instant.parse(FROM), to = Instant.parse(TO);
        var filter = new Filter(Source.ALL, from, to, null, null, null, null, Granularity.DAY, 0, 20, 0, 20);
        var plan = new Plan(42, "Plan");
        var assigned = new AssignmentPayment(901, Source.MANUAL, 81, null, "Athlete", "300", "IRR",
                Method.ASSIGNMENT, Status.ASSIGNED, from, 901, plan, null);
        var checkout = new VigoPayment(901, Source.VIGO, 81L, 2, "Athlete", "500", "IRR", Method.CHECKOUT, from,
                Status.SETTLED, SettlementKind.REAL, plan, "ACTIVATED");
        var measures = new Measures("500", "0", "0", "0", "500", "0", "0", 2, "300", "300", 1, 0);
        when(finance.report(1, filter)).thenReturn(new Report("IRR", measures,
                new Series("Asia/Tehran", Granularity.DAY, DayOfWeek.SATURDAY, true, List.of(new Bucket(from, to, measures))),
                new Page<>(List.of(assigned, checkout), 0, 20, 2, 1), new Page<>(List.of(), 0, 20, 0, 0)));
        mvc.perform(get(BASE + "?from=" + FROM + "&to=" + TO).with(user("1").roles("COACH")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.summary.planAssignmentAmount").value("300"))
                .andExpect(jsonPath("$.data.payments.items[0].manualType").value("PLAN_ASSIGNMENT"))
                .andExpect(jsonPath("$.data.payments.items[0].recordKey").value("PLAN_ASSIGNMENT:901"))
                .andExpect(jsonPath("$.data.payments.items[0].paidAt").hasJsonPath())
                .andExpect(jsonPath("$.data.payments.items[0].paidAt").isEmpty())
                .andExpect(jsonPath("$.data.payments.items[0].occurredAt").value(FROM))
                .andExpect(jsonPath("$.data.payments.items[0].subscriptionId").value(901))
                .andExpect(jsonPath("$.data.payments.items[1].recordKey").value("VIGO:901"))
                .andExpect(jsonPath("$.data.payments.items[1].manualType").hasJsonPath());
    }
}
