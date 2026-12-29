package ir.vigoapp.user.dto;

import ir.vigoapp.user.domain.athlete.AthleteSource;

import java.time.Instant;
import java.util.List;

/** Dashboard cards intentionally exclude contacts, private notes, draft UUIDs and signed URLs. */
public final class Dashboards {
    private Dashboards() {}

    public record Coach(CoachStats statistics, CoachActions actionRequired, CoachActivity recentActivity) {}
    public record CoachStats(long totalAthletes, long connectedAthletes, long activeSubscriptions,
                             long pendingPrograms, long deliveredPrograms, long expiringSubscriptions, long waitingForBasicInfo) {}
    public record CoachActions(List<PendingProgram> lastFivePendingPrograms) {}
    public record CoachActivity(List<RecentAthlete> lastFiveAthletes) {}
    public record RecentAthlete(long athleteId, Long userId, String displayName, AthleteSource source,
                                Instant createdAt) {}
    public record PendingProgram(long subscriptionId, Long rosterAthleteId, Long athleteId,
                                 String athleteDisplayName, boolean accountLinked, long planId, String planTitle,
                                 String source, String workflowStatus, String assessmentStatus, Instant endsAt,
                                 List<String> requiredServices, List<String> missingServices,
                                 boolean sharedFileAvailable, boolean canPublish, int programRevision) {}

    public record Athlete(AthleteStats statistics, AthleteActions actionRequired, AthleteActivity recentActivity) {}
    public record AthleteStats(long activeSubscriptions, long expiringSubscriptions) {}
    public record AthleteActions(long pendingAssessments, long pendingPrograms, long pendingBasicInfo) {}
    public record AthleteActivity(List<PublishedProgram> lastFivePrograms) {}
    public record PublishedProgram(long subscriptionId, long coachId, String coachDisplayName, long planId,
                                   String planTitle, String source, int programRevision, Instant programAssignedAt,
                                   Instant endsAt, List<String> publishedServices, boolean sharedFileAvailable) {}

    public record Admin(AdminStats statistics, AdminActions actionRequired) {}
    public record AdminStats(long totalUsers, long totalAthletes, long totalCoaches, long suspendedUsers,
                             long activeSubscriptions, long activePlans, long newUsersLast7Days) {}
    public record AdminActions(long pendingCoachApplications, long pendingCoachProfiles) {}
}
