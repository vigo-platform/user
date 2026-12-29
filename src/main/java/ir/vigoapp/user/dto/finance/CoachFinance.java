package ir.vigoapp.user.dto.finance;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class CoachFinance {
    private CoachFinance() {}

    public enum Source { ALL, VIGO, MANUAL }
    public enum Method { CASH, CARD_TRANSFER, BANK_TRANSFER, OTHER, CHECKOUT }
    public enum Status { RECORDED, REVERSED, SETTLED }
    public enum SettlementKind { REAL, TEST, UNKNOWN }
    public enum Granularity { DAY, WEEK, MONTH }

    public record Filter(Source source, Instant from, Instant to, Long coachAthleteId, Method method,
                         Status status, SettlementKind settlementKind, Granularity granularity,
                         int page, int size, int athletePage, int athleteSize) {}

    public record CreateManual(@NotNull @Positive Long coachAthleteId,
                               @NotNull @DecimalMin("1") @DecimalMax("9007199254740991")
                               @Digits(integer = 16, fraction = 0) BigDecimal amount,
                               @NotNull @Pattern(regexp = "IRR") String currency,
                               @NotNull Method method, @NotNull Instant paidAt,
                               @Size(max = 500) String note, @NotNull UUID idempotencyKey) {}

    public record ReverseManual(@NotBlank @Size(max = 500) String reason, @NotNull UUID idempotencyKey) {}

    public sealed interface Payment permits ManualPayment, VigoPayment {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ManualPayment(long id, Source source, long coachAthleteId, Long athleteId, String athleteName,
                                String amount, String currency, Method method, Instant paidAt, Instant createdAt,
                                Status status, String note, Instant reversedAt, String reversalReason) implements Payment {}

    public record Plan(long planId, String title) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record VigoPayment(long id, Source source, Long coachAthleteId, long athleteId, String athleteName,
                              String amount, String currency, Method method, Instant paidAt, Status status,
                              SettlementKind settlementKind, Plan plan, String subscriptionActivationStatus) implements Payment {}

    public record ManualResult(ManualPayment payment, boolean created) {}

    public record Measures(String totalReceivedAmount, String manualGrossAmount, String manualReversedAmount,
                           String manualNetAmount, String vigoRealAmount, String vigoTestAmount,
                           String vigoUnknownAmount, long count) {
        public static final Measures ZERO = new Measures("0", "0", "0", "0", "0", "0", "0", 0);
    }

    public record Bucket(Instant start, Instant end, String totalReceivedAmount, String manualGrossAmount,
                         String manualReversedAmount, String manualNetAmount, String vigoRealAmount,
                         String vigoTestAmount, String vigoUnknownAmount, long count) {
        public Bucket(Instant start, Instant end, Measures m) {
            this(start, end, m.totalReceivedAmount(), m.manualGrossAmount(), m.manualReversedAmount(),
                    m.manualNetAmount(), m.vigoRealAmount(), m.vigoTestAmount(), m.vigoUnknownAmount(), m.count());
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AthleteGroup(Long coachAthleteId, Long athleteId, String athleteName, String totalReceivedAmount,
                               String manualGrossAmount, String manualReversedAmount, String manualNetAmount,
                               String vigoRealAmount, String vigoTestAmount, String vigoUnknownAmount, long count) {
        public AthleteGroup(Long roster, Long athlete, String name, Measures m) {
            this(roster, athlete, name, m.totalReceivedAmount(), m.manualGrossAmount(), m.manualReversedAmount(),
                    m.manualNetAmount(), m.vigoRealAmount(), m.vigoTestAmount(), m.vigoUnknownAmount(), m.count());
        }
    }

    public record Page<T>(List<T> items, int page, int size, long totalElements, long totalPages) {}
    public record Series(String timezone, Granularity granularity, List<Bucket> buckets) {}
    public record Report(String currency, Measures summary, Series series, Page<Payment> payments,
                         Page<AthleteGroup> byAthlete) {}
}
