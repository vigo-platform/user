package ir.vigoapp.user;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.dto.finance.CoachFinance.*;
import ir.vigoapp.user.repository.finance.CoachFinanceRepository;
import ir.vigoapp.user.service.finance.CoachFinanceService;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.DayOfWeek;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CoachFinanceServiceTest {
    private final CoachFinanceRepository repository = mock(CoachFinanceRepository.class);
    private final CoachFinanceService finance = new CoachFinanceService(repository);

    @Test
    void clipsSaturdayWeeksAndFillsEmptyBuckets() {
        var from = Instant.parse("2025-01-03T10:00:00Z");
        var to = Instant.parse("2025-01-15T10:00:00Z");
        var filter = new Filter(Source.ALL, from, to, null, null, null, null, Granularity.WEEK, 0, 20, 0, 20);
        var measures = new Measures("10","10","0","10","0","0","0",1,"0","10",0,1);
        when(repository.summary(1, filter)).thenReturn(measures);
        when(repository.timeline(1, filter)).thenReturn(Map.of(LocalDate.parse("2025-01-04"), measures));
        when(repository.payments(1, filter, 1)).thenReturn(new Page<>(List.of(), 0, 20, 1, 1));
        when(repository.athletes(1, filter)).thenReturn(new Page<>(List.of(), 0, 20, 1, 1));
        var report = finance.report(1, filter);
        assertThat(report.series().timezone()).isEqualTo("Asia/Tehran");
        assertThat(report.series().buckets()).containsExactly(
                new Bucket(from, Instant.parse("2025-01-03T20:30:00Z"), Measures.ZERO),
                new Bucket(Instant.parse("2025-01-03T20:30:00Z"), Instant.parse("2025-01-10T20:30:00Z"), measures),
                new Bucket(Instant.parse("2025-01-10T20:30:00Z"), to, Measures.ZERO));
        verify(repository).payments(1, filter, 1);
    }

    @Test
    void chartHonorsTimezoneWeekStartAndSparseBuckets() {
        var from = Instant.parse("2025-01-03T10:00:00Z");
        var to = Instant.parse("2025-01-16T10:00:00Z");
        var filter = new Filter(Source.MANUAL, from, to, null, null, null, null, Granularity.WEEK, 0, 20, 0, 20,
                ManualType.PLAN_ASSIGNMENT, null, "UTC", DayOfWeek.MONDAY, false, PaymentSort.NEWEST, AthleteSort.RECEIVED_DESC);
        var assignment = new Measures("0","0","0","0","0","0","0",1,"50","50",1,0);
        when(repository.supportsTimezone("UTC")).thenReturn(true);
        when(repository.timeline(1, filter)).thenReturn(Map.of(LocalDate.parse("2025-01-06"), assignment));
        var chart = finance.chart(1, filter);
        assertThat(chart.series().buckets()).containsExactly(new Bucket(
                Instant.parse("2025-01-06T00:00:00Z"), Instant.parse("2025-01-13T00:00:00Z"), assignment));
        verify(repository, never()).summary(anyLong(), any());
        verify(repository, never()).payments(anyLong(), any(), anyLong());
        verify(repository, never()).athletes(anyLong(), any());
    }

    @Test
    void clipsMonthsAndRejectsOversizeOrEmptyRanges() {
        var from = Instant.parse("2025-01-30T00:00:00Z");
        var to = Instant.parse("2025-02-02T00:00:00Z");
        var filter = new Filter(Source.MANUAL, from, to, null, null, null, null, Granularity.MONTH, 0, 20, 0, 20);
        when(repository.summary(1, filter)).thenReturn(Measures.ZERO);
        when(repository.timeline(1, filter)).thenReturn(Map.of());
        when(repository.payments(1, filter, 0)).thenReturn(new Page<>(List.of(), 0, 20, 0, 0));
        when(repository.athletes(1, filter)).thenReturn(new Page<>(List.of(), 0, 20, 0, 0));
        assertThat(finance.report(1, filter).series().buckets()).containsExactly(
                new Bucket(from, Instant.parse("2025-01-31T20:30:00Z"), Measures.ZERO),
                new Bucket(Instant.parse("2025-01-31T20:30:00Z"), to, Measures.ZERO));
        for (var invalidTo : List.of(from, from.minusSeconds(1), from.plusSeconds(367L * 86400))) {
            var invalid = new Filter(Source.ALL, from, invalidTo, null, null, null, null, Granularity.DAY, 0, 20, 0, 20);
            assertThatThrownBy(() -> finance.report(1, invalid)).isInstanceOfSatisfying(ApiException.class,
                    e -> assertThat(e.status).isEqualTo(400));
        }
    }

    @Test
    void failsReportRatherThanReturningPartialZeros() {
        var from = Instant.parse("2025-01-01T00:00:00Z");
        var filter = new Filter(Source.ALL, from, from.plusSeconds(86400), null, null, null, null, Granularity.DAY, 0, 20, 0, 20);
        when(repository.summary(1, filter)).thenThrow(new DataAccessResourceFailureException("test"));
        assertThatThrownBy(() -> finance.report(1, filter)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.status).isEqualTo(503);
            assertThat(e.code).isEqualTo("FINANCE_REPORT_UNAVAILABLE");
        });
        verify(repository, never()).timeline(anyLong(), any());
    }

    @Test
    void identicalCreateReplayDoesNotRequireActiveRosterOrInsert() {
        var paid = Instant.parse("2025-01-01T00:00:00Z");
        var request = new CreateManual(81L, BigDecimal.TEN, "IRR", Method.CASH, paid, " note ", UUID.randomUUID());
        var receipt = new ManualPayment(901, Source.MANUAL, 81, null, "Athlete", "10", "IRR", Method.CASH,
                paid, paid, Status.REVERSED, "note", paid, "Duplicate");
        when(repository.byCreateKey(1, request.idempotencyKey())).thenReturn(Optional.of(new CoachFinanceRepository.ReceiptKeys(901, UUID.randomUUID())));
        when(repository.manual(1, 901)).thenReturn(receipt);
        assertThat(finance.create(1, request)).isEqualTo(new ManualResult(receipt, false));
        verify(repository, never()).requireRoster(anyLong(), anyLong(), anyBoolean());
        verify(repository, never()).insert(anyLong(), any(), any(), any(), any());
        var different = new CreateManual(81L, BigDecimal.ONE, "IRR", Method.CASH, paid, " note ", request.idempotencyKey());
        assertThatThrownBy(() -> finance.create(1, different)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code).isEqualTo("IDEMPOTENCY_CONFLICT"));
    }

    @Test
    void cannotCreateAssignmentOrCheckoutThroughManualReceiptEndpoint() {
        for (Method method : List.of(Method.ASSIGNMENT, Method.CHECKOUT)) {
            var request = new CreateManual(81L, BigDecimal.TEN, "IRR", method,
                    Instant.parse("2025-01-01T00:00:00Z"), null, UUID.randomUUID());
            assertThatThrownBy(() -> finance.create(1, request)).isInstanceOfSatisfying(ApiException.class,
                    e -> assertThat(e.status).isEqualTo(400));
        }
        verifyNoInteractions(repository);
    }

    @Test
    void reversalReplayDoesNotAlterAudit() {
        var paid = Instant.parse("2025-01-01T00:00:00Z");
        var request = new ReverseManual("  Duplicate ", UUID.randomUUID());
        var receipt = new ManualPayment(901, Source.MANUAL, 81, null, "Athlete", "10", "IRR", Method.CASH,
                paid, paid, Status.REVERSED, null, paid, "Duplicate");
        when(repository.manual(1, 901)).thenReturn(receipt);
        when(repository.byReverseKey(1, request.idempotencyKey())).thenReturn(Optional.of(new CoachFinanceRepository.ReceiptKeys(901, request.idempotencyKey())));
        assertThat(finance.reverse(1, 901, request)).isEqualTo(receipt);
        assertThatThrownBy(() -> finance.reverse(1, 901, new ReverseManual("Other", request.idempotencyKey())))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("PAYMENT_ALREADY_REVERSED"));
        verify(repository, never()).reverse(anyLong(), anyLong(), any(), anyString(), any());
    }
}
