package ir.vigoapp.user.service.plan;

import ir.vigoapp.user.dto.Dashboards.*;
import ir.vigoapp.user.repository.DashboardRepository;
import ir.vigoapp.user.repository.PlanSubscriptionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class DashboardService {
    private static final Duration WINDOW = Duration.ofDays(7);
    private final DashboardRepository dashboard;
    private final PlanSubscriptionRepository subscriptions;

    // One instant and one read snapshot keep the cards and totals consistent during publication.
    public Coach coach(long coach) {
        var at = Instant.now();
        var stats = dashboard.coachStats(coach, at, at.plus(WINDOW));
        var pending = subscriptions.recentPendingPrograms(coach, at).stream()
                .map(row -> SubscriptionProgramService.summary(row, at))
                .map(s -> new PendingProgram(s.subscriptionId(), s.rosterAthleteId(), s.athleteId(),
                        s.athleteDisplayName(), s.accountLinked(), s.planId(), s.planTitle(), s.source(),
                        s.workflowStatus(), s.assessmentStatus(), s.endsAt(), s.requiredServices(),
                        s.missingServices(), s.sharedFileAvailable(), s.canPublish(), s.programRevision()))
                .toList();
        return new Coach(stats, new CoachActions(pending), new CoachActivity(dashboard.recentAthletes(coach)));
    }

    public Athlete athlete(long athlete) {
        var at = Instant.now();
        var counts = dashboard.athleteStats(athlete, at, at.plus(WINDOW));
        return new Athlete(counts.stats(), counts.actions(), new AthleteActivity(dashboard.recentPrograms(athlete, at)));
    }

    public Admin admin() {
        var at = Instant.now();
        return dashboard.admin(at, at.minus(WINDOW));
    }
}
