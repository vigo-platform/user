package ir.vigoapp.user.service.plan.dynamic;

import ir.vigoapp.user.dto.plan.DynamicProgram.DraftDocument;
import ir.vigoapp.user.dto.plan.DynamicProgram.Meal;
import ir.vigoapp.user.dto.plan.DynamicProgram.MealItem;
import ir.vigoapp.user.dto.plan.DynamicProgram.NutritionDay;
import ir.vigoapp.user.dto.plan.DynamicProgram.NutritionSection;
import ir.vigoapp.user.dto.plan.DynamicProgram.SupplementItem;
import ir.vigoapp.user.dto.plan.DynamicProgram.SupplementSection;
import ir.vigoapp.user.dto.plan.DynamicProgram.WorkoutDay;
import ir.vigoapp.user.dto.plan.DynamicProgram.WorkoutExercise;
import ir.vigoapp.user.dto.plan.DynamicProgram.WorkoutSection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** JDBC access to dynamic program drafts and immutable published revisions. */
@Repository
public class ProgramStore {
    private static final String KIND_ORDER_SQL =
            "CASE service_code WHEN 'WORKOUT' THEN 1 WHEN 'NUTRITION' THEN 2 WHEN 'SUPPLEMENT' THEN 3 ELSE 4 END";

    private final JdbcTemplate db;

    public ProgramStore(JdbcTemplate db) {
        this.db = db;
    }

    public record DraftHeader(int draftVersion, Integer assessmentRevision, Instant updatedAt,
                              Integer workoutChangedVersion, Integer nutritionChangedVersion,
                              Integer supplementChangedVersion) {
        public Integer changedVersion(String kind) {
            return switch (kind) {
                case "WORKOUT" -> workoutChangedVersion;
                case "NUTRITION" -> nutritionChangedVersion;
                case "SUPPLEMENT" -> supplementChangedVersion;
                default -> throw new IllegalArgumentException("Unknown draft kind");
            };
        }
    }

    public record AssessmentRow(int revision, Instant submittedAt) { }

    public record RevisionRow(int revision, int draftVersion, Integer assessmentRevision, String content,
                              Instant publishedAt) { }

    public record RevisionMeta(int revision, int draftVersion, Integer assessmentRevision, Instant publishedAt) { }

    public record FileRevisionRow(UUID fileId, int revision, String service, Instant assignedAt) { }

    // ---------------------------------------------------------------- draft header and assessment

    public Optional<DraftHeader> draftHeader(long subscriptionId) {
        return db.query("""
                SELECT draft_version, assessment_revision, updated_at,
                       workout_changed_version, nutrition_changed_version, supplement_changed_version
                  FROM subscription_program_drafts
                 WHERE subscription_id = ?
                """, (rs, i) -> new DraftHeader(rs.getInt("draft_version"), nullableInt(rs, "assessment_revision"),
                instant(rs.getTimestamp("updated_at")), nullableInt(rs, "workout_changed_version"),
                nullableInt(rs, "nutrition_changed_version"), nullableInt(rs, "supplement_changed_version")),
                subscriptionId).stream().findFirst();
    }

    public Optional<AssessmentRow> assessment(long subscriptionId) {
        return db.query("""
                SELECT revision, submitted_at FROM subscription_assessments WHERE subscription_id = ?
                """, (rs, i) -> new AssessmentRow(rs.getInt("revision"), instant(rs.getTimestamp("submitted_at"))),
                subscriptionId).stream().findFirst();
    }

    public Optional<Integer> submittedAssessmentRevision(long subscriptionId) {
        return db.query("""
                SELECT revision FROM subscription_assessments
                 WHERE subscription_id = ? AND submitted_at IS NOT NULL
                """, (rs, i) -> rs.getInt("revision"), subscriptionId).stream().findFirst();
    }

    /** Latest saved draft version that has actually been published for each kind. */
    public Map<String, Integer> publishedDraftVersions(long subscriptionId) {
        return db.query("""
                SELECT s.service_code, MAX(r.draft_version) AS draft_version
                  FROM subscription_program_revisions r
                  JOIN subscription_program_revision_services s
                    ON s.subscription_id = r.subscription_id AND s.revision = r.revision
                 WHERE r.subscription_id = ? GROUP BY s.service_code
                """, rs -> {
            var result = new HashMap<String, Integer>();
            while (rs.next()) result.put(rs.getString("service_code"), rs.getInt("draft_version"));
            return result;
        }, subscriptionId);
    }

