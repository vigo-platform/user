package ir.vigoapp.user.service.plan.dynamic;

import ir.vigoapp.user.dto.plan.DynamicProgram.DailyAverage;
import ir.vigoapp.user.dto.plan.DynamicProgram.DraftDocument;
import ir.vigoapp.user.dto.plan.DynamicProgram.DraftSummary;
import ir.vigoapp.user.dto.plan.DynamicProgram.Issue;
import ir.vigoapp.user.dto.plan.DynamicProgram.Meal;
import ir.vigoapp.user.dto.plan.DynamicProgram.MealItem;
import ir.vigoapp.user.dto.plan.DynamicProgram.NutritionDay;
import ir.vigoapp.user.dto.plan.DynamicProgram.NutritionSection;
import ir.vigoapp.user.dto.plan.DynamicProgram.NutritionSummary;
import ir.vigoapp.user.dto.plan.DynamicProgram.SupplementItem;
import ir.vigoapp.user.dto.plan.DynamicProgram.SupplementSection;
import ir.vigoapp.user.dto.plan.DynamicProgram.SupplementSummary;
import ir.vigoapp.user.dto.plan.DynamicProgram.WorkoutDay;
import ir.vigoapp.user.dto.plan.DynamicProgram.WorkoutExercise;
import ir.vigoapp.user.dto.plan.DynamicProgram.WorkoutSection;
import ir.vigoapp.user.dto.plan.DynamicProgram.WorkoutSummary;
import ir.vigoapp.user.repository.ProgramCatalogRepository.ExerciseRef;
import ir.vigoapp.user.repository.ProgramCatalogRepository.FoodRef;
import ir.vigoapp.user.repository.ProgramCatalogRepository.Lookup;
import ir.vigoapp.user.repository.ProgramCatalogRepository.SupplementRef;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure document codec of the Dynamic Program Builder: validation with path-addressed
 * issues, catalogue resolution, macro arithmetic, draft summary and the immutable
 * published snapshot. No Spring or database access: callers provide catalogue rows.
 */
public final class ProgramDocumentCodec {
    public static final List<String> KIND_ORDER = List.of("WORKOUT", "NUTRITION", "SUPPLEMENT");
    public static final int MAX_SNAPSHOT_BYTES = 262144;
    public static final int MAX_DAYS = 7;
    public static final int MAX_EXERCISES_PER_DAY = 60;
    public static final int MAX_MEALS_PER_DAY = 15;
    public static final int MAX_ITEMS_PER_MEAL = 50;
    public static final int MAX_SUPPLEMENTS = 50;
    private static final Pattern TIME_HINT = Pattern.compile("^([01][0-9]|2[0-3]):[0-5][0-9]$");
    private static final Set<String> MEAL_TYPES = Set.of("BREAKFAST", "LUNCH", "DINNER", "SNACK", "PRE_WORKOUT", "POST_WORKOUT");
    private static final Set<String> FOOD_UNITS = Set.of("SERVING", "GRAM");
    private static final Set<String> SUPPLEMENT_UNITS = Set.of("GRAM", "MILLIGRAM", "CAPSULE", "TABLET", "SCOOP", "MILLILITER", "DROP");
    private static final Set<String> TIMINGS = Set.of("MORNING", "PRE_WORKOUT", "POST_WORKOUT", "WITH_MEAL", "BEFORE_SLEEP", "ANYTIME");
    private static final Set<String> FREQUENCIES = Set.of("DAILY", "TRAINING_DAYS", "REST_DAYS", "WEEKLY", "AS_NEEDED");

    private ProgramDocumentCodec() { }

    public record Parsed(DraftDocument document, List<Issue> issues) {
        public boolean valid() { return issues.isEmpty(); }
    }

    // ------------------------------------------------------------------ validation

    /** First section present (non-null) in the document whose kind the plan does not include. */
    public static String disallowedKind(JsonNode content, Collection<String> allowedKinds) {
        if (content == null || !content.isObject()) return null;
        for (String kind : KIND_ORDER) {
            String section = kind.toLowerCase(Locale.ROOT);
            JsonNode node = content.get(section);
            if (node != null && !node.isNull() && !allowedKinds.contains(kind)) return kind;
        }
        return null;
    }

    public static Parsed parse(JsonNode content, Lookup lookup) {
        var p = new Parser();
        if (content == null || content.isNull()) return new Parsed(new DraftDocument(null, null, null), List.of());
        if (!content.isObject()) {
            p.issue("content", "INVALID_VALUE_TYPE");
            return new Parsed(new DraftDocument(null, null, null), p.issues);
        }
        for (String name : content.propertyNames()) {
            boolean knownSection = false;
            for (String kind : KIND_ORDER) {
                if (kind.toLowerCase(Locale.ROOT).equals(name)) { knownSection = true; break; }
            }
            if (!knownSection) p.issue(name, "UNKNOWN_FIELD");
        }
        WorkoutSection workout = section(content, "workout") ? parseWorkout(content.get("workout"), lookup, p) : null;
        NutritionSection nutrition = section(content, "nutrition") ? parseNutrition(content.get("nutrition"), lookup, p) : null;
        SupplementSection supplement = section(content, "supplement") ? parseSupplement(content.get("supplement"), lookup, p) : null;
        return new Parsed(new DraftDocument(workout, nutrition, supplement), p.issues);
    }

