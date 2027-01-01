package ir.vigoapp.user.dto.finance;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.DayOfWeek;
import java.util.List;
import java.util.UUID;

public final class CoachFinance {
    private CoachFinance() {}

    public enum Source { ALL, VIGO, MANUAL }
    public enum ManualType { PLAN_ASSIGNMENT, MANUAL_ENTRY }
    public enum Method { CASH, CARD_TRANSFER, BANK_TRANSFER, OTHER, CHECKOUT, ASSIGNMENT }
    public enum Status { RECORDED, REVERSED, SETTLED, ASSIGNED }
    public enum SettlementKind { REAL, TEST, UNKNOWN }
    public enum Granularity { DAY, WEEK, MONTH, QUARTER }
    public enum PaymentSort { NEWEST, OLDEST, AMOUNT_DESC, AMOUNT_ASC }
    public enum AthleteSort { RECEIVED_DESC, RECEIVED_ASC, MANUAL_ACCOUNTING_DESC, COUNT_DESC }

    public record Filter(Source source, Instant from, Instant to, Long coachAthleteId, Method method,
                         Status status, SettlementKind settlementKind, Granularity granularity,
                         int page, int size, int athletePage, int athleteSize,
                         ManualType manualType, Long planId, String timezone, DayOfWeek weekStartsOn,
                         boolean includeEmpty, PaymentSort paymentSort, AthleteSort athleteSort) {
        public Filter(Source source, Instant from, Instant to, Long coachAthleteId, Method method,
                      Status status, SettlementKind settlementKind, Granularity granularity,
                      int page, int size, int athletePage, int athleteSize) {
            this(source, from, to, coachAthleteId, method, status, settlementKind, granularity,
                    page, size, athletePage, athleteSize, null, null, "Asia/Tehran", DayOfWeek.SATURDAY,
                    true, PaymentSort.NEWEST, AthleteSort.RECEIVED_DESC);
        }
    }

    public record CreateManual(@NotNull @Positive Long coachAthleteId,
                               @NotNull @DecimalMin("1") @DecimalMax("9007199254740991")
                               @Digits(integer = 16, fraction = 0) BigDecimal amount,
                               @NotNull @Pattern(regexp = "IRR") String currency,
                               @NotNull Method method, @NotNull Instant paidAt,
                               @Size(max = 500) String note, @NotNull UUID idempotencyKey) {}

    public record ReverseManual(@NotBlank @Size(max = 500) String reason, @NotNull UUID idempotencyKey) {}

    public sealed interface Payment permits ManualPayment, VigoPayment, AssignmentPayment {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ManualPayment(long id, Source source, long coachAthleteId, Long athleteId, String athleteName,
                                String amount, String currency, Method method, Instant paidAt, Instant createdAt,
                                Status status, String note, Instant reversedAt, String reversalReason) implements Payment {
        @JsonProperty("manualType") public ManualType manualType() { return ManualType.MANUAL_ENTRY; }
        @JsonProperty("recordKey") public String recordKey() { return "MANUAL_ENTRY:" + id; }
        @JsonProperty("occurredAt") public Instant occurredAt() { return paidAt; }
    }

    public record Plan(long planId, String title) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record VigoPayment(long id, Source source, Long coachAthleteId, long athleteId, String athleteName,
                              String amount, String currency, Method method, Instant paidAt, Status status,
                              SettlementKind settlementKind, Plan plan, String subscriptionActivationStatus) implements Payment {
        @JsonProperty("manualType") public ManualType manualType() { return null; }
        @JsonProperty("recordKey") public String recordKey() { return "VIGO:" + id; }
        @JsonProperty("occurredAt") public Instant occurredAt() { return paidAt; }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AssignmentPayment(long id, Source source, long coachAthleteId, Long athleteId, String athleteName,
                                    String amount, String currency, Method method, Status status, Instant assignedAt,
                                    long subscriptionId, Plan plan, String note) implements Payment {
        @JsonProperty("manualType") public ManualType manualType() { return ManualType.PLAN_ASSIGNMENT; }
        @JsonProperty("recordKey") public String recordKey() { return "PLAN_ASSIGNMENT:" + id; }
        @JsonProperty("occurredAt") public Instant occurredAt() { return assignedAt; }
        @JsonProperty("paidAt") public Instant paidAt() { return null; }
    }

    public record ManualResult(ManualPayment payment, boolean created) {}

    public record Measures(String totalReceivedAmount, String manualGrossAmount, String manualReversedAmount,
                           String manualNetAmount, String vigoRealAmount, String vigoTestAmount,
                           String vigoUnknownAmount, long count, String planAssignmentAmount,
                           String manualAccountingAmount, long planAssignmentCount, long manualEntryCount) {
        public static final Measures ZERO = new Measures("0", "0", "0", "0", "0", "0", "0", 0, "0", "0", 0, 0);
    }

    public record Bucket(Instant start, Instant end, String totalReceivedAmount, String manualGrossAmount,
                         String manualReversedAmount, String manualNetAmount, String vigoRealAmount,
                         String vigoTestAmount, String vigoUnknownAmount, long count, String planAssignmentAmount,
                         String manualAccountingAmount, long planAssignmentCount, long manualEntryCount) {
        public Bucket(Instant start, Instant end, Measures m) {
            this(start, end, m.totalReceivedAmount(), m.manualGrossAmount(), m.manualReversedAmount(),
                    m.manualNetAmount(), m.vigoRealAmount(), m.vigoTestAmount(), m.vigoUnknownAmount(), m.count(),
                    m.planAssignmentAmount(), m.manualAccountingAmount(), m.planAssignmentCount(), m.manualEntryCount());
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AthleteGroup(Long coachAthleteId, Long athleteId, String athleteName, String totalReceivedAmount,
                               String manualGrossAmount, String manualReversedAmount, String manualNetAmount,
                               String vigoRealAmount, String vigoTestAmount, String vigoUnknownAmount, long count,
                               String planAssignmentAmount, String manualAccountingAmount, long planAssignmentCount,
                               long manualEntryCount) {
        public AthleteGroup(Long roster, Long athlete, String name, Measures m) {
            this(roster, athlete, name, m.totalReceivedAmount(), m.manualGrossAmount(), m.manualReversedAmount(),
                    m.manualNetAmount(), m.vigoRealAmount(), m.vigoTestAmount(), m.vigoUnknownAmount(), m.count(),
                    m.planAssignmentAmount(), m.manualAccountingAmount(), m.planAssignmentCount(), m.manualEntryCount());
        }
    }

    public record Page<T>(List<T> items, int page, int size, long totalElements, long totalPages) {}
    public record Series(String timezone, Granularity granularity, DayOfWeek weekStartsOn, boolean includeEmpty,
                         List<Bucket> buckets) {}
    public record SeriesReport(String currency, Series series) {}
    public record Report(String currency, Measures summary, Series series, Page<Payment> payments,
                         Page<AthleteGroup> byAthlete) {}
}