    public void insertDraftHeader(long subscriptionId, long coachId, Integer assessmentRevision, Instant now) {
        db.update("""
                INSERT INTO subscription_program_drafts
                    (subscription_id, coach_id, draft_version, assessment_revision, created_at, updated_at)
                VALUES (?, ?, 1, ?, ?, ?)
                """, subscriptionId, coachId, assessmentRevision, Timestamp.from(now), Timestamp.from(now));
    }

    public int bumpDraftHeader(long subscriptionId, int expectedVersion, Integer assessmentRevision, Instant now) {
        return db.update("""
                UPDATE subscription_program_drafts
                   SET draft_version = draft_version + 1, assessment_revision = ?, updated_at = ?
                 WHERE subscription_id = ? AND draft_version = ?
                """, assessmentRevision, Timestamp.from(now), subscriptionId, expectedVersion);
    }

    public void updateDraftChangedVersions(long subscriptionId, Integer workout, Integer nutrition, Integer supplement) {
        db.update("""
                UPDATE subscription_program_drafts
                   SET workout_changed_version = ?, nutrition_changed_version = ?, supplement_changed_version = ?
                 WHERE subscription_id = ?
                """, workout, nutrition, supplement, subscriptionId);
    }

    // ---------------------------------------------------------------- draft rows

    public DraftDocument loadDraft(long subscriptionId) {
        var dayRows = db.query("""
                SELECT id, kind, day_number, title, is_rest_day, notes FROM program_draft_days
                 WHERE subscription_id = ? ORDER BY day_number, id
                """, (rs, i) -> new DayRow(rs.getLong("id"), rs.getString("kind"), rs.getInt("day_number"),
                rs.getString("title"), rs.getBoolean("is_rest_day"), rs.getString("notes")), subscriptionId);
        var workoutDays = new ArrayList<WorkoutDay>();
        var nutritionDays = new ArrayList<NutritionDay>();
        boolean hasWorkout = false, hasNutrition = false;
        for (DayRow day : dayRows) {
            if ("WORKOUT".equals(day.kind())) {
                hasWorkout = true;
                workoutDays.add(new WorkoutDay(day.dayNumber(), day.title(), day.restDay(), day.notes(), exercises(day.id())));
            } else {
                hasNutrition = true;
                nutritionDays.add(new NutritionDay(day.dayNumber(), day.title(), day.notes(), meals(day.id())));
            }
        }
        var supplements = db.query("""
                SELECT position, supplement_id, supplement_name, dose, unit, timing, frequency, notes
                  FROM program_draft_supplements WHERE subscription_id = ? ORDER BY position
                """, (rs, i) -> new SupplementItem(rs.getInt("position"), nullableLong(rs, "supplement_id"),
                rs.getString("supplement_name"), rs.getBigDecimal("dose"), rs.getString("unit"),
                rs.getString("timing"), rs.getString("frequency"), rs.getString("notes")), subscriptionId);
        return new DraftDocument(
                hasWorkout ? new WorkoutSection(workoutDays) : null,
                hasNutrition ? new NutritionSection(nutritionDays) : null,
                supplements.isEmpty() ? null : new SupplementSection(supplements));
    }

    private List<WorkoutExercise> exercises(long dayId) {
        return db.query("""
                SELECT position, exercise_id, exercise_name, sets, reps_min, reps_max, duration_seconds,
                       rest_seconds, tempo, rpe, notes
                  FROM program_draft_exercises WHERE day_id = ? ORDER BY position
                """, (rs, i) -> new WorkoutExercise(rs.getInt("position"), nullableLong(rs, "exercise_id"),
                rs.getString("exercise_name"), rs.getInt("sets"), nullableInt(rs, "reps_min"),
                nullableInt(rs, "reps_max"), nullableInt(rs, "duration_seconds"), rs.getInt("rest_seconds"),
                rs.getString("tempo"), rs.getBigDecimal("rpe"), rs.getString("notes")), dayId);
    }