    private static boolean section(JsonNode content, String kind) {
        JsonNode node = content.get(kind);
        return node != null && !node.isNull();
    }

    private static WorkoutSection parseWorkout(JsonNode node, Lookup lookup, Parser p) {
        if (!node.isObject()) { p.issue("workout", "INVALID_VALUE_TYPE"); return null; }
        onlyFields(node, "workout", p, "days");
        List<JsonNode> dayNodes = array(node, "days", "workout", true, MAX_DAYS, p);
        var days = new ArrayList<WorkoutDay>();
        var numbers = new HashSet<Integer>();
        for (int i = 0; i < dayNodes.size(); i++) {
            String path = "workout.days[" + i + "]";
            JsonNode day = dayNodes.get(i);
            if (!day.isObject()) { p.issue(path, "INVALID_VALUE_TYPE"); continue; }
            onlyFields(day, path, p, "day_number", "title", "is_rest_day", "notes", "exercises");
            Integer number = integer(day, "day_number", path, 1, 7, null, true, p);
            if (number != null && !numbers.add(number)) p.issue(path + ".day_number", "DUPLICATE");
            String title = text(day, "title", path, 80, true, p);
            boolean rest = bool(day, "is_rest_day", path, false, p);
            String notes = text(day, "notes", path, 400, false, p);
            List<JsonNode> exerciseNodes = array(day, "exercises", path, false, MAX_EXERCISES_PER_DAY, p);
            if (rest && !exerciseNodes.isEmpty()) p.issue(path + ".exercises", "NOT_ALLOWED");
            var exercises = new ArrayList<WorkoutExercise>();
            var positions = new HashSet<Integer>();
            for (int j = 0; j < exerciseNodes.size(); j++) {
                String exPath = path + ".exercises[" + j + "]";
                JsonNode ex = exerciseNodes.get(j);
                if (!ex.isObject()) { p.issue(exPath, "INVALID_VALUE_TYPE"); continue; }
                WorkoutExercise parsed = parseExercise(ex, exPath, j + 1, positions, lookup, p);
                if (parsed != null) exercises.add(parsed);
            }
            days.add(new WorkoutDay(number == null ? 0 : number, title, rest, notes, exercises));
        }
        return new WorkoutSection(days);
    }

    private static WorkoutExercise parseExercise(JsonNode ex, String path, int index, Set<Integer> positions,
                                                 Lookup lookup, Parser p) {
        onlyFields(ex, path, p, "position", "exercise_id", "name", "sets", "reps_min", "reps_max",
                "duration_seconds", "rest_seconds", "tempo", "rpe", "notes");
        position(ex, path, MAX_EXERCISES_PER_DAY, positions, p);
        Long exerciseId = catalogId(ex, "exercise_id", path, p);
        String customName = text(ex, "name", path, 120, exerciseId == null, p);
        String name = customName;
        if (exerciseId != null) {
            ExerciseRef ref = lookup.exercises().get(exerciseId);
            if (ref == null) p.issue(path + ".exercise_id", "CATALOG_ITEM_NOT_FOUND");
            else name = ref.name();
        }
        Integer sets = integer(ex, "sets", path, 1, 20, null, true, p);
        Integer repsMin = integer(ex, "reps_min", path, 1, 100, null, false, p);
        Integer repsMax = integer(ex, "reps_max", path, 1, 100, null, false, p);
        Integer duration = integer(ex, "duration_seconds", path, 1, 3600, null, false, p);
        int rest = integer(ex, "rest_seconds", path, 0, 600, 60, false, p);
        String tempo = text(ex, "tempo", path, 12, false, p);
        BigDecimal rpe = rpe(ex, path, p);
        String notes = text(ex, "notes", path, 300, false, p);
        if (repsMax != null && repsMin == null) p.issue(path + ".reps_max", "INVALID_COMBINATION");
        if (repsMin != null && repsMax != null && repsMax < repsMin) p.issue(path + ".reps_max", "OUT_OF_RANGE");
        if (repsMin == null && duration == null) p.issue(path + ".duration_seconds", "REQUIRED");
        return new WorkoutExercise(index, exerciseId, name, sets == null ? 0 : sets, repsMin, repsMax,
                duration, rest, tempo, rpe, notes);
    }

    private static BigDecimal rpe(JsonNode parent, String path, Parser p) {
        JsonNode node = parent.get("rpe");
        if (node == null || node.isNull()) return null;
        if (!node.isNumber()) { p.issue(path + ".rpe", "INVALID_VALUE_TYPE"); return null; }
        BigDecimal value = node.decimalValue();
        if (value.compareTo(BigDecimal.ONE) < 0 || value.compareTo(BigDecimal.TEN) > 0) {
            p.issue(path + ".rpe", "OUT_OF_RANGE");
            return null;
        }
        if (value.multiply(BigDecimal.valueOf(2)).stripTrailingZeros().scale() > 0) {
            p.issue(path + ".rpe", "INVALID_FORMAT");
            return null;
        }
        return value.stripTrailingZeros().scale() < 0 ? value.setScale(0) : value.stripTrailingZeros();
    }

