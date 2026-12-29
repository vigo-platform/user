package ir.vigoapp.user.repository;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.athlete.AthleteSource;
import ir.vigoapp.user.dto.Dashboards.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

@Repository
public class DashboardRepository {
    private final JdbcClient jdbc;

    public DashboardRepository(JdbcTemplate template) {
        jdbc = JdbcClient.create(template);
    }

    private static final String LIVE = """
            s.deleted_at IS NULL AND s.status = 'ACTIVE' AND s.starts_at <= :at AND s.ends_at > :at
            """;

    // Keep the owner and live-term predicates inside the projection. OFFSET 0 prevents
    // PostgreSQL from inlining the status expression into each aggregate filter.
    private static final String COUNTS = """
            SELECT count(*) AS active_count,
                   count(*) FILTER (WHERE ends_at <= :soon) AS expiring,
                   count(*) FILTER (WHERE NOT delivered AND assessment_status = 'REQUIRED') AS assessments,
                   count(*) FILTER (WHERE NOT delivered AND assessment_status IN ('NOT_REQUIRED','SUBMITTED') AND NOT basic_pending) AS pending,
                   count(*) FILTER (WHERE NOT delivered AND basic_pending) AS basic_info_pending,
                   count(*) FILTER (WHERE delivered) AS delivered
            FROM (
                SELECT s.ends_at, p.delivered, p.assessment_status,
                       (s.basic_info_required AND s.basic_age_years IS NULL) AS basic_pending
                FROM plan_subscriptions s JOIN subscription_program_status p ON p.subscription_id = s.id
                WHERE
            """ + LIVE + " AND %s OFFSET 0 ROWS) live_terms";

    public CoachStats coachStats(long coach, Instant at, Instant soon) {
        // Aggregate separately so a roster entry with several terms still counts once.
        return jdbc.sql("""
                SELECT roster.*, terms.* FROM (
                    SELECT count(*) AS athletes, count(user_id) AS connected FROM coach_athletes
                    WHERE coach_id = :coach AND archived_at IS NULL
                ) roster CROSS JOIN (
                """ + COUNTS.formatted("s.coach_id = :coach") + """
                ) terms
                WHERE EXISTS (SELECT 1 FROM coach_profiles WHERE user_id = :coach AND status = 'APPROVED')
                """).param("coach", coach).param("at", Timestamp.from(at)).param("soon", Timestamp.from(soon))
                .query((rs, i) -> new CoachStats(rs.getLong("athletes"), rs.getLong("connected"),
                        rs.getLong("active_count"), rs.getLong("pending"), rs.getLong("delivered"),
                        rs.getLong("expiring"), rs.getLong("basic_info_pending"))).optional().orElseThrow(ApiException::forbidden);
    }

    public List<RecentAthlete> recentAthletes(long coach) {
        return jdbc.sql("""
                SELECT a.id, a.user_id, a.created_at, a.source,
                       coalesce(u.display_name, trim(concat(a.first_name, ' ', a.last_name))) AS display_name
                FROM coach_athletes a LEFT JOIN users u ON u.id = a.user_id
                WHERE a.coach_id = :coach AND a.archived_at IS NULL
                ORDER BY a.created_at DESC, a.id DESC LIMIT 5
                """).param("coach", coach).query((rs, i) -> new RecentAthlete(rs.getLong("id"),
                        rs.getObject("user_id", Long.class), rs.getString("display_name"),
                        AthleteSource.valueOf(rs.getString("source")), rs.getTimestamp("created_at").toInstant())).list();
    }

    public record AthleteCounts(AthleteStats stats, AthleteActions actions) {}

    public AthleteCounts athleteStats(long athlete, Instant at, Instant soon) {
        return jdbc.sql(COUNTS.formatted("s.athlete_id = :athlete")).param("athlete", athlete)
                .param("at", Timestamp.from(at)).param("soon", Timestamp.from(soon))
                .query((rs, i) -> new AthleteCounts(
                        new AthleteStats(rs.getLong("active_count"), rs.getLong("expiring")),
                        new AthleteActions(rs.getLong("assessments"), rs.getLong("pending"), rs.getLong("basic_info_pending")))).single();
    }

    public List<PublishedProgram> recentPrograms(long athlete, Instant at) {
        return jdbc.sql("""
                SELECT s.id, s.coach_id, c.display_name, s.plan_id, coalesce(s.quote_title, plan.title) AS title,
                       p.source, p.revision, p.assigned_at, s.ends_at, p.published_services,
                       plan.file_id IS NOT NULL AS shared
                FROM plan_subscriptions s JOIN subscription_program_status p ON p.subscription_id = s.id
                JOIN coach_plans plan ON plan.id = s.plan_id
                JOIN coach_profiles c ON c.user_id = s.coach_id
                WHERE s.athlete_id = :athlete AND p.revision IS NOT NULL AND
                """ + LIVE + " ORDER BY p.assigned_at DESC, s.id DESC LIMIT 5")
                .param("athlete", athlete).param("at", Timestamp.from(at))
                .query((rs, i) -> new PublishedProgram(rs.getLong("id"), rs.getLong("coach_id"),
                        rs.getString("display_name"), rs.getLong("plan_id"), rs.getString("title"),
                        rs.getString("source"), rs.getInt("revision"), rs.getTimestamp("assigned_at").toInstant(),
                        rs.getTimestamp("ends_at").toInstant(), List.of(rs.getString("published_services").split(",")),
                        rs.getBoolean("shared"))).list();
    }

    public Admin admin(Instant at, Instant since) {
        return jdbc.sql("""
                SELECT count(*) AS total,
                       count(*) FILTER (WHERE role = 'ATHLETE') AS athletes,
                       count(*) FILTER (WHERE role = 'COACH') AS coaches,
                       count(*) FILTER (WHERE status = 'SUSPENDED') AS suspended,
                       count(*) FILTER (WHERE created_at >= :since AND created_at <= :at) AS new_users,
                       (SELECT count(*) FROM coach_applications WHERE status = 'PENDING') AS applications,
                       (SELECT count(*) FROM coach_profiles WHERE status = 'PENDING') AS profiles,
                       (SELECT count(*) FROM coach_plans WHERE is_active AND NOT is_archived) AS plans,
                       (SELECT count(*) FROM plan_subscriptions s WHERE
                """ + LIVE + ") AS subscriptions FROM users")
                .param("at", Timestamp.from(at)).param("since", Timestamp.from(since))
                .query((rs, i) -> new Admin(new AdminStats(rs.getLong("total"), rs.getLong("athletes"),
                        rs.getLong("coaches"), rs.getLong("suspended"), rs.getLong("subscriptions"),
                        rs.getLong("plans"), rs.getLong("new_users")),
                        new AdminActions(rs.getLong("applications"), rs.getLong("profiles")))).single();
    }
}