    private List<Meal> meals(long dayId) {
        return db.query("""
                SELECT id, position, meal_type, title, time_hint, notes FROM program_draft_meals
                 WHERE day_id = ? ORDER BY position
                """, (rs, i) -> new Meal(rs.getInt("position"), rs.getString("meal_type"), rs.getString("title"),
                rs.getString("time_hint"), rs.getString("notes"), items(rs.getLong("id"))), dayId);
    }

    private List<MealItem> items(long mealId) {
        return db.query("""
                SELECT position, food_id, food_name, amount, unit, note FROM program_draft_meal_items
                 WHERE meal_id = ? ORDER BY position
                """, (rs, i) -> new MealItem(rs.getInt("position"), nullableLong(rs, "food_id"),
                rs.getString("food_name"), rs.getBigDecimal("amount"), rs.getString("unit"),
                rs.getString("note")), mealId);
    }

    /** Replaces every draft child row in one transaction (the caller owns the transaction). */
    public void replaceDraftContent(long subscriptionId, DraftDocument doc) {
        db.update("""
                DELETE FROM program_draft_meal_items WHERE meal_id IN (
                    SELECT m.id FROM program_draft_meals m JOIN program_draft_days d ON d.id = m.day_id
                     WHERE d.subscription_id = ?)
                """, subscriptionId);
        db.update("DELETE FROM program_draft_meals WHERE day_id IN (SELECT id FROM program_draft_days WHERE subscription_id = ?)",
                subscriptionId);
        db.update("DELETE FROM program_draft_exercises WHERE day_id IN (SELECT id FROM program_draft_days WHERE subscription_id = ?)",
                subscriptionId);
        db.update("DELETE FROM program_draft_days WHERE subscription_id = ?", subscriptionId);
        db.update("DELETE FROM program_draft_supplements WHERE subscription_id = ?", subscriptionId);
        if (doc == null) return;
        if (doc.workout() != null) {
            for (WorkoutDay day : doc.workout().days()) {
                long dayId = insertDay(subscriptionId, "WORKOUT", day.dayNumber(), day.title(), day.restDay(), day.notes());
                for (WorkoutExercise ex : day.exercises()) {
                    db.update("""
                            INSERT INTO program_draft_exercises (day_id, kind, position, exercise_id, exercise_name,
                                sets, reps_min, reps_max, duration_seconds, rest_seconds, tempo, rpe, notes)
                            VALUES (?, 'WORKOUT', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """, dayId, ex.position(), ex.exerciseId(), ex.name(), ex.sets(), ex.repsMin(),
                            ex.repsMax(), ex.durationSeconds(), ex.restSeconds(), ex.tempo(), ex.rpe(), ex.notes());
                }
            }
        }
        if (doc.nutrition() != null) {
            for (NutritionDay day : doc.nutrition().days()) {
                long dayId = insertDay(subscriptionId, "NUTRITION", day.dayNumber(), day.title(), false, day.notes());
                for (Meal meal : day.meals()) {
                    long mealId = insertMeal(dayId, meal);
                    for (MealItem item : meal.items()) {
                        db.update("""
                                INSERT INTO program_draft_meal_items (meal_id, position, food_id, food_name, amount, unit, note)
                                VALUES (?, ?, ?, ?, ?, ?, ?)
                                """, mealId, item.position(), item.foodId(), item.name(), item.amount(), item.unit(), item.note());
                    }
                }
            }
        }
        if (doc.supplement() != null) {
            for (SupplementItem item : doc.supplement().items()) {
                db.update("""
                        INSERT INTO program_draft_supplements (subscription_id, position, supplement_id,
                            supplement_name, dose, unit, timing, frequency, notes)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, subscriptionId, item.position(), item.supplementId(), item.name(), item.dose(),
                        item.unit(), item.timing(), item.frequency(), item.notes());
            }
        }
    }

    private long insertDay(long subscriptionId, String kind, int dayNumber, String title, boolean restDay, String notes) {
        db.update("""
                INSERT INTO program_draft_days (subscription_id, kind, day_number, title, is_rest_day, notes)
                VALUES (?, ?, ?, ?, ?, ?)
                """, subscriptionId, kind, dayNumber, title, restDay, notes);
        Long id = db.queryForObject("""
                SELECT id FROM program_draft_days WHERE subscription_id = ? AND kind = ? AND day_number = ?
                """, Long.class, subscriptionId, kind, dayNumber);
        if (id == null) throw new IllegalStateException("Draft day was not stored");
        return id;
    }

    private long insertMeal(long dayId, Meal meal) {
        db.update("""
                INSERT INTO program_draft_meals (day_id, kind, position, meal_type, title, time_hint, notes)
                VALUES (?, 'NUTRITION', ?, ?, ?, ?, ?)
                """, dayId, meal.position(), meal.mealType(), meal.title(), meal.timeHint(), meal.notes());
        Long id = db.queryForObject("SELECT id FROM program_draft_meals WHERE day_id = ? AND position = ?",
                Long.class, dayId, meal.position());
        if (id == null) throw new IllegalStateException("Draft meal was not stored");
        return id;
    }

    // ---------------------------------------------------------------- published revisions

    public void insertRevision(long subscriptionId, int revision, int draftVersion, long coachId,
                               Integer assessmentRevision, String content, Instant publishedAt) {
        db.update("""
                INSERT INTO subscription_program_revisions
                    (subscription_id, revision, source, draft_version, coach_id, assessment_revision, content, published_at)
                VALUES (?, ?, 'DYNAMIC', ?, ?, ?, CAST(? AS jsonb), ?)
                """, subscriptionId, revision, draftVersion, coachId, assessmentRevision, content,
                Timestamp.from(publishedAt));
    }

    public void insertRevisionServices(long subscriptionId, int revision, List<String> kinds) {
        for (String kind : kinds) {
            db.update("""
                    INSERT INTO subscription_program_revision_services (subscription_id, revision, service_code)
                    VALUES (?, ?, ?)
                    """, subscriptionId, revision, kind);
        }
    }

    public Optional<RevisionRow> dynamicRevision(long subscriptionId, int revision) {
        return db.query("""
                SELECT revision, draft_version, assessment_revision, content, published_at
                  FROM subscription_program_revisions WHERE subscription_id = ? AND revision = ?
                """, (rs, i) -> new RevisionRow(rs.getInt("revision"), rs.getInt("draft_version"),
                nullableInt(rs, "assessment_revision"), rs.getString("content"),
                instant(rs.getTimestamp("published_at"))), subscriptionId, revision).stream().findFirst();
    }

    public List<RevisionMeta> dynamicRevisions(long subscriptionId) {
        return db.query("""
                SELECT revision, draft_version, assessment_revision, published_at
                  FROM subscription_program_revisions WHERE subscription_id = ? ORDER BY revision DESC
                """, (rs, i) -> new RevisionMeta(rs.getInt("revision"), rs.getInt("draft_version"),
                nullableInt(rs, "assessment_revision"), instant(rs.getTimestamp("published_at"))), subscriptionId);
    }

    public List<String> revisionKinds(long subscriptionId, int revision) {
        return db.query("SELECT service_code FROM subscription_program_revision_services"
                        + " WHERE subscription_id = ? AND revision = ? ORDER BY " + KIND_ORDER_SQL,
                (rs, i) -> rs.getString("service_code"), subscriptionId, revision);
    }

    public List<FileRevisionRow> fileRevisions(long subscriptionId) {
        return db.query("""
                SELECT file_id, revision, service_code, assigned_at FROM plan_file_assignments
                 WHERE subscription_id = ? AND revision IS NOT NULL ORDER BY revision DESC, service_code
                """, (rs, i) -> fileRow(rs), subscriptionId);
    }

    public List<FileRevisionRow> fileRevisions(long subscriptionId, int revision) {
        return db.query("""
                SELECT file_id, revision, service_code, assigned_at FROM plan_file_assignments
                 WHERE subscription_id = ? AND revision = ? ORDER BY service_code
                """, (rs, i) -> fileRow(rs), subscriptionId, revision);
    }

    private static FileRevisionRow fileRow(ResultSet rs) throws SQLException {
        return new FileRevisionRow(rs.getObject("file_id", UUID.class), rs.getInt("revision"),
                rs.getString("service_code"), instant(rs.getTimestamp("assigned_at")));
    }

    private record DayRow(long id, String kind, int dayNumber, String title, boolean restDay, String notes) { }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    @SuppressWarnings("unused")
    private static BigDecimal decimal(ResultSet rs, String column) throws SQLException {
        return rs.getBigDecimal(column);
    }
}