    private static NutritionSection parseNutrition(JsonNode node, Lookup lookup, Parser p) {
        if (!node.isObject()) { p.issue("nutrition", "INVALID_VALUE_TYPE"); return null; }
        onlyFields(node, "nutrition", p, "days");
        List<JsonNode> dayNodes = array(node, "days", "nutrition", true, MAX_DAYS, p);
        var days = new ArrayList<NutritionDay>();
        var numbers = new HashSet<Integer>();
        for (int i = 0; i < dayNodes.size(); i++) {
            String path = "nutrition.days[" + i + "]";
            JsonNode day = dayNodes.get(i);
            if (!day.isObject()) { p.issue(path, "INVALID_VALUE_TYPE"); continue; }
            onlyFields(day, path, p, "day_number", "title", "notes", "meals");
            Integer number = integer(day, "day_number", path, 1, 7, null, true, p);
            if (number != null && !numbers.add(number)) p.issue(path + ".day_number", "DUPLICATE");
            String title = text(day, "title", path, 80, true, p);
            String notes = text(day, "notes", path, 400, false, p);
            List<JsonNode> mealNodes = array(day, "meals", path, false, MAX_MEALS_PER_DAY, p);
            var meals = new ArrayList<Meal>();
            var positions = new HashSet<Integer>();
            for (int j = 0; j < mealNodes.size(); j++) {
                String mealPath = path + ".meals[" + j + "]";
                JsonNode meal = mealNodes.get(j);
                if (!meal.isObject()) { p.issue(mealPath, "INVALID_VALUE_TYPE"); continue; }
                Meal parsed = parseMeal(meal, mealPath, j + 1, positions, lookup, p);
                meals.add(parsed);
            }
            days.add(new NutritionDay(number == null ? 0 : number, title, notes, meals));
        }
        return new NutritionSection(days);
    }

    private static Meal parseMeal(JsonNode meal, String path, int index, Set<Integer> positions,
                                  Lookup lookup, Parser p) {
        onlyFields(meal, path, p, "position", "meal_type", "title", "time_hint", "notes", "items");
        position(meal, path, MAX_MEALS_PER_DAY, positions, p);
        String mealType = choice(meal, "meal_type", path, MEAL_TYPES, true, p);
        String title = text(meal, "title", path, 80, true, p);
        String timeHint = timeHint(meal, path, p);
        String notes = text(meal, "notes", path, 400, false, p);
        List<JsonNode> itemNodes = array(meal, "items", path, false, MAX_ITEMS_PER_MEAL, p);
        var items = new ArrayList<MealItem>();
        var itemPositions = new HashSet<Integer>();
        for (int k = 0; k < itemNodes.size(); k++) {
            String itemPath = path + ".items[" + k + "]";
            JsonNode item = itemNodes.get(k);
            if (!item.isObject()) { p.issue(itemPath, "INVALID_VALUE_TYPE"); continue; }
            MealItem parsed = parseMealItem(item, itemPath, k + 1, itemPositions, lookup, p);
            items.add(parsed);
        }
        return new Meal(index, mealType, title, timeHint, notes, items);
    }

    private static MealItem parseMealItem(JsonNode item, String path, int index, Set<Integer> positions,
                                          Lookup lookup, Parser p) {
        onlyFields(item, path, p, "position", "food_id", "name", "amount", "unit", "note");
        position(item, path, MAX_ITEMS_PER_MEAL, positions, p);
        Long foodId = catalogId(item, "food_id", path, p);
        String customName = text(item, "name", path, 120, foodId == null, p);
        String name = customName;
        if (foodId != null) {
            FoodRef ref = lookup.foods().get(foodId);
            if (ref == null) p.issue(path + ".food_id", "CATALOG_ITEM_NOT_FOUND");
            else name = ref.nameFa();
        }
        BigDecimal amount = decimal(item, "amount", path, true, p, 2);
        if (amount != null && (amount.compareTo(new BigDecimal("0.01")) < 0 || amount.compareTo(new BigDecimal("5000")) > 0)) {
            p.issue(path + ".amount", "OUT_OF_RANGE");
            amount = null;
        }
        String unit = choice(item, "unit", path, FOOD_UNITS, true, p);
        String note = text(item, "note", path, 200, false, p);
        return new MealItem(index, foodId, name, amount, unit, note);
    }

    private static SupplementSection parseSupplement(JsonNode node, Lookup lookup, Parser p) {
        if (!node.isObject()) { p.issue("supplement", "INVALID_VALUE_TYPE"); return null; }
        onlyFields(node, "supplement", p, "items");
        List<JsonNode> itemNodes = array(node, "items", "supplement", true, MAX_SUPPLEMENTS, p);
        var items = new ArrayList<SupplementItem>();
        var positions = new HashSet<Integer>();
        for (int i = 0; i < itemNodes.size(); i++) {
            String path = "supplement.items[" + i + "]";
            JsonNode item = itemNodes.get(i);
            if (!item.isObject()) { p.issue(path, "INVALID_VALUE_TYPE"); continue; }
            onlyFields(item, path, p, "position", "supplement_id", "name", "dose", "unit", "timing", "frequency", "notes");
            position(item, path, MAX_SUPPLEMENTS, positions, p);
            Long supplementId = catalogId(item, "supplement_id", path, p);
            String customName = text(item, "name", path, 120, supplementId == null, p);
            String name = customName;
            if (supplementId != null) {
                SupplementRef ref = lookup.supplements().get(supplementId);
                if (ref == null) p.issue(path + ".supplement_id", "CATALOG_ITEM_NOT_FOUND");
                else name = ref.nameFa();
            }
            BigDecimal dose = decimal(item, "dose", path, true, p, 2);
            if (dose != null && (dose.compareTo(new BigDecimal("0.01")) < 0 || dose.compareTo(new BigDecimal("10000")) > 0)) {
                p.issue(path + ".dose", "OUT_OF_RANGE");
                dose = null;
            }
            String unit = choice(item, "unit", path, SUPPLEMENT_UNITS, true, p);
            String timing = choice(item, "timing", path, TIMINGS, true, p);
            String frequency = choice(item, "frequency", path, FREQUENCIES, true, p);
            String notes = text(item, "notes", path, 400, false, p);
            items.add(new SupplementItem(i + 1, supplementId, name, dose, unit, timing, frequency, notes));
        }
        return new SupplementSection(items);
    }

