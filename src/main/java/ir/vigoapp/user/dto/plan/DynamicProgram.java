package ir.vigoapp.user.dto.plan;

import com.fasterxml.jackson.annotation.JsonProperty;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionLifecycle.EndReason;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Dynamic Program Builder documents, views and requests (snake_case REST contract). */
public final class DynamicProgram {
    private DynamicProgram() { }

    // ---------- Draft document (C2 / C3) ----------
    public record DraftDocument(
            WorkoutSection workout,
            NutritionSection nutrition,
            SupplementSection supplement) { }

    public record WorkoutSection(List<WorkoutDay> days) { }

    public record WorkoutDay(
            @JsonProperty("day_number") int dayNumber,
            String title,
            @JsonProperty("is_rest_day") boolean restDay,
            String notes,
            List<WorkoutExercise> exercises) { }

    public record WorkoutExercise(
            int position,
            @JsonProperty("exercise_id") Long exerciseId,
            String name,
            int sets,
            @JsonProperty("reps_min") Integer repsMin,
            @JsonProperty("reps_max") Integer repsMax,
            @JsonProperty("duration_seconds") Integer durationSeconds,
            @JsonProperty("rest_seconds") int restSeconds,
            String tempo,
            BigDecimal rpe,
            String notes) { }

    public record NutritionSection(List<NutritionDay> days) { }

    public record NutritionDay(
            @JsonProperty("day_number") int dayNumber,
            String title,
            String notes,
            List<Meal> meals) { }

    public record Meal(
            int position,
            @JsonProperty("meal_type") String mealType,
            String title,
            @JsonProperty("time_hint") String timeHint,
            String notes,
            List<MealItem> items) { }

    public record MealItem(
            int position,
            @JsonProperty("food_id") Long foodId,
            String name,
            BigDecimal amount,
            String unit,
            String note) { }

    public record SupplementSection(List<SupplementItem> items) { }

    public record SupplementItem(
            int position,
            @JsonProperty("supplement_id") Long supplementId,
            String name,
            BigDecimal dose,
            String unit,
            String timing,
            String frequency,
            String notes) { }

    // ---------- Draft summary ----------
    public record DraftSummary(WorkoutSummary workout, NutritionSummary nutrition, SupplementSummary supplement) { }

    public record WorkoutSummary(
            @JsonProperty("training_days") int trainingDays,
            @JsonProperty("rest_days") int restDays,
            @JsonProperty("total_exercises") int totalExercises,
            @JsonProperty("total_sets") int totalSets) { }

    public record NutritionSummary(
            int days,
            int meals,
            @JsonProperty("unknown_items") int unknownItems,
            @JsonProperty("daily_average") DailyAverage dailyAverage) { }

    public record DailyAverage(
            double kcal,
            @JsonProperty("protein_g") double proteinG,
            @JsonProperty("carb_g") double carbG,
            @JsonProperty("fat_g") double fatG) { }

    public record SupplementSummary(int count) { }

    // ---------- Validation issue ----------
    public record Issue(String path, String code) { }

    // ---------- C1 overview ----------
    public record Overview(
            @JsonProperty("subscription_id") long subscriptionId,
            @JsonProperty("plan_id") long planId,
            @JsonProperty("athlete_id") Long athleteId,
            @JsonProperty("athlete_display_name") String athleteDisplayName,
            @JsonProperty("plan_title") String planTitle,
            @JsonProperty("subscription_status") SubscriptionStatus subscriptionStatus,
            @JsonProperty("starts_at") Instant startsAt,
            @JsonProperty("ends_at") Instant endsAt,
            @JsonProperty("allowed_kinds") List<String> allowedKinds,
            AssessmentInfo assessment,
            DeliveryInfo delivery,
            DraftInfo draft,
            @JsonProperty("basic_info_status") String basicInfoStatus,
            @JsonProperty("basic_info_responder") String basicInfoResponder,
            @JsonProperty("scheduled_ends_at") Instant scheduledEndsAt,
            @JsonProperty("ended_at") Instant endedAt,
            @JsonProperty("end_reason") EndReason endReason,
            @JsonProperty("can_end") boolean canEnd) { }

    public record AssessmentInfo(boolean available, Integer revision, @JsonProperty("submitted_at") Instant submittedAt) { }

    public record DeliveryInfo(
            String status,
            String source,
            @JsonProperty("program_revision") int programRevision,
            @JsonProperty("published_at") Instant publishedAt,
            List<ServiceDelivery> services) { }

