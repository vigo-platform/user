package ir.vigoapp.user.service.athlete;

import ir.vigoapp.user.notification.NotificationCommands;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionLifecycle;
import ir.vigoapp.user.dto.plan.CoachAssignment.Create;
import ir.vigoapp.user.dto.plan.CoachAssignment.Edit;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Summary;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.LatestProgram;
import ir.vigoapp.user.entity.plan.subscription.PlanSubscription;
import ir.vigoapp.user.repository.CoachPlanIncludeRepository;
import ir.vigoapp.user.repository.CoachPlanRepository;
import ir.vigoapp.user.repository.PlanPurchaseRepository;
import ir.vigoapp.user.repository.PlanSubscriptionRepository;
import ir.vigoapp.user.service.plan.SubscriptionProgramService;
import ir.vigoapp.user.service.plan.SubscriptionBasicInfoService;
import lombok.RequiredArgsConstructor;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.charset.StandardCharsets;

import static ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus.ACTIVE;
import static ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus.CANCELLED;
import static ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus.EXPIRED;
import static ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus.PENDING_PAYMENT;

@Service
@RequiredArgsConstructor
@Transactional(isolation = Isolation.READ_COMMITTED)
public class CoachAssignmentService {
    private final AthleteAccess access;
    private final CoachPlanRepository plans;
    private final CoachPlanIncludeRepository includes;
    private final PlanSubscriptionRepository subscriptions;
    private final PlanPurchaseRepository scopes;
    private final SubscriptionProgramService programs;
    private final NotificationCommands notifications;

    @Value("${app.assessment.enabled:false}")
    private boolean assessmentEnabled;

    public Summary create(long coach, long athlete, Create body) {
        access.requireCoach(coach);
        // Same lock as account linking, editing and archiving this particular roster entry.
        var row = access.lock(coach, athlete);
        String fingerprint = fingerprint(athlete, body);
        var existing = subscriptions.findByCoachIdAndAssignmentKey(coach, body.idempotencyKey());
        if (existing.isPresent()) {
            var term = existing.get();
            if (!fingerprint.equals(term.getAssignmentFingerprint())) {
                throw new ApiException(409, "ASSIGNMENT_KEY_REUSED", "Assignment key already used",
                        "این کلید قبلاً برای اختصاص دیگری استفاده شده است");
            }
            if (term.getDeletedAt() != null) throw ApiException.conflict("SUBSCRIPTION_DELETED");
            return programs.detail(coach, term.getId());
        }
        AthleteAccess.requireActive(row);
        var plan = plans.lockForPurchase(body.planId()).filter(x -> x.getCoachId() == coach)
                .orElseThrow(ApiException::notFound);
        if (plan.isArchived()) throw ApiException.conflict("PLAN_ARCHIVED");
        if (!plan.isActive()) throw ApiException.conflict("PLAN_INACTIVE");
        if (body.assessmentRequired() && !assessmentEnabled) {
            throw new ApiException(409, "ASSESSMENT_DISABLED", "Assessment is disabled",
                    "امکان ثبت فرم ارزیابی در این محیط فعال نیست");
        }
        if (body.assessmentRequired() && body.basicInfo() != null) {
            throw new ApiException(400, "BASIC_INFO_ATHLETE_ONLY", "The athlete must provide the basic information",
                    "اطلاعات پایه را باید ورزشکار وارد کند");
        }
        if (!body.assessmentRequired()) SubscriptionBasicInfoService.requireProvided(body.basicInfo());
        if (includes.findCodesForPlan(plan.getId()).isEmpty()) {
            throw new ApiException(409, "PLAN_SERVICES_MISSING", "Select the plan services first",
                    "ابتدا خدمات پلن را تعیین کنید");
        }
        Instant now = Instant.now();
        Instant start = (body.startsAt() == null ? now : body.startsAt()).truncatedTo(ChronoUnit.MICROS);
        int days = body.durationDays() == null ? plan.getDurationDays() : body.durationDays();
        if (start.isAfter(Instant.parse("9999-01-01T00:00:00Z")) || !start.plus(days, ChronoUnit.DAYS).isAfter(now)) {
            throw new ApiException(400, "INVALID_SUBSCRIPTION_PERIOD", "Invalid subscription period",
                    "بازهٔ اشتراک معتبر نیست یا پیش از امروز پایان یافته است");
        }
        Instant end = start.plus(days, ChronoUnit.DAYS);
        if (subscriptions.overlaps(plan.getId(), athlete, row.getUserId(), now, start, end)) {
            throw new ApiException(409, "SUBSCRIPTION_OVERLAP", "This athlete already has an active or overlapping subscription to this plan",
                    "این شاگرد اشتراک فعال یا هم‌پوشان همین پلن را دارد");
        }
        var term = new PlanSubscription();
        term.setRosterAthleteId(row.getId());
        term.setAthleteId(row.getUserId());
        term.setCoachId(coach);
        term.setAssignmentKey(body.idempotencyKey());
        term.setAssignmentFingerprint(fingerprint);
        term.setPlanId(plan.getId());
        term.setAssessmentRequired(body.assessmentRequired());
        term.setBasicInfoRequired(true);
        term.setBasicInfo(body.basicInfo());
        term.setQuoteTitle(plan.getTitle());
        term.setQuoteAmount(body.amount() == null ? plan.getPrice() : body.amount());
        term.setQuoteCurrency(plan.getCurrency());
        term.setQuoteDurationDays(days);
        term.setCoachNote(body.description());
        term.setStartsAt(start);
        term.setEndsAt(end);
        term.setStatus(ACTIVE);
        try {
            subscriptions.saveAndFlush(term);
        } catch (DataIntegrityViolationException e) {
            // Concurrent requests using the same coach/key but different roster rows
            // do not share the roster write lock. Preserve the specific API conflict.
            if (e.getCause() instanceof ConstraintViolationException violation
                    && "subscription_assignment_key".equalsIgnoreCase(violation.getConstraintName())) {
                throw new ApiException(409, "ASSIGNMENT_KEY_REUSED", "Assignment key already used",
                        "این کلید قبلاً برای اختصاص دیگری استفاده شده است");
            }
            throw e;
        }
        if (body.assessmentRequired()) {
            if (scopes.saveManualAssessmentScope(term.getId()) != 1) {
                throw ApiException.conflict("ASSESSMENT_SCOPE_UNAVAILABLE");
            }
            notifications.assessmentRequested(term.getAthleteId(), term.getQuoteTitle());
        }
        return programs.detail(coach, term.getId());
    }

