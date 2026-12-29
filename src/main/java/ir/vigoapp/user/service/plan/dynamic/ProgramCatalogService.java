package ir.vigoapp.user.service.plan.dynamic;

import ir.vigoapp.user.dto.plan.DynamicProgram.Issue;
import ir.vigoapp.user.repository.ProgramCatalogRepository;
import ir.vigoapp.user.repository.ProgramCatalogRepository.Kind;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Personal catalogue writes. Published programs are immutable snapshots, not live catalogue joins. */
@Service
public class ProgramCatalogService {
    public static final Set<String> EXERCISE_CATEGORIES = Set.of("STRENGTH", "CARDIO", "MOBILITY", "CORE", "FLEXIBILITY", "PLYOMETRIC");
    public static final Set<String> EQUIPMENT_LEVELS = Set.of("NONE", "BASIC", "ADVANCED", "GYM");
    public static final Set<String> FOOD_CATEGORIES = Set.of("PROTEIN", "CARBOHYDRATE", "FAT", "VEGETABLE", "FRUIT",
            "DAIRY", "LEGUME", "GRAIN", "BEVERAGE", "OTHER");
    public static final Set<String> SUPPLEMENT_CATEGORIES = Set.of("PROTEIN", "CREATINE", "VITAMIN", "MINERAL",
            "OMEGA", "AMINO_ACID", "PRE_WORKOUT", "OTHER");
    public static final Set<String> SUPPLEMENT_UNITS = Set.of("GRAM", "MILLIGRAM", "CAPSULE", "TABLET", "SCOOP", "MILLILITER", "DROP");

    private final ProgramCatalogRepository catalog;

    public ProgramCatalogService(ProgramCatalogRepository catalog) {
        this.catalog = catalog;
    }

    @Transactional
    public Object create(Kind kind, long coachId, JsonNode body) {
        var fields = fields(kind, body, true);
        try {
            long id = catalog.insertOwn(kind, coachId, fields);
            return catalog.ownActive(kind, coachId, id).orElseThrow();
        } catch (DuplicateKeyException duplicate) {
            throw ProgramProblem.conflict("CATALOG_NAME_CONFLICT", null);
        }
    }

    @Transactional
    public Object patch(Kind kind, long coachId, long id, JsonNode body) {
        var fields = fields(kind, body, false);
        try {
            if (catalog.patchOwn(kind, coachId, id, fields) != 1) throw notFound();
            return catalog.ownActive(kind, coachId, id).orElseThrow();
        } catch (DuplicateKeyException duplicate) {
            throw ProgramProblem.conflict("CATALOG_NAME_CONFLICT", null);
        }
    }

    @Transactional
    public void delete(Kind kind, long coachId, long id) {
        if (catalog.deactivateOwn(kind, coachId, id) != 1) throw notFound();
    }

    private static ProgramProblem notFound() {
        // Do not reveal existence, ownership or inactive status of an inaccessible row.
        return ProgramProblem.notFound("NOT_FOUND");
    }

    private static Map<String, Object> fields(Kind kind, JsonNode body, boolean create) {
        if (body == null || !body.isObject()) {
            throw ProgramProblem.validation(List.of(new Issue("body", "INVALID_VALUE_TYPE")));
        }
        var input = new Fields(body, create);
        for (String name : body.propertyNames()) {
            if (!kind.fields().contains(name)) input.issue(name, "UNKNOWN_FIELD");
        }
        if (!create && body.isEmpty()) input.issue("body", "REQUIRED");
        switch (kind) {
            case EXERCISE -> {
                input.text("name", 120, true);
                input.text("name_fa", 120, false);
                input.choice("category", EXERCISE_CATEGORIES);
                input.text("muscle_group", 60, false);
                if (create && !body.has("equipment_level")) input.values.put("equipment_level", "NONE");
                else input.choice("equipment_level", EQUIPMENT_LEVELS);
                input.text("description", 600, false);
            }
            case FOOD -> {
                input.text("name_fa", 120, true);
                input.text("name_en", 120, false);
                input.choice("category", FOOD_CATEGORIES);
                input.text("serving_label", 40, true);
                input.decimal("serving_grams", "0.01", "999999.99", 2, true);
                input.decimal("kcal", "0", "999999.9", 1, true);
                input.decimal("protein_g", "0", "99999.9", 1, true);
                input.decimal("carb_g", "0", "99999.9", 1, true);
                input.decimal("fat_g", "0", "99999.9", 1, true);
                input.decimal("fiber_g", "0", "99999.9", 1, false);
            }
            case SUPPLEMENT -> {
                input.text("name_fa", 120, true);
                input.text("name_en", 120, false);
                input.choice("category", SUPPLEMENT_CATEGORIES);
                input.choice("default_unit", SUPPLEMENT_UNITS);
                input.text("default_note", 200, false);
            }
        }
        if (!input.issues.isEmpty()) throw ProgramProblem.validation(input.issues);
        return input.values;
    }

    /** Absent PATCH fields are untouched; explicit null clears only nullable fields. */
    private static final class Fields {
        final JsonNode body;
        final boolean create;
        final Map<String, Object> values = new LinkedHashMap<>();
        final List<Issue> issues = new ArrayList<>();

        Fields(JsonNode body, boolean create) {
            this.body = body;
            this.create = create;
        }

        void issue(String path, String code) { issues.add(new Issue(path, code)); }

        private JsonNode value(String field, boolean required) {
            JsonNode node = body.get(field);
            if (node == null) {
                if (create && required) issue(field, "REQUIRED");
                return null;
            }
            if (node.isNull()) {
                if (required) issue(field, "REQUIRED");
                else values.put(field, null);
                return null;
            }
            return node;
        }

        void text(String field, int max, boolean required) {
            JsonNode node = value(field, required);
            if (node == null) return;
            if (!node.isString()) { issue(field, "INVALID_VALUE_TYPE"); return; }
            String text = node.stringValue();
            // PostgreSQL text cannot contain NUL, and lone surrogates cannot round-trip as UTF-8.
            if (text.codePoints().anyMatch(cp -> cp == 0 || cp >= 0xD800 && cp <= 0xDFFF)) {
                issue(field, "INVALID_FORMAT");
                return;
            }
            text = text.strip();
            if (text.isEmpty()) {
                if (required) issue(field, "REQUIRED");
                else values.put(field, null);
                return;
            }
            if (text.length() > max) { issue(field, "TOO_LONG"); return; }
            values.put(field, text);
        }

        void choice(String field, Set<String> allowed) {
            JsonNode node = value(field, true);
            if (node == null) return;
            if (!node.isString()) { issue(field, "INVALID_VALUE_TYPE"); return; }
            if (!allowed.contains(node.stringValue())) { issue(field, "UNKNOWN_VALUE"); return; }
            values.put(field, node.stringValue());
        }

        void decimal(String field, String min, String max, int scale, boolean required) {
            JsonNode node = value(field, required);
            if (node == null) return;
            if (!node.isNumber()) { issue(field, "INVALID_VALUE_TYPE"); return; }
            BigDecimal number = node.decimalValue();
            if (number.compareTo(new BigDecimal(min)) < 0 || number.compareTo(new BigDecimal(max)) > 0) {
                issue(field, "OUT_OF_RANGE");
                return;
            }
            BigDecimal normalized = number.stripTrailingZeros();
            if (normalized.scale() > scale) { issue(field, "INVALID_FORMAT"); return; }
            // Normalize before binding so even a zero with an extreme JSON exponent is harmless.
            values.put(field, normalized.setScale(scale));
        }
    }
}