    // ------------------------------------------------------------------ snapshot

    /** Kinds whose draft has publishable content, in the fixed contract order. */
    public static List<String> nonEmptyKinds(DraftDocument draft) {
        var kinds = new ArrayList<String>();
        if (draft == null) return kinds;
        if (draft.workout() != null && draft.workout().days() != null
                && draft.workout().days().stream().anyMatch(day -> day.exercises() != null && !day.exercises().isEmpty())) {
            kinds.add("WORKOUT");
        }
        if (draft.nutrition() != null && draft.nutrition().days() != null
                && draft.nutrition().days().stream().flatMap(day -> day.meals() == null ? java.util.stream.Stream.<Meal>empty() : day.meals().stream())
                        .anyMatch(meal -> meal.items() != null && !meal.items().isEmpty())) {
            kinds.add("NUTRITION");
        }
        if (draft.supplement() != null && draft.supplement().items() != null && !draft.supplement().items().isEmpty()) {
            kinds.add("SUPPLEMENT");
        }
        return kinds;
    }

    /** True when the draft holds any content that could be published. */
    public static boolean hasContent(DraftDocument draft) {
        return !nonEmptyKinds(draft).isEmpty();
    }

    public static ObjectNode snapshot(ObjectMapper json, DraftDocument draft, List<String> kinds, Lookup lookup) {
        ObjectNode root = json.createObjectNode();
        root.put("schema", 1);
        ArrayNode kindsNode = json.createArrayNode();
        kinds.forEach(kindsNode::add);
        root.set("kinds", kindsNode);
        if (kinds.contains("WORKOUT")) root.set("workout", snapshotWorkout(json, draft.workout(), lookup));
        if (kinds.contains("NUTRITION")) root.set("nutrition", snapshotNutrition(json, draft.nutrition(), lookup));
        if (kinds.contains("SUPPLEMENT")) root.set("supplement", snapshotSupplement(json, draft.supplement(), lookup));
        return root;
    }

    private static ObjectNode snapshotWorkout(ObjectMapper json, WorkoutSection workout, Lookup lookup) {
        ObjectNode section = json.createObjectNode();
        ArrayNode days = json.createArrayNode();
        int trainingDays = 0, restDays = 0, totalExercises = 0, totalSets = 0;
        for (WorkoutDay day : workout.days()) {
            ObjectNode dn = json.createObjectNode();
            dn.put("day_number", day.dayNumber());
            dn.put("title", day.title());
            dn.put("is_rest_day", day.restDay());
            nullableText(dn, "notes", day.notes());
            ArrayNode exercises = json.createArrayNode();
            for (WorkoutExercise ex : day.exercises()) {
                ObjectNode en = json.createObjectNode();
                en.put("position", ex.position());
                ExerciseRef ref = ex.exerciseId() == null ? null : lookup.exercises().get(ex.exerciseId());
                if (ref != null) {
                    ObjectNode refNode = json.createObjectNode();
                    refNode.put("id", ref.id());
                    refNode.put("name", ref.name());
                    nullableText(refNode, "name_fa", ref.nameFa());
                    refNode.put("category", ref.category());
                    nullableText(refNode, "muscle_group", ref.muscleGroup());
                    en.set("exercise", refNode);
                } else {
                    en.putNull("exercise");
                    en.put("name", ex.name());
                }
                en.put("sets", ex.sets());
                nullableInt(en, "reps_min", ex.repsMin());
                nullableInt(en, "reps_max", ex.repsMax());
                nullableInt(en, "duration_seconds", ex.durationSeconds());
                en.put("rest_seconds", ex.restSeconds());
                nullableText(en, "tempo", ex.tempo());
                if (ex.rpe() == null) en.putNull("rpe"); else en.put("rpe", ex.rpe());
                nullableText(en, "notes", ex.notes());
                exercises.add(en);
                totalExercises++;
                totalSets += ex.sets();
            }
            dn.set("exercises", exercises);
            days.add(dn);
            if (day.restDay()) restDays++; else trainingDays++;
        }
        section.set("days", days);
        ObjectNode summary = json.createObjectNode();
        summary.put("training_days", trainingDays);
        summary.put("rest_days", restDays);
        summary.put("total_exercises", totalExercises);
        summary.put("total_sets", totalSets);
        section.set("summary", summary);
        return section;
    }

