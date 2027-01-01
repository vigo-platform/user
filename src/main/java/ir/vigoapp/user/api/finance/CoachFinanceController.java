package ir.vigoapp.user.api.finance;

import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.dto.finance.CoachFinance.*;
import ir.vigoapp.user.service.finance.CoachFinanceService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.DayOfWeek;

@RestController
@RequestMapping(CoachFinanceController.PATH)
@PreAuthorize("hasRole('COACH')")
@RequiredArgsConstructor
public class CoachFinanceController {
    public static final String PATH = "/api/v1/coaches/me/finance/payments";
    private final CoachFinanceService finance;

    @GetMapping
    public ResponseEntity<Envelope<Report>> report(Authentication actor,
            @RequestParam(defaultValue = "ALL") Source source,
            @RequestParam Instant from, @RequestParam Instant to,
            @RequestParam(required = false) @Positive Long coachAthleteId,
            @RequestParam(required = false) Method method, @RequestParam(required = false) Status status,
            @RequestParam(required = false) SettlementKind settlementKind,
            @RequestParam(required = false) ManualType manualType,
            @RequestParam(required = false) @Positive Long planId,
            @RequestParam(defaultValue = "DAY") Granularity granularity,
            @RequestParam(defaultValue = "Asia/Tehran") String timezone,
            @RequestParam(defaultValue = "SATURDAY") DayOfWeek weekStartsOn,
            @RequestParam(defaultValue = "true") boolean includeEmpty,
            @RequestParam(defaultValue = "NEWEST") PaymentSort paymentSort,
            @RequestParam(defaultValue = "RECEIVED_DESC") AthleteSort athleteSort,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @RequestParam(defaultValue = "0") @Min(0) int athletePage,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int athleteSize) {
        var filter = new Filter(source, from, to, coachAthleteId, method, status, settlementKind,
                granularity, page, size, athletePage, athleteSize, manualType, planId, timezone,
                weekStartsOn, includeEmpty, paymentSort, athleteSort);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Envelope.ok(finance.report(id(actor), filter)));
    }

    @GetMapping("/series")
    public ResponseEntity<Envelope<SeriesReport>> series(Authentication actor,
            @RequestParam(defaultValue = "ALL") Source source,
            @RequestParam Instant from, @RequestParam Instant to,
            @RequestParam(required = false) @Positive Long coachAthleteId,
            @RequestParam(required = false) Method method, @RequestParam(required = false) Status status,
            @RequestParam(required = false) SettlementKind settlementKind,
            @RequestParam(required = false) ManualType manualType,
            @RequestParam(required = false) @Positive Long planId,
            @RequestParam(defaultValue = "DAY") Granularity granularity,
            @RequestParam(defaultValue = "Asia/Tehran") String timezone,
            @RequestParam(defaultValue = "SATURDAY") DayOfWeek weekStartsOn,
            @RequestParam(defaultValue = "true") boolean includeEmpty) {
        var filter = new Filter(source, from, to, coachAthleteId, method, status, settlementKind,
                granularity, 0, 20, 0, 20, manualType, planId, timezone, weekStartsOn, includeEmpty,
                PaymentSort.NEWEST, AthleteSort.RECEIVED_DESC);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Envelope.ok(finance.chart(id(actor), filter)));
    }

    @PostMapping("/manual")
    public ResponseEntity<Envelope<ManualPayment>> create(Authentication actor, @Valid @RequestBody CreateManual request) {
        var result = finance.create(id(actor), request);
        return ResponseEntity.status(result.created() ? 201 : 200).cacheControl(CacheControl.noStore())
                .body(Envelope.ok(result.payment()));
    }

    @PostMapping("/manual/{receiptId}/reverse")
    public ResponseEntity<Envelope<ManualPayment>> reverse(Authentication actor,
            @PathVariable @Positive long receiptId, @Valid @RequestBody ReverseManual request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Envelope.ok(finance.reverse(id(actor), receiptId, request)));
    }

    private static long id(Authentication actor) { return Long.parseLong(actor.getName()); }
}
