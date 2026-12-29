package ir.vigoapp.user.service.plan;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.AccountStatus;
import ir.vigoapp.user.domain.CoachStatus;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import ir.vigoapp.user.entity.plan.subscription.AthleteBasicInfo;
import ir.vigoapp.user.entity.plan.subscription.PlanSubscription;
import ir.vigoapp.user.repository.CoachRepository;
import ir.vigoapp.user.repository.PlanSubscriptionRepository;
import ir.vigoapp.user.repository.athlete.CoachAthleteRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

@Service
@RequiredArgsConstructor
public class SubscriptionBasicInfoService {
    private final PlanSubscriptionRepository subscriptions;
    private final CoachRepository coaches;
    private final CoachAthleteRepository athletes;

    public record View(long subscriptionId, String status, String responder, AthleteBasicInfo basicInfo) {}
    public record HistoryPoint(long subscriptionId, long planId, String planTitle, Instant startsAt,
                               int ageYears, BigDecimal heightCm, BigDecimal weightKg) {}
    public record History(long rosterAthleteId, List<HistoryPoint> points) {}

    @Transactional(readOnly = true)
    public History history(long coachId, long rosterAthleteId) {
        requireCoach(coachId);
        if (!athletes.existsByCoachIdAndId(coachId, rosterAthleteId)) throw ApiException.notFound();
        var points = subscriptions.findBasicInfoHistory(coachId, rosterAthleteId).stream()
                .map(row -> new HistoryPoint(row.getSubscriptionId(), row.getPlanId(), row.getPlanTitle(),
                        row.getStartsAt(), row.getAgeYears(), row.getHeightCm(), row.getWeightKg()))
                .toList();
        return new History(rosterAthleteId, points);
    }

    public static void requireProvided(AthleteBasicInfo info) {
        if (info == null) throw new ApiException(400, "BASIC_INFO_REQUIRED", "Basic athlete information is required",
                "ثبت اطلاعات پایه ورزشکار الزامی است");
    }

    private static String responder(PlanSubscription term) {
        return term.getRosterAthleteId() != null && !term.isAssessmentRequired() ? "COACH" : "ATHLETE";
    }

    private static View view(PlanSubscription term) {
        String status = term.getBasicInfo() != null ? "COMPLETED" : term.isBasicInfoRequired() ? "REQUIRED" : "NOT_REQUIRED";
        return new View(term.getId(), status, responder(term), term.getBasicInfo());
    }

    @Transactional(readOnly = true)
    public View read(long actor, long id, boolean coach) {
        if (coach) requireCoach(actor);
        var term = (coach ? subscriptions.findByIdAndCoachIdAndDeletedAtIsNull(id, actor)
                : subscriptions.findByIdAndAthleteIdAndDeletedAtIsNull(id, actor)).orElseThrow(ApiException::notFound);
        return view(term);
    }

    @Transactional
    public View write(long actor, long id, boolean coach, AthleteBasicInfo info) {
        requireProvided(info);
        if (coach) requireCoach(actor);
        // Same lock as program publication, account linking and soft deletion.
        var term = (coach ? subscriptions.findByIdAndCoachId(id, actor)
                : subscriptions.lockForAthlete(id, actor)).orElseThrow(ApiException::notFound);
        if (!responder(term).equals(coach ? "COACH" : "ATHLETE")) throw ApiException.forbidden();
        if (term.getStatus() != SubscriptionStatus.ACTIVE || term.getEndsAt() == null
                || !term.getEndsAt().isAfter(Instant.now())) throw ApiException.conflict("SUBSCRIPTION_CLOSED");
        if (term.getBasicInfo() != null && term.getBasicInfo().canonical().equals(info.canonical())) return view(term);
        term.setBasicInfo(info);
        term.setUpdatedAt(Instant.now());
        subscriptions.flush();
        return view(term);
    }

    private void requireCoach(long id) {
        var coach = coaches.findByUserId(id).orElseThrow(ApiException::forbidden);
        if (coach.getStatus() != CoachStatus.APPROVED || coach.getUser().getRole() != Role.COACH
                || coach.getUser().getStatus() != AccountStatus.ACTIVE) throw ApiException.forbidden();
    }
}