    private static ObjectNode snapshotNutrition(ObjectMapper json, NutritionSection nutrition, Lookup lookup) {
        ObjectNode section = json.createObjectNode();
        ArrayNode days = json.createArrayNode();
        int mealCount = 0, unknown = 0;
        for (NutritionDay day : nutrition.days()) {
            ObjectNode dn = json.createObjectNode();
            dn.put("day_number", day.dayNumber());
            dn.put("title", day.title());
            nullableText(dn, "notes", day.notes());
            ArrayNode meals = json.createArrayNode();
            Totals dayTotals = new Totals();
            for (Meal meal : day.meals()) {
                ObjectNode mn = json.createObjectNode();
                mn.put("position", meal.position());
                mn.put("meal_type", meal.mealType());
                mn.put("title", meal.title());
                nullableText(mn, "time_hint", meal.timeHint());
                nullableText(mn, "notes", meal.notes());
                ArrayNode items = json.createArrayNode();
                Totals mealTotals = new Totals();
                for (MealItem item : meal.items()) {
                    ObjectNode in = json.createObjectNode();
                    in.put("position", item.position());
                    FoodRef food = item.foodId() == null ? null : lookup.foods().get(item.foodId());
                    if (food != null) {
                        ObjectNode fn = json.createObjectNode();
                        fn.put("id", food.id());
                        fn.put("name_fa", food.nameFa());
                        nullableText(fn, "name_en", food.nameEn());
                        fn.put("category", food.category());
                        in.set("food", fn);
                    } else {
                        in.putNull("food");
                        in.put("name", item.name());
                    }
                    in.put("amount", item.amount());
                    in.put("unit", item.unit());
                    Macros macros = macros(item, food);
                    if (macros.grams() == null) in.putNull("grams"); else in.put("grams", macros.grams());
                    if (macros.known()) {
                        in.put("kcal", macros.kcal());
                        in.put("protein_g", macros.proteinG());
                        in.put("carb_g", macros.carbG());
                        in.put("fat_g", macros.fatG());
                        mealTotals.add(macros);
                    } else {
                        in.putNull("kcal");
                        in.putNull("protein_g");
                        in.putNull("carb_g");
                        in.putNull("fat_g");
                        mealTotals.unknown();
                        unknown++;
                    }
                    items.add(in);
                }
                mn.set("items", items);
                mn.set("totals", totalsNode(json, mealTotals));
                meals.add(mn);
                mealCount++;
                dayTotals.add(mealTotals);
            }
            dn.set("meals", meals);
            dn.set("totals", totalsNode(json, dayTotals));
            days.add(dn);
        }
        section.set("days", days);
        ObjectNode summary = json.createObjectNode();
        summary.put("days", nutrition.days().size());
        summary.put("meals", mealCount);
        summary.put("unknown_items", unknown);
        section.set("summary", summary);
        return section;
    }

    private static ObjectNode snapshotSupplement(ObjectMapper json, SupplementSection supplement, Lookup lookup) {
        ObjectNode section = json.createObjectNode();
        ArrayNode items = json.createArrayNode();
        for (SupplementItem item : supplement.items()) {
            ObjectNode in = json.createObjectNode();
            in.put("position", item.position());
            SupplementRef ref = item.supplementId() == null ? null : lookup.supplements().get(item.supplementId());
            if (ref != null) {
                ObjectNode sn = json.createObjectNode();
                sn.put("id", ref.id());
                sn.put("name_fa", ref.nameFa());
                nullableText(sn, "name_en", ref.nameEn());
                sn.put("category", ref.category());
                in.set("supplement", sn);
                in.put("name", ref.nameFa());
            } else {
                in.putNull("supplement");
                in.put("name", item.name());
            }
            in.put("dose", item.dose());
            in.put("unit", item.unit());
            in.put("timing", item.timing());
            in.put("frequency", item.frequency());
            nullableText(in, "notes", item.notes());
            items.add(in);
        }
        section.set("items", items);
        ObjectNode summary = json.createObjectNode();
        summary.put("count", supplement.items().size());
        section.set("summary", summary);
        return section;
    }

    private static ObjectNode totalsNode(ObjectMapper json, Totals totals) {
        ObjectNode node = json.createObjectNode();
        node.put("kcal", totals.kcal);
        node.put("protein_g", totals.proteinG);
        node.put("carb_g", totals.carbG);
        node.put("fat_g", totals.fatG);
        node.put("unknown_items", totals.unknown);
        return node;
    }

    // ------------------------------------------------------------------ macros and summary

    public record Macros(BigDecimal grams, BigDecimal kcal, BigDecimal proteinG, BigDecimal carbG, BigDecimal fatG, boolean known) { }

    /** Macro values of one meal item. Unknown (custom) items have no macro values. */
    public static Macros macros(MealItem item, FoodRef food) {
        if (food == null) {
            BigDecimal grams = "GRAM".equals(item.unit()) && item.amount() != null
                    ? item.amount().setScale(2, RoundingMode.HALF_UP) : null;
            return new Macros(grams, null, null, null, null, false);
        }
        BigDecimal factor = "SERVING".equals(item.unit())
                ? item.amount()
                : item.amount().divide(food.servingGrams(), MathContext.DECIMAL128);
        return new Macros(
                factor.multiply(food.servingGrams()).setScale(2, RoundingMode.HALF_UP),
                round1(factor.multiply(food.kcal())),
                round1(factor.multiply(food.proteinG())),
                round1(factor.multiply(food.carbG())),
                round1(factor.multiply(food.fatG())),
                true);
    }