    public record ServiceDelivery(
            String service,
            String source,
            @JsonProperty("program_revision") int programRevision,
            @JsonProperty("published_at") Instant publishedAt) { }

    public record DraftInfo(
            boolean exists,
            @JsonProperty("draft_version") int draftVersion,
            @JsonProperty("updated_at") Instant updatedAt,
            @JsonProperty("has_unpublished_changes") boolean hasUnpublishedChanges,
            @JsonProperty("unpublished_kinds") List<String> unpublishedKinds) { }

    // ---------- C2 / C3 draft views ----------
    public record DraftView(
            @JsonProperty("subscription_id") long subscriptionId,
            @JsonProperty("draft_version") int draftVersion,
            @JsonProperty("updated_at") Instant updatedAt,
            @JsonProperty("allowed_kinds") List<String> allowedKinds,
            @JsonProperty("assessment_revision") Integer assessmentRevision,
            DraftDocument content) { }

    public record DraftSaved(
            @JsonProperty("subscription_id") long subscriptionId,
            @JsonProperty("draft_version") int draftVersion,
            @JsonProperty("updated_at") Instant updatedAt,
            @JsonProperty("allowed_kinds") List<String> allowedKinds,
            @JsonProperty("assessment_revision") Integer assessmentRevision,
            DraftDocument content,
            DraftSummary summary) { }

    // ---------- C4 publish ----------
    public record PublishResult(
            @JsonProperty("subscription_id") long subscriptionId,
            @JsonProperty("program_revision") int programRevision,
            String source,
            List<String> kinds,
            @JsonProperty("published_at") Instant publishedAt,
            @JsonProperty("assessment_revision") Integer assessmentRevision) { }

    // ---------- C5 / C6 revisions ----------
    public record RevisionFile(String service, @JsonProperty("file_id") UUID fileId) { }

    public record RevisionItem(
            int revision,
            String source,
            @JsonProperty("published_at") Instant publishedAt,
            List<String> kinds,
            @JsonProperty("assessment_revision") Integer assessmentRevision,
            @JsonProperty("draft_version") Integer draftVersion,
            @JsonProperty("file_id") UUID fileId,
            List<RevisionFile> files) { }

    public record RevisionList(
            @JsonProperty("subscription_id") long subscriptionId,
            @JsonProperty("current_revision") int currentRevision,
            List<RevisionItem> items) { }

    public record RevisionDetail(
            int revision,
            String source,
            @JsonProperty("published_at") Instant publishedAt,
            @JsonProperty("draft_version") Integer draftVersion,
            @JsonProperty("assessment_revision") Integer assessmentRevision,
            List<String> kinds,
            List<RevisionFile> files,
            JsonNode content) { }

    // ---------- A1 athlete read ----------
    public record AthleteDelivery(
            String service,
            String source,
            @JsonProperty("program_revision") int programRevision,
            @JsonProperty("published_at") Instant publishedAt,
            JsonNode content) { }

    public record AthleteProgram(
            @JsonProperty("subscription_id") long subscriptionId,
            @JsonProperty("program_revision") int programRevision,
            String source,
            @JsonProperty("published_at") Instant publishedAt,
            List<String> kinds,
            JsonNode content,
            List<AthleteDelivery> deliveries) { }

    // ---------- K1-K3 catalogue ----------
    public record ExerciseItem(
            long id,
            String scope,
            String owner,
            String name,
            @JsonProperty("name_fa") String nameFa,
            String category,
            @JsonProperty("muscle_group") String muscleGroup,
            @JsonProperty("equipment_level") String equipmentLevel,
            String description) { }

    public record FoodItem(
            long id,
            String scope,
            String owner,
            @JsonProperty("name_fa") String nameFa,
            @JsonProperty("name_en") String nameEn,
            String category,
            @JsonProperty("serving_label") String servingLabel,
            @JsonProperty("serving_grams") BigDecimal servingGrams,
            BigDecimal kcal,
            @JsonProperty("protein_g") BigDecimal proteinG,
            @JsonProperty("carb_g") BigDecimal carbG,
            @JsonProperty("fat_g") BigDecimal fatG,
            @JsonProperty("fiber_g") BigDecimal fiberG) { }

    public record SupplementItemView(
            long id,
            String scope,
            String owner,
            @JsonProperty("name_fa") String nameFa,
            @JsonProperty("name_en") String nameEn,
            String category,
            @JsonProperty("default_unit") String defaultUnit,
            @JsonProperty("default_note") String defaultNote) { }
}