    // Compare the original input, even after price/note edits, without retaining a second copy of the note.
    private static String fingerprint(long athlete, Create body) {
        String input = athlete + "|" + body.planId() + "|" + body.assessmentRequired() + "|"
                + body.startsAt() + "|" + body.durationDays() + "|" + body.amount() + "|"
                + (body.description() == null ? "-" : "+" + body.description());
        if (body.basicInfo() != null) input = "basic-info-v1|" + body.basicInfo().canonical() + "|" + input;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LatestProgram latestProgram(long coach, long athlete) {
        access.requireCoach(coach);
        access.requireRoster(coach, athlete);
        return programs.latestPublished(coach, athlete);
    }

    public Summary edit(long coach, long id, Edit body) {
        var term = manual(coach, id);
        if (term.getStatus() != ACTIVE || !term.getEndsAt().isAfter(Instant.now())) {
            throw ApiException.conflict("SUBSCRIPTION_CLOSED");
        }
        if (body.amount() != null) term.setQuoteAmount(body.amount());
        if (body.description() != null) term.setCoachNote(body.description().isBlank() ? null : body.description());
        term.setUpdatedAt(Instant.now());
        subscriptions.flush();
        return programs.detail(coach, id);
    }

    public Summary cancel(long coach, long id) {
        var term = manual(coach, id);
        if (term.getStatus() != CANCELLED) {
            if (term.getStatus() != ACTIVE || !term.getEndsAt().isAfter(Instant.now())) {
                throw ApiException.conflict("SUBSCRIPTION_CLOSED");
            }
            term.setStatus(CANCELLED);
            term.setUpdatedAt(Instant.now());
            subscriptions.flush();
        }
        return programs.detail(coach, id);
    }

    /** Finish a live term as if its deadline had arrived. Never cancel, hide or refund it. */
    public Summary end(long coach, long id) {
        access.requireCoach(coach);
        // Same lock as publication, assessment writes and deletion. Check time
        // after acquiring the lock, so a delayed retry cannot rewrite natural expiry.
        var term = subscriptions.findByIdAndCoachId(id, coach).orElseThrow(ApiException::notFound);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var lifecycle = SubscriptionLifecycle.of(term.getStatus(), term.getStartsAt(), term.getEndsAt(),
                term.getScheduledEndsAt(), now);
        if (lifecycle.status() == EXPIRED) return programs.detail(coach, id);
        if (!lifecycle.canEnd()) throw ApiException.conflict("SUBSCRIPTION_NOT_ACTIVE");
        term.setScheduledEndsAt(term.getEndsAt());
        term.setEndsAt(now);
        term.setStatus(EXPIRED);
        term.setUpdatedAt(now);
        subscriptions.flush();
        return programs.detail(coach, id);
    }

    /** Hide any owned subscription, without deleting its purchase or program ledger. */
    public void delete(long coach, long id) {
        access.requireCoach(coach);
        var term = subscriptions.lockIncludingDeleted(id, coach).orElseThrow(ApiException::notFound);
        if (term.getDeletedAt() != null) return;
        // A legacy pending-payment term may still be settled by Order. Do not
        // acknowledge its payment as delivered after hiding it.
        if (term.getStatus() == PENDING_PAYMENT) throw ApiException.conflict("SUBSCRIPTION_PAYMENT_PENDING");
        Instant now = Instant.now();
        term.setStatus(CANCELLED);
        term.setDeletedAt(now);
        term.setUpdatedAt(now);
        subscriptions.flush();
    }

    private PlanSubscription manual(long coach, long id) {
        access.requireCoach(coach);
        var term = subscriptions.findByIdAndCoachId(id, coach).orElseThrow(ApiException::notFound);
        if (term.getRosterAthleteId() == null || term.getOrderId() != null) {
            throw new ApiException(409, "NOT_COACH_ASSIGNED", "Only coach-assigned subscriptions can be changed here",
                    "از این مسیر فقط اشتراک اختصاص‌یافته توسط مربی قابل تغییر است");
        }
        return term;
    }
}
