package ir.vigoapp.user.service.finance;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.dto.finance.CoachFinance.*;
import ir.vigoapp.user.repository.finance.CoachFinanceRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
@RequiredArgsConstructor
public class CoachFinanceService {
    private static final String DEFAULT_TIMEZONE = "Asia/Tehran";
    private final CoachFinanceRepository repository;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Report report(long coach, Filter filter) {
        ZoneId zone = validate(filter);
        try {
            authorize(coach, filter);
            var measures = repository.summary(coach, filter);
            var timeline = repository.timeline(coach, filter);
            return new Report("IRR", measures, series(filter, zone, timeline),
                    repository.payments(coach, filter, measures.count()), repository.athletes(coach, filter));
        } catch (DataAccessException failure) {
            throw new ApiException(503, "FINANCE_REPORT_UNAVAILABLE", "Finance report temporarily unavailable",
                    "گزارش مالی موقتاً در دسترس نیست");
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public SeriesReport chart(long coach, Filter filter) {
        ZoneId zone = validate(filter);
        try {
            authorize(coach, filter);
            return new SeriesReport("IRR", series(filter, zone, repository.timeline(coach, filter)));
        } catch (DataAccessException failure) {
            throw new ApiException(503, "FINANCE_REPORT_UNAVAILABLE", "Finance report temporarily unavailable",
                    "گزارش مالی موقتا در دسترس نیست");
        }
    }

    private void authorize(long coach, Filter filter) {
        repository.requireCoach(coach, false);
        if (filter.coachAthleteId() != null) repository.requireRoster(coach, filter.coachAthleteId(), false);
        if (!DEFAULT_TIMEZONE.equals(filter.timezone()) && !repository.supportsTimezone(filter.timezone())) throw invalid();
    }

    private static ZoneId validate(Filter f) {
        if (f.from() == null || f.to() == null || !f.from().isBefore(f.to())
                || f.source() == null || f.granularity() == null
                || f.weekStartsOn() == null || f.paymentSort() == null || f.athleteSort() == null
                || f.timezone() == null || !ZoneId.getAvailableZoneIds().contains(f.timezone())
                || f.page() < 0 || f.athletePage() < 0 || f.size() < 1 || f.size() > 100
                || f.athleteSize() < 1 || f.athleteSize() > 100
                || (f.planId() != null && f.planId() <= 0)
                || (f.coachAthleteId() != null && f.coachAthleteId() <= 0)) throw invalid();
        try {
            ZoneId zone = ZoneId.of(f.timezone());
            var start = f.from().atZone(zone);
            // Bound to PostgreSQL-supported, business-relevant years and a single reporting window.
            if (start.getYear() < 1 || f.to().atZone(zone).getYear() > 9999
                    || f.to().isAfter(start.plusDays(366).toInstant())) throw invalid();
            return zone;
        } catch (DateTimeException e) {
            throw invalid();
        }
    }

    private static Series series(Filter filter, ZoneId zone, Map<LocalDate, Measures> timeline) {
        var day = filter.from().atZone(zone).toLocalDate();
        LocalDate bucket = switch (filter.granularity()) {
            case DAY -> day;
            case WEEK -> day.minusDays(Math.floorMod(day.getDayOfWeek().getValue() - filter.weekStartsOn().getValue(), 7));
            case MONTH -> day.withDayOfMonth(1);
            case QUARTER -> day.withDayOfMonth(1).withMonth(((day.getMonthValue() - 1) / 3) * 3 + 1);
        };
        List<Bucket> buckets = new ArrayList<>();
        while (bucket.atStartOfDay(zone).toInstant().isBefore(filter.to())) {
            LocalDate next = switch (filter.granularity()) {
                case DAY -> bucket.plusDays(1);
                case WEEK -> bucket.plusWeeks(1);
                case MONTH -> bucket.plusMonths(1);
                case QUARTER -> bucket.plusMonths(3);
            };
            Instant start = bucket.atStartOfDay(zone).toInstant();
            Instant end = next.atStartOfDay(zone).toInstant();
            if (start.isBefore(end) && (filter.includeEmpty() || timeline.containsKey(bucket))) {
                buckets.add(new Bucket(start.isBefore(filter.from()) ? filter.from() : start,
                        end.isAfter(filter.to()) ? filter.to() : end, timeline.getOrDefault(bucket, Measures.ZERO)));
            }
            bucket = next;
        }
        return new Series(zone.getId(), filter.granularity(), filter.weekStartsOn(), filter.includeEmpty(), List.copyOf(buckets));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ManualResult create(long coach, CreateManual request) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        if (request.method() == Method.CHECKOUT || request.method() == Method.ASSIGNMENT || request.paidAt().isAfter(now)
                || request.paidAt().isBefore(Instant.parse("0001-01-01T00:00:00Z"))) throw invalid();
        Instant paid = request.paidAt().truncatedTo(ChronoUnit.MICROS);
        String note = request.note() == null || request.note().isBlank() ? null : request.note().strip();
        repository.requireCoach(coach, true);
        var existing = repository.byCreateKey(coach, request.idempotencyKey());
        if (existing.isPresent()) {
            var receipt = repository.manual(coach, existing.get().id());
            if (receipt.coachAthleteId() != request.coachAthleteId()
                    || !receipt.amount().equals(request.amount().toBigIntegerExact().toString())
                    || !receipt.currency().equals(request.currency()) || receipt.method() != request.method()
                    || !receipt.paidAt().equals(paid) || !Objects.equals(receipt.note(), note)) {
                throw ApiException.conflict("IDEMPOTENCY_CONFLICT");
            }
            return new ManualResult(receipt, false);
        }
        repository.requireRoster(coach, request.coachAthleteId(), true);
        long id = repository.insert(coach, request, paid, now, note);
        return new ManualResult(repository.manual(coach, id), true);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ManualPayment reverse(long coach, long id, ReverseManual request) {
        repository.requireCoach(coach, true);
        var receipt = repository.manual(coach, id);
        var reused = repository.byReverseKey(coach, request.idempotencyKey());
        String reason = request.reason().strip();
        if (reason.isEmpty()) throw invalid();
        if (reused.isPresent() && reused.get().id() != id) throw ApiException.conflict("IDEMPOTENCY_CONFLICT");
        if (receipt.status() == Status.REVERSED) {
            if (reused.isPresent() && reason.equals(receipt.reversalReason())) return receipt;
            throw ApiException.conflict("PAYMENT_ALREADY_REVERSED");
        }
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        repository.reverse(coach, id, now.isBefore(receipt.createdAt()) ? receipt.createdAt() : now,
                reason, request.idempotencyKey());
        return repository.manual(coach, id);
    }

    private static ApiException invalid() {
        return new ApiException(400, "INVALID_REQUEST", "Invalid finance request", "درخواست مالی نامعتبر است");
    }
}