    private static BigDecimal round1(BigDecimal value) {
        return value.setScale(1, RoundingMode.HALF_UP);
    }

    private static final class Totals {
        BigDecimal kcal = BigDecimal.ZERO, proteinG = BigDecimal.ZERO, carbG = BigDecimal.ZERO, fatG = BigDecimal.ZERO;
        int unknown;

        void add(Macros m) {
            if (!m.known()) { unknown++; return; }
            kcal = kcal.add(m.kcal());
            proteinG = proteinG.add(m.proteinG());
            carbG = carbG.add(m.carbG());
            fatG = fatG.add(m.fatG());
        }

        void add(Totals other) {
            kcal = kcal.add(other.kcal);
            proteinG = proteinG.add(other.proteinG);
            carbG = carbG.add(other.carbG);
            fatG = fatG.add(other.fatG);
            unknown += other.unknown;
        }

        void unknown() { unknown++; }
    }

    public static DraftSummary summary(DraftDocument draft, Lookup lookup) {
        WorkoutSummary workout = null;
        if (draft.workout() != null) {
            int training = 0, rest = 0, exercises = 0, sets = 0;
            for (WorkoutDay day : draft.workout().days()) {
                if (day.restDay()) rest++; else training++;
                exercises += day.exercises().size();
                for (WorkoutExercise ex : day.exercises()) sets += ex.sets();
            }
            workout = new WorkoutSummary(training, rest, exercises, sets);
        }
        NutritionSummary nutrition = null;
        if (draft.nutrition() != null) {
            int daysCount = draft.nutrition().days().size(), meals = 0, unknown = 0;
            BigDecimal kcal = BigDecimal.ZERO, protein = BigDecimal.ZERO, carb = BigDecimal.ZERO, fat = BigDecimal.ZERO;
            for (NutritionDay day : draft.nutrition().days()) {
                Totals dayTotals = new Totals();
                for (Meal meal : day.meals()) {
                    meals++;
                    for (MealItem item : meal.items()) {
                        FoodRef food = item.foodId() == null ? null : lookup.foods().get(item.foodId());
                        Macros macros = macros(item, food);
                        dayTotals.add(macros);
                        if (!macros.known()) unknown++;
                    }
                }
                kcal = kcal.add(dayTotals.kcal);
                protein = protein.add(dayTotals.proteinG);
                carb = carb.add(dayTotals.carbG);
                fat = fat.add(dayTotals.fatG);
            }
            DailyAverage average = daysCount == 0 ? new DailyAverage(0, 0, 0, 0)
                    : new DailyAverage(average(kcal, daysCount), average(protein, daysCount),
                    average(carb, daysCount), average(fat, daysCount));
            nutrition = new NutritionSummary(daysCount, meals, unknown, average);
        }
        SupplementSummary supplement = null;
        if (draft.supplement() != null) supplement = new SupplementSummary(draft.supplement().items().size());
        return new DraftSummary(workout, nutrition, supplement);
    }

    private static double average(BigDecimal total, int days) {
        return total.divide(BigDecimal.valueOf(days), 1, RoundingMode.HALF_UP).doubleValue();
    }

    // ------------------------------------------------------------------ JSON helpers

    private static final class Parser {
        private final List<Issue> issues = new ArrayList<>();
        void issue(String path, String code) { issues.add(new Issue(path, code)); }
    }

    private static void onlyFields(JsonNode node, String path, Parser p, String... allowed) {
        Set<String> ok = Set.of(allowed);
        for (String name : node.propertyNames()) {
            if (!ok.contains(name)) p.issue(path.isEmpty() ? name : path + "." + name, "UNKNOWN_FIELD");
        }
    }

    private static List<JsonNode> array(JsonNode parent, String field, String path, boolean required, int max, Parser p) {
        JsonNode node = parent.get(field);
        if (node == null || node.isNull()) {
            if (required) p.issue(path + "." + field, "REQUIRED");
            return List.of();
        }
        if (!node.isArray()) { p.issue(path + "." + field, "INVALID_VALUE_TYPE"); return List.of(); }
        if (node.size() > max) p.issue(path + "." + field, "TOO_MANY");
        var list = new ArrayList<JsonNode>(node.size());
        for (JsonNode child : node.values()) list.add(child);
        return list;
    }

    private static Integer integer(JsonNode parent, String field, String path, int min, int max, Integer dflt,
                                   boolean required, Parser p) {
        JsonNode node = parent.get(field);
        if (node == null || node.isNull()) {
            if (required) p.issue(path + "." + field, "REQUIRED");
            return dflt;
        }
        if (!node.isIntegralNumber() || !node.canConvertToInt()) { p.issue(path + "." + field, "INVALID_VALUE_TYPE"); return dflt; }
        int value = node.intValue();
        if (value < min || value > max) { p.issue(path + "." + field, "OUT_OF_RANGE"); return dflt; }
        return value;
    }

    private static BigDecimal decimal(JsonNode parent, String field, String path, boolean required, Parser p, int scale) {
        JsonNode node = parent.get(field);
        if (node == null || node.isNull()) {
            if (required) p.issue(path + "." + field, "REQUIRED");
            return null;
        }
        if (!node.isNumber()) { p.issue(path + "." + field, "INVALID_VALUE_TYPE"); return null; }
        BigDecimal value = node.decimalValue();
        if (value.stripTrailingZeros().scale() > scale) { p.issue(path + "." + field, "INVALID_FORMAT"); return null; }
        return value;
    }

