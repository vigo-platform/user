package ir.vigoapp.user.service.plan.dynamic;

import ir.vigoapp.user.dto.plan.DynamicProgram.Issue;
import ir.vigoapp.user.repository.ProgramCatalogRepository.ExerciseRef;
import ir.vigoapp.user.repository.ProgramCatalogRepository.FoodRef;
import ir.vigoapp.user.repository.ProgramCatalogRepository.Lookup;
import ir.vigoapp.user.repository.ProgramCatalogRepository.SupplementRef;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ProgramDocumentCodecTest {
    private final JsonMapper json = JsonMapper.builder().build();

    private final Lookup lookup = new Lookup(
            Map.of(1L, new ExerciseRef(1, "Barbell Squat", "اسکوات هالتر", "STRENGTH", "Quadriceps", "GYM", "desc")),
            Map.of(
                    10L, new FoodRef(10, "تخم‌مرغ", "Egg", "PROTEIN", "1 egg (50 g)",
                            new BigDecimal("50"), new BigDecimal("77.5"), new BigDecimal("6.5"),
                            new BigDecimal("0.55"), new BigDecimal("5.5"), BigDecimal.ZERO),
                    20L, new FoodRef(20, "سینه مرغ پخته", "Chicken breast", "PROTEIN", "100 g cooked",
                            new BigDecimal("100"), new BigDecimal("165"), new BigDecimal("31"),
                            new BigDecimal("0"), new BigDecimal("3.6"), BigDecimal.ZERO)),
            Map.of(5L, new SupplementRef(5, "کراتین مونوهیدرات", "Creatine monohydrate", "CREATINE", "GRAM", "note")));

    private static final String FULL = """
            {
              "workout": { "days": [
                { "day_number": 1, "title": "Chest & back", "is_rest_day": false, "notes": "Warm up.",
                  "exercises": [
                    { "position": 1, "exercise_id": 1, "name": "Ignored client name", "sets": 4,
                      "reps_min": 8, "reps_max": 12, "rest_seconds": 90, "tempo": "2-0-1", "rpe": 7.5, "notes": null },
                    { "position": 2, "exercise_id": null, "name": "Cable pull-through (custom)", "sets": 3,
                      "duration_seconds": 45, "rest_seconds": 60 } ] },
                { "day_number": 2, "title": "Rest", "is_rest_day": true, "exercises": [] }
              ] },
              "nutrition": { "days": [
                { "day_number": 1, "title": "Day 1", "meals": [
                  { "position": 1, "meal_type": "BREAKFAST", "title": "Breakfast", "time_hint": "07:30",
                    "items": [
                      { "position": 1, "food_id": 10, "name": "ignored", "amount": 2, "unit": "SERVING" },
                      { "position": 2, "food_id": 20, "amount": 100, "unit": "GRAM", "note": "grilled" },
                      { "position": 3, "food_id": null, "name": "Home-made bread", "amount": 80, "unit": "GRAM" } ] } ] }
              ] },
              "supplement": { "items": [
                { "position": 1, "supplement_id": 5, "dose": 5, "unit": "GRAM", "timing": "POST_WORKOUT",
                  "frequency": "TRAINING_DAYS", "notes": "With water." } ] }
            }
            """;

    @Test
    void parsesResolvesCatalogueNamesAndComputesSummary() {
        var parsed = ProgramDocumentCodec.parse(json.readTree(FULL), lookup);
        assertThat(parsed.issues()).isEmpty();
        var doc = parsed.document();
        assertThat(doc.workout().days().getFirst().exercises().getFirst().name()).isEqualTo("Barbell Squat");
        assertThat(doc.workout().days().getFirst().exercises().get(1).name()).isEqualTo("Cable pull-through (custom)");
        assertThat(doc.nutrition().days().getFirst().meals().getFirst().items().getFirst().name()).isEqualTo("تخم‌مرغ");
        assertThat(doc.supplement().items().getFirst().name()).isEqualTo("کراتین مونوهیدرات");

        var summary = ProgramDocumentCodec.summary(doc, lookup);
        assertThat(summary.workout().trainingDays()).isEqualTo(1);
        assertThat(summary.workout().restDays()).isEqualTo(1);
        assertThat(summary.workout().totalExercises()).isEqualTo(2);
        assertThat(summary.workout().totalSets()).isEqualTo(7);
        assertThat(summary.nutrition().days()).isEqualTo(1);
        assertThat(summary.nutrition().meals()).isEqualTo(1);
        assertThat(summary.nutrition().unknownItems()).isEqualTo(1);
        assertThat(summary.nutrition().dailyAverage().kcal()).isEqualTo(320.0);
        assertThat(summary.nutrition().dailyAverage().proteinG()).isEqualTo(44.0);
        assertThat(summary.nutrition().dailyAverage().carbG()).isEqualTo(1.1);
        assertThat(summary.nutrition().dailyAverage().fatG()).isEqualTo(14.6);
        assertThat(summary.supplement().count()).isEqualTo(1);

        // Round-trip through the normalized draft document.
        JsonNode normalized = ProgramDocumentCodec.toJson(json, doc);
        var reparsed = ProgramDocumentCodec.parse(normalized, lookup);
        assertThat(reparsed.issues()).isEmpty();
        assertThat(reparsed.document()).isEqualTo(doc);
    }

    @Test
    void snapshotFreezesResolvedNamesMacrosAndTotals() {
        var doc = ProgramDocumentCodec.parse(json.readTree(FULL), lookup).document();
        var kinds = ProgramDocumentCodec.nonEmptyKinds(doc);
        assertThat(kinds).containsExactly("WORKOUT", "NUTRITION", "SUPPLEMENT");
        var snapshot = ProgramDocumentCodec.snapshot(json, doc, kinds, lookup);

        assertThat(snapshot.get("schema").intValue()).isEqualTo(1);
        assertThat(snapshot.get("kinds").toString()).isEqualTo("[\"WORKOUT\",\"NUTRITION\",\"SUPPLEMENT\"]");

        var exercise = snapshot.get("workout").get("days").get(0).get("exercises").get(0);
        assertThat(exercise.get("exercise").get("name").stringValue()).isEqualTo("Barbell Squat");
        assertThat(exercise.get("exercise").get("name_fa").stringValue()).isEqualTo("اسکوات هالتر");
        assertThat(exercise.has("name")).isFalse();
        var custom = snapshot.get("workout").get("days").get(0).get("exercises").get(1);
        assertThat(custom.get("exercise").isNull()).isTrue();
        assertThat(custom.get("name").stringValue()).isEqualTo("Cable pull-through (custom)");
        assertThat(snapshot.get("workout").get("summary").get("total_sets").intValue()).isEqualTo(7);

        var meal = snapshot.get("nutrition").get("days").get(0).get("meals").get(0);
        var egg = meal.get("items").get(0);
        assertThat(egg.get("food").get("name_fa").stringValue()).isEqualTo("تخم‌مرغ");
        assertThat(egg.get("grams").decimalValue()).isEqualByComparingTo("100");
        assertThat(egg.get("kcal").decimalValue()).isEqualByComparingTo("155.0");
        assertThat(egg.get("protein_g").decimalValue()).isEqualByComparingTo("13.0");
        var chicken = meal.get("items").get(1);
        assertThat(chicken.get("kcal").decimalValue()).isEqualByComparingTo("165.0");
        var customFood = meal.get("items").get(2);
        assertThat(customFood.get("food").isNull()).isTrue();
        assertThat(customFood.get("grams").decimalValue()).isEqualByComparingTo("80");
        assertThat(customFood.get("kcal").isNull()).isTrue();
        assertThat(meal.get("totals").get("kcal").decimalValue()).isEqualByComparingTo("320.0");
        assertThat(meal.get("totals").get("unknown_items").intValue()).isEqualTo(1);
        assertThat(snapshot.get("nutrition").get("days").get(0).get("totals").get("protein_g").decimalValue())
                .isEqualByComparingTo("44.0");
        assertThat(snapshot.get("nutrition").get("summary").get("unknown_items").intValue()).isEqualTo(1);

        var supplement = snapshot.get("supplement").get("items").get(0);
        assertThat(supplement.get("supplement").get("name_fa").stringValue()).isEqualTo("کراتین مونوهیدرات");
        assertThat(supplement.get("dose").decimalValue()).isEqualByComparingTo("5");
        assertThat(snapshot.get("supplement").get("summary").get("count").intValue()).isEqualTo(1);
    }

    @Test
    void gramMacrosScaleByServingGramsAndRoundHalfUp() {
        var food = new FoodRef(30, "برنج", "Rice", "GRAIN", "1 cup", new BigDecimal("158"),
                new BigDecimal("205"), new BigDecimal("4.3"), new BigDecimal("44.5"),
                new BigDecimal("0.4"), new BigDecimal("0.6"));
        var item = new ir.vigoapp.user.dto.plan.DynamicProgram.MealItem(1, 30L, "برنج",
                new BigDecimal("75"), "GRAM", null);
        var macros = ProgramDocumentCodec.macros(item, food);
        // factor = 75 / 158 = 0.474683...; grams = 75.00; kcal = round(0.474683 * 205) = round(97.310) = 97.3
        assertThat(macros.grams()).isEqualByComparingTo("75.00");
        assertThat(macros.kcal()).isEqualByComparingTo("97.3");
        assertThat(macros.proteinG()).isEqualByComparingTo("2.0");
        assertThat(macros.carbG()).isEqualByComparingTo("21.1");
        assertThat(macros.fatG()).isEqualByComparingTo("0.2");
        assertThat(macros.known()).isTrue();
    }

    @Test
    void validationIssuesAddressEveryPath() {
        String invalid = """
                {
                  "weight": 10,
                  "workout": { "days": [
                    { "day_number": 1, "title": "", "exercises": [
                      { "position": 1, "exercise_id": 1, "sets": 0, "reps_min": 12, "reps_max": 10, "rpe": 10.5,
                        "rest_seconds": 900, "weight": 5 },
                      { "position": 2, "name": "Custom", "sets": 3, "rpe": 7.3 },
                      { "position": 2, "name": "Dup", "sets": 3, "duration_seconds": 30, "rest_seconds": 30 } ] },
                    { "day_number": 1, "title": "Rest", "is_rest_day": true, "exercises": [
                      { "name": "Push-up", "sets": 3, "duration_seconds": 30 } ] }
                  ] },
                  "nutrition": { "days": [
                    { "day_number": 1, "title": "Day", "meals": [
                      { "position": 1, "meal_type": "BRUNCH", "title": "Breakfast", "time_hint": "25:00", "items": [
                        { "position": 1, "food_id": 999, "amount": 0, "unit": "CUP" },
                        { "position": 1, "name": "Bread", "amount": 80, "unit": "GRAM" } ] } ] }
                  ] },
                  "supplement": { "items": [
                    { "position": 1, "supplement_id": 5, "dose": 20000, "unit": "GRAM", "timing": "NOON", "frequency": "DAILY" } ] }
                }
                """;
        var parsed = ProgramDocumentCodec.parse(json.readTree(invalid), lookup);
        assertThat(parsed.issues()).contains(
                new Issue("weight", "UNKNOWN_FIELD"),
                new Issue("workout.days[0].title", "REQUIRED"),
                new Issue("workout.days[0].exercises[0].sets", "OUT_OF_RANGE"),
                new Issue("workout.days[0].exercises[0].reps_max", "OUT_OF_RANGE"),
                new Issue("workout.days[0].exercises[0].rpe", "OUT_OF_RANGE"),
                new Issue("workout.days[0].exercises[0].rest_seconds", "OUT_OF_RANGE"),
                new Issue("workout.days[0].exercises[0].weight", "UNKNOWN_FIELD"),
                new Issue("workout.days[0].exercises[1].rpe", "INVALID_FORMAT"),
                new Issue("workout.days[0].exercises[1].duration_seconds", "REQUIRED"),
                new Issue("workout.days[0].exercises[2].position", "DUPLICATE"),
                new Issue("workout.days[1].day_number", "DUPLICATE"),
                new Issue("workout.days[1].exercises", "NOT_ALLOWED"),
                new Issue("nutrition.days[0].meals[0].meal_type", "UNKNOWN_VALUE"),
                new Issue("nutrition.days[0].meals[0].time_hint", "INVALID_FORMAT"),
                new Issue("nutrition.days[0].meals[0].items[0].food_id", "CATALOG_ITEM_NOT_FOUND"),
                new Issue("nutrition.days[0].meals[0].items[0].amount", "OUT_OF_RANGE"),
                new Issue("nutrition.days[0].meals[0].items[0].unit", "UNKNOWN_VALUE"),
                new Issue("nutrition.days[0].meals[0].items[1].position", "DUPLICATE"),
                new Issue("supplement.items[0].dose", "OUT_OF_RANGE"),
                new Issue("supplement.items[0].timing", "UNKNOWN_VALUE"));
    }

    @Test
    void catalogueIdsOfOtherCoachesOrInactiveRowsAreRejected() {
        String content = """
                { "workout": { "days": [ { "day_number": 1, "title": "D1", "exercises": [
                    { "exercise_id": 777, "sets": 3, "reps_min": 10 } ] } ] } }
                """;
        var parsed = ProgramDocumentCodec.parse(json.readTree(content), Lookup.empty());
        assertThat(parsed.issues()).containsExactly(new Issue("workout.days[0].exercises[0].exercise_id", "CATALOG_ITEM_NOT_FOUND"));
    }

    @Test
    void onlyNonEmptyKindsArePublishable() {
        String content = """
                {
                  "workout": { "days": [ { "day_number": 1, "title": "Rest", "is_rest_day": true, "exercises": [] } ] },
                  "nutrition": { "days": [ { "day_number": 1, "title": "Day", "meals": [
                      { "meal_type": "LUNCH", "title": "Lunch", "items": [] } ] } ] },
                  "supplement": { "items": [] }
                }
                """;
        var parsed = ProgramDocumentCodec.parse(json.readTree(content), lookup);
        assertThat(parsed.issues()).isEmpty();
        assertThat(ProgramDocumentCodec.nonEmptyKinds(parsed.document())).isEmpty();
        assertThat(ProgramDocumentCodec.hasContent(parsed.document())).isFalse();
    }

    @Test
    void disallowedSectionIsDetectedOnlyWhenPresentAndNonNull() {
        var allowed = List.of("WORKOUT", "NUTRITION");
        assertThat(ProgramDocumentCodec.disallowedKind(
                json.readTree("{\"workout\":{\"days\":[]},\"supplement\":{\"items\":[]}}"), allowed))
                .isEqualTo("SUPPLEMENT");
        assertThat(ProgramDocumentCodec.disallowedKind(
                json.readTree("{\"workout\":{\"days\":[]},\"supplement\":null}"), allowed)).isNull();
        assertThat(ProgramDocumentCodec.disallowedKind(
                json.readTree("{\"nutrition\":{\"days\":[]}}"), allowed)).isNull();
    }

    @Test
    void emptyOrMissingContentIsAnEmptyDraft() {
        var parsed = ProgramDocumentCodec.parse(null, lookup);
        assertThat(parsed.issues()).isEmpty();
        assertThat(parsed.document().workout()).isNull();
        assertThat(parsed.document().nutrition()).isNull();
        assertThat(parsed.document().supplement()).isNull();
        var nonObject = ProgramDocumentCodec.parse(json.readTree("[]"), lookup);
        assertThat(nonObject.issues()).containsExactly(new Issue("content", "INVALID_VALUE_TYPE"));
    }
}
