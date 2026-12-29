package ir.vigoapp.user.service.plan.assessment;

import ir.vigoapp.user.notification.NotificationCommands;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import static ir.vigoapp.user.service.plan.assessment.AssessmentV1.*;

@Service
public class SubscriptionAssessmentService {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final NotificationCommands notifications;

    public SubscriptionAssessmentService(JdbcTemplate db, ObjectMapper json, NotificationCommands notifications) {
        this.db = db;
        this.json = json;
        this.notifications = notifications;
    }

    @Transactional(readOnly = true)
    public View athlete(long actor, long id) {
        return load(actor, id, false);
    }

    @Transactional(readOnly = true)
    public View coach(long actor, long id) {
        return forCoach(load(actor, id, true));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public View write(long actor, long id, Map<String,Object> body) {
        // Serialize the first write as well as subsequent edits. A separate SELECT
        // after acquiring this lock sees the latest committed revision.
        var coachIds = db.queryForList("""
                SELECT coach_id FROM plan_subscriptions
                WHERE id = ? AND athlete_id = ? AND deleted_at IS NULL FOR UPDATE
                """, Long.class, id, actor);
        if (coachIds.isEmpty()) throw notFound();
        var current = load(actor, id, false);
        var next = apply(current, body, Instant.now().truncatedTo(ChronoUnit.MICROS));
        if (next == current) return current;

        String answers = json.writeValueAsString(next.answers());
        Timestamp submitted = next.submittedAt() == null ? null : Timestamp.from(next.submittedAt());
        // Bind answers directly to keep them out of Spring JDBC parameter tracing.
        int changed = current.revision() == 0
                ? db.update("""
                        INSERT INTO subscription_assessments(subscription_id, revision, answers, submitted_at)
                        VALUES (?, 1, CAST(? AS jsonb), ?) ON CONFLICT (subscription_id) DO NOTHING
                        """, statement -> {
                    statement.setLong(1, id);
                    statement.setString(2, answers);
                    statement.setTimestamp(3, submitted);
                })
                : db.update("""
                        UPDATE subscription_assessments SET revision = ?, answers = CAST(? AS jsonb),
                               submitted_at = ?, updated_at = clock_timestamp()
                        WHERE subscription_id = ? AND revision = ?
                        """, statement -> {
                    statement.setInt(1, next.revision());
                    statement.setString(2, answers);
                    statement.setTimestamp(3, submitted);
                    statement.setLong(4, id);
                    statement.setInt(5, current.revision());
                });
        if (changed != 1) throw conflict("ASSESSMENT_REVISION_CONFLICT");
        if (current.submittedAt() == null && next.submittedAt() != null) {
            notifications.assessmentSubmitted(coachIds.getFirst(), actor);
        }
        return next;
    }

    private static final String READ = """
            SELECT scope.form_version, scope.services, scope.features,
                   a.revision, a.submitted_at, a.answers,
                   (s.status = 'ACTIVE' AND s.starts_at <= statement_timestamp()
                    AND statement_timestamp() < s.ends_at) AS live
              FROM plan_subscriptions s
              LEFT JOIN plan_purchases p ON p.subscription_id = s.id AND p.order_id = s.order_id
                  AND p.athlete_id = s.athlete_id AND p.coach_id = s.coach_id AND p.plan_id = s.plan_id
              LEFT JOIN plan_purchase_assessment_scopes scope ON
                   (scope.purchase_id = p.id AND s.roster_athlete_id IS NULL)
                   OR (scope.subscription_id = s.id AND s.roster_athlete_id IS NOT NULL AND s.assessment_required)
              LEFT JOIN subscription_assessments a ON a.subscription_id = s.id
             WHERE s.id = ? AND s.deleted_at IS NULL
            """;
    private static final String ATHLETE = " AND s.athlete_id = ?";
    private static final String COACH = """
              AND s.coach_id = ? AND a.submitted_at IS NOT NULL
              AND scope.form_version = 1 AND jsonb_array_length(scope.services) > 0
              AND EXISTS (SELECT 1 FROM coach_profiles c WHERE c.user_id = s.coach_id AND c.status = 'APPROVED')
            """;
    private static final TypeReference<Map<String,Object>> ANSWERS = new TypeReference<>() {};
    private View load(long actor, long id, boolean coach) {
        var rows = db.query(READ + (coach ? COACH : ATHLETE), (rs, index) -> {
            if (!rs.getBoolean("live")) {
                if (coach) throw notFound();
                throw conflict("SUBSCRIPTION_NOT_ACTIVE");
            }
            if (rs.getInt("form_version") != VERSION) {
                if (coach) throw notFound();
                throw conflict("ASSESSMENT_SCOPE_UNAVAILABLE");
            }
            var services = Arrays.asList(json.readValue(rs.getString("services"), String[].class));
            var features = Arrays.asList(json.readValue(rs.getString("features"), String[].class));
            var stamp = rs.getTimestamp("submitted_at");
            String raw = rs.getString("answers");
            return view(id, questions(services,features), rs.getInt("revision"),
                    stamp == null ? null : stamp.toInstant(), raw == null ? Map.of() : json.readValue(raw, ANSWERS));
        }, id, actor);
        if (rows.isEmpty()) throw notFound();
        if (rows.size() != 1) throw conflict("ASSESSMENT_SCOPE_UNAVAILABLE");
        return rows.getFirst();
    }
}