    private static Long catalogId(JsonNode parent, String field, String path, Parser p) {
        JsonNode node = parent.get(field);
        if (node == null || node.isNull()) return null;
        if (!node.isIntegralNumber() || !node.canConvertToLong()) { p.issue(path + "." + field, "INVALID_VALUE_TYPE"); return null; }
        long value = node.longValue();
        if (value <= 0) { p.issue(path + "." + field, "OUT_OF_RANGE"); return null; }
        return value;
    }

    private static void position(JsonNode node, String path, int max, Set<Integer> seen, Parser p) {
        JsonNode value = node.get("position");
        if (value == null || value.isNull()) return;
        if (!value.isIntegralNumber() || !value.canConvertToInt()) { p.issue(path + ".position", "INVALID_VALUE_TYPE"); return; }
        int position = value.intValue();
        if (position < 1 || position > max) { p.issue(path + ".position", "OUT_OF_RANGE"); return; }
        if (!seen.add(position)) p.issue(path + ".position", "DUPLICATE");
    }

    private static String text(JsonNode parent, String field, String path, int max, boolean required, Parser p) {
        JsonNode node = parent.get(field);
        if (node == null || node.isNull()) {
            if (required) p.issue(path + "." + field, "REQUIRED");
            return null;
        }
        if (!node.isString()) { p.issue(path + "." + field, "INVALID_VALUE_TYPE"); return null; }
        String value = node.stringValue().trim();
        if (value.isEmpty()) {
            if (required) p.issue(path + "." + field, "REQUIRED");
            return null;
        }
        if (value.length() > max) { p.issue(path + "." + field, "TOO_LONG"); return null; }
        return value;
    }

    private static String choice(JsonNode parent, String field, String path, Set<String> allowed, boolean required, Parser p) {
        JsonNode node = parent.get(field);
        if (node == null || node.isNull()) {
            if (required) p.issue(path + "." + field, "REQUIRED");
            return null;
        }
        if (!node.isString()) { p.issue(path + "." + field, "INVALID_VALUE_TYPE"); return null; }
        String value = node.stringValue();
        if (!allowed.contains(value)) { p.issue(path + "." + field, "UNKNOWN_VALUE"); return null; }
        return value;
    }

    private static boolean bool(JsonNode parent, String field, String path, boolean dflt, Parser p) {
        JsonNode node = parent.get(field);
        if (node == null || node.isNull()) return dflt;
        if (!node.isBoolean()) { p.issue(path + "." + field, "INVALID_VALUE_TYPE"); return dflt; }
        return node.booleanValue();
    }

    private static String timeHint(JsonNode parent, String path, Parser p) {
        JsonNode node = parent.get("time_hint");
        if (node == null || node.isNull()) return null;
        if (!node.isString()) { p.issue(path + ".time_hint", "INVALID_VALUE_TYPE"); return null; }
        String value = node.stringValue().trim();
        if (value.isEmpty()) return null;
        if (!TIME_HINT.matcher(value).matches()) { p.issue(path + ".time_hint", "INVALID_FORMAT"); return null; }
        return value;
    }

    private static void nullableText(ObjectNode node, String field, String value) {
        if (value == null) node.putNull(field); else node.put(field, value);
    }

    private static void nullableInt(ObjectNode node, String field, Integer value) {
        if (value == null) node.putNull(field); else node.put(field, value.intValue());
    }

    // ------------------------------------------------------------------ document → JSON (draft response)

    public static ObjectNode toJson(ObjectMapper json, DraftDocument draft) {
        ObjectNode root = json.createObjectNode();
        if (draft.workout() == null) root.putNull("workout");
        else {
            ObjectNode section = json.createObjectNode();
            ArrayNode days = json.createArrayNode();
            for (WorkoutDay day : draft.workout().days()) {
                ObjectNode dn = json.createObjectNode();
                dn.put("day_number", day.dayNumber());
                dn.put("title", day.title());
                dn.put("is_rest_day", day.restDay());
                nullableText(dn, "notes", day.notes());
                ArrayNode exercises = json.createArrayNode();
                for (WorkoutExercise ex : day.exercises()) {
                    ObjectNode en = json.createObjectNode();
                    en.put("position", ex.position());
                    if (ex.exerciseId() == null) en.putNull("exercise_id"); else en.put("exercise_id", ex.exerciseId());
                    en.put("name", ex.name());
                    en.put("sets", ex.sets());
                    nullableInt(en, "reps_min", ex.repsMin());
                    nullableInt(en, "reps_max", ex.repsMax());
                    nullableInt(en, "duration_seconds", ex.durationSeconds());
                    en.put("rest_seconds", ex.restSeconds());
                    nullableText(en, "tempo", ex.tempo());
                    if (ex.rpe() == null) en.putNull("rpe"); else en.put("rpe", ex.rpe());
                    nullableText(en, "notes", ex.notes());
                    exercises.add(en);
                }
                dn.set("exercises", exercises);
                days.add(dn);
            }
            section.set("days", days);
            root.set("workout", section);
        }
        if (draft.nutrition() == null) root.putNull("nutrition");
        else {
            ObjectNode section = json.createObjectNode();
            ArrayNode days = json.createArrayNode();
            for (NutritionDay day : draft.nutrition().days()) {
                ObjectNode dn = json.createObjectNode();
                dn.put("day_number", day.dayNumber());
                dn.put("title", day.title());
                nullableText(dn, "notes", day.notes());
                ArrayNode meals = json.createArrayNode();
                for (Meal meal : day.meals()) {
                    ObjectNode mn = json.createObjectNode();
                    mn.put("position", meal.position());
                    mn.put("meal_type", meal.mealType());
                    mn.put("title", meal.title());
                    nullableText(mn, "time_hint", meal.timeHint());
                    nullableText(mn, "notes", meal.notes());
                    ArrayNode items = json.createArrayNode();
                    for (MealItem item : meal.items()) {
                        ObjectNode in = json.createObjectNode();
                        in.put("position", item.position());
                        if (item.foodId() == null) in.putNull("food_id"); else in.put("food_id", item.foodId());
                        in.put("name", item.name());
                        if (item.amount() == null) in.putNull("amount"); else in.put("amount", item.amount());
                        nullableText(in, "unit", item.unit());
                        nullableText(in, "note", item.note());
                        items.add(in);
                    }
                    mn.set("items", items);
                    meals.add(mn);
                }
                dn.set("meals", meals);
                days.add(dn);
            }
            section.set("days", days);
            root.set("nutrition", section);
        }
        if (draft.supplement() == null) root.putNull("supplement");
        else {
            ObjectNode section = json.createObjectNode();
            ArrayNode items = json.createArrayNode();
            for (SupplementItem item : draft.supplement().items()) {
                ObjectNode in = json.createObjectNode();
                in.put("position", item.position());
                if (item.supplementId() == null) in.putNull("supplement_id"); else in.put("supplement_id", item.supplementId());
                in.put("name", item.name());
                if (item.dose() == null) in.putNull("dose"); else in.put("dose", item.dose());
                nullableText(in, "unit", item.unit());
                nullableText(in, "timing", item.timing());
                nullableText(in, "frequency", item.frequency());
                nullableText(in, "notes", item.notes());
                items.add(in);
            }
            section.set("items", items);
            root.set("supplement", section);
        }
        return root;
    }

    /** Collects every referenced catalogue id of a validated document. */
    public record References(Set<Long> exercises, Set<Long> foods, Set<Long> supplements) { }

    public static References references(JsonNode content) {
        var exercises = new HashSet<Long>();
        var foods = new HashSet<Long>();
        var supplements = new HashSet<Long>();
        if (content == null || !content.isObject()) return new References(exercises, foods, supplements);
        JsonNode workout = content.get("workout");
        if (workout != null && workout.isObject() && workout.get("days") != null && workout.get("days").isArray()) {
            for (JsonNode day : workout.get("days").values()) {
                JsonNode list = day.get("exercises");
                if (list == null || !list.isArray()) continue;
                for (JsonNode ex : list.values()) {
                    JsonNode id = ex.get("exercise_id");
                    if (id != null && id.isIntegralNumber() && id.canConvertToLong() && id.longValue() > 0) exercises.add(id.longValue());
                }
            }
        }
        JsonNode nutrition = content.get("nutrition");
        if (nutrition != null && nutrition.isObject() && nutrition.get("days") != null && nutrition.get("days").isArray()) {
            for (JsonNode day : nutrition.get("days").values()) {
                JsonNode meals = day.get("meals");
                if (meals == null || !meals.isArray()) continue;
                for (JsonNode meal : meals.values()) {
                    JsonNode items = meal.get("items");
                    if (items == null || !items.isArray()) continue;
                    for (JsonNode item : items.values()) {
                        JsonNode id = item.get("food_id");
                        if (id != null && id.isIntegralNumber() && id.canConvertToLong() && id.longValue() > 0) foods.add(id.longValue());
                    }
                }
            }
        }
        JsonNode supplement = content.get("supplement");
        if (supplement != null && supplement.isObject() && supplement.get("items") != null && supplement.get("items").isArray()) {
            for (JsonNode item : supplement.get("items").values()) {
                JsonNode id = item.get("supplement_id");
                if (id != null && id.isIntegralNumber() && id.canConvertToLong() && id.longValue() > 0) supplements.add(id.longValue());
            }
        }
        return new References(exercises, foods, supplements);
    }

    public static References references(DraftDocument draft) {
        var exercises = new HashSet<Long>();
        var foods = new HashSet<Long>();
        var supplements = new HashSet<Long>();
        if (draft == null) return new References(exercises, foods, supplements);
        if (draft.workout() != null) for (WorkoutDay day : draft.workout().days())
            for (WorkoutExercise ex : day.exercises()) if (ex.exerciseId() != null) exercises.add(ex.exerciseId());
        if (draft.nutrition() != null) for (NutritionDay day : draft.nutrition().days())
            for (Meal meal : day.meals()) for (MealItem item : meal.items())
                if (item.foodId() != null) foods.add(item.foodId());
        if (draft.supplement() != null) for (SupplementItem item : draft.supplement().items())
            if (item.supplementId() != null) supplements.add(item.supplementId());
        return new References(exercises, foods, supplements);
    }
}
