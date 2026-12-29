package ir.vigoapp.user.repository;

import ir.vigoapp.user.dto.Views;
import ir.vigoapp.user.dto.plan.DynamicProgram.ExerciseItem;
import ir.vigoapp.user.dto.plan.DynamicProgram.FoodItem;
import ir.vigoapp.user.dto.plan.DynamicProgram.SupplementItemView;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * GLOBAL catalogue rows plus COACH-owned rows of the calling coach.
 * A coach never sees or references another coach's custom items.
 */
@Repository
public class ProgramCatalogRepository {
    private static final String VISIBLE = "is_active = true AND (scope = 'GLOBAL' OR (scope = 'COACH' AND coach_id = ?))";

    private static final String OWN_ACTIVE = "scope = 'COACH' AND coach_id = ? AND id = ? AND is_active = true";

    private static final RowMapper<ExerciseItem> EXERCISE_ROW = (rs, i) ->
            new ExerciseItem(rs.getLong("id"), rs.getString("scope"), owner(rs.getString("scope")),
                    rs.getString("name"), rs.getString("name_fa"), rs.getString("category"),
                    rs.getString("muscle_group"), rs.getString("equipment_level"), rs.getString("description"));
    private static final RowMapper<FoodItem> FOOD_ROW = (rs, i) ->
            new FoodItem(rs.getLong("id"), rs.getString("scope"), owner(rs.getString("scope")),
                    rs.getString("name_fa"), rs.getString("name_en"), rs.getString("category"),
                    rs.getString("serving_label"), rs.getBigDecimal("serving_grams"), rs.getBigDecimal("kcal"),
                    rs.getBigDecimal("protein_g"), rs.getBigDecimal("carb_g"), rs.getBigDecimal("fat_g"),
                    rs.getBigDecimal("fiber_g"));
    private static final RowMapper<SupplementItemView> SUPPLEMENT_ROW = (rs, i) ->
            new SupplementItemView(rs.getLong("id"), rs.getString("scope"), owner(rs.getString("scope")),
                    rs.getString("name_fa"), rs.getString("name_en"), rs.getString("category"),
                    rs.getString("default_unit"), rs.getString("default_note"));

    // Only these server-defined identifiers may enter the mutation SQL.
    public enum Kind {
        EXERCISE("exercise_catalog", EXERCISE_ROW, "name", "name_fa", "category", "muscle_group",
                "equipment_level", "description"),
        FOOD("food_catalog", FOOD_ROW, "name_fa", "name_en", "category", "serving_label", "serving_grams",
                "kcal", "protein_g", "carb_g", "fat_g", "fiber_g"),
        SUPPLEMENT("supplement_catalog", SUPPLEMENT_ROW, "name_fa", "name_en", "category", "default_unit",
                "default_note");

        private final String table;
        private final RowMapper<?> mapper;
        private final Set<String> columns;

        Kind(String table, RowMapper<?> mapper, String... columns) {
            this.table = table;
            this.mapper = mapper;
            this.columns = Set.of(columns);
        }

        public Set<String> fields() { return columns; }
    }

    private final JdbcTemplate db;

    public ProgramCatalogRepository(JdbcTemplate db) {
        this.db = db;
    }

    public record ExerciseRef(long id, String name, String nameFa, String category, String muscleGroup,
                              String equipmentLevel, String description) { }

    public record FoodRef(long id, String nameFa, String nameEn, String category, String servingLabel,
                          BigDecimal servingGrams, BigDecimal kcal, BigDecimal proteinG, BigDecimal carbG,
                          BigDecimal fatG, BigDecimal fiberG) { }

    public record SupplementRef(long id, String nameFa, String nameEn, String category,
                                String defaultUnit, String defaultNote) { }

    public record Lookup(Map<Long, ExerciseRef> exercises, Map<Long, FoodRef> foods,
                         Map<Long, SupplementRef> supplements) {
        public static Lookup empty() { return new Lookup(Map.of(), Map.of(), Map.of()); }
    }

    public Lookup lookup(Collection<Long> exerciseIds, Collection<Long> foodIds, Collection<Long> supplementIds, long coachId) {
        return new Lookup(exercises(exerciseIds, coachId), foods(foodIds, coachId), supplements(supplementIds, coachId));
    }

    public Map<Long, ExerciseRef> exercises(Collection<Long> ids, long coachId) {
        var out = new LinkedHashMap<Long, ExerciseRef>();
        for (var row : byIds("exercise_catalog",
                "id, name, name_fa, category, muscle_group, equipment_level, description", ids, coachId,
                (rs, i) -> new ExerciseRef(rs.getLong("id"), rs.getString("name"), rs.getString("name_fa"),
                        rs.getString("category"), rs.getString("muscle_group"), rs.getString("equipment_level"),
                        rs.getString("description")))) {
            out.put(row.id(), row);
        }
        return out;
    }

    public Map<Long, FoodRef> foods(Collection<Long> ids, long coachId) {
        var out = new LinkedHashMap<Long, FoodRef>();
        for (var row : byIds("food_catalog",
                "id, name_fa, name_en, category, serving_label, serving_grams, kcal, protein_g, carb_g, fat_g, fiber_g",
                ids, coachId, (rs, i) -> new FoodRef(rs.getLong("id"), rs.getString("name_fa"), rs.getString("name_en"),
                        rs.getString("category"), rs.getString("serving_label"), rs.getBigDecimal("serving_grams"),
                        rs.getBigDecimal("kcal"), rs.getBigDecimal("protein_g"), rs.getBigDecimal("carb_g"),
                        rs.getBigDecimal("fat_g"), rs.getBigDecimal("fiber_g")))) {
            out.put(row.id(), row);
        }
        return out;
    }

    public Map<Long, SupplementRef> supplements(Collection<Long> ids, long coachId) {
        var out = new LinkedHashMap<Long, SupplementRef>();
        for (var row : byIds("supplement_catalog",
                "id, name_fa, name_en, category, default_unit, default_note", ids, coachId,
                (rs, i) -> new SupplementRef(rs.getLong("id"), rs.getString("name_fa"), rs.getString("name_en"),
                        rs.getString("category"), rs.getString("default_unit"), rs.getString("default_note")))) {
            out.put(row.id(), row);
        }
        return out;
    }

    private <T> List<T> byIds(String table, String columns, Collection<Long> ids, long coachId,
                              org.springframework.jdbc.core.RowMapper<T> mapper) {
        if (ids == null || ids.isEmpty()) return List.of();
        var unique = ids.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (unique.isEmpty()) return List.of();
        String placeholders = String.join(",", java.util.Collections.nCopies(unique.size(), "?"));
        var args = new ArrayList<Object>();
        args.add(coachId);
        args.addAll(unique);
        return db.query("SELECT " + columns + " FROM " + table + " WHERE " + VISIBLE
                + " AND id IN (" + placeholders + ")", mapper, args.toArray());
    }

    public Views.Paged<ExerciseItem> searchExercises(long coachId, String q, String category, String equipmentLevel,
                                                     int page, int size) {
        var where = new StringBuilder(VISIBLE);
        var args = new ArrayList<Object>();
        args.add(coachId);
        if (q != null) {
            where.append(" AND (lower(name) LIKE ? OR lower(coalesce(name_fa,'')) LIKE ?)");
            String like = "%" + q.toLowerCase(java.util.Locale.ROOT) + "%";
            args.add(like);
            args.add(like);
        }
        if (category != null) {
            where.append(" AND category = ?");
            args.add(category);
        }
        if (equipmentLevel != null) {
            where.append(" AND equipment_level = ?");
            args.add(equipmentLevel);
        }
        long total = count("exercise_catalog", where.toString(), args);
        var pageArgs = new ArrayList<>(args);
        pageArgs.add(size);
        pageArgs.add((long) page * size);
        var rows = db.query("SELECT id, scope, name, name_fa, category, muscle_group, equipment_level, description"
                        + " FROM exercise_catalog WHERE " + where
                        + " ORDER BY CASE scope WHEN 'GLOBAL' THEN 0 ELSE 1 END, lower(name), id LIMIT ? OFFSET ?",
                EXERCISE_ROW,
                pageArgs.toArray());
        return new Views.Paged<>(page, size, total, pages(total, size), rows);
    }

    public Views.Paged<FoodItem> searchFoods(long coachId, String q, String category, int page, int size) {
        var where = new StringBuilder(VISIBLE);
        var args = new ArrayList<Object>();
        args.add(coachId);
        if (q != null) {
            where.append(" AND (lower(name_fa) LIKE ? OR lower(coalesce(name_en,'')) LIKE ?)");
            String like = "%" + q.toLowerCase(java.util.Locale.ROOT) + "%";
            args.add(like);
            args.add(like);
        }
        if (category != null) {
            where.append(" AND category = ?");
            args.add(category);
        }
        long total = count("food_catalog", where.toString(), args);
        var pageArgs = new ArrayList<>(args);
        pageArgs.add(size);
        pageArgs.add((long) page * size);
        var rows = db.query("SELECT id, scope, name_fa, name_en, category, serving_label, serving_grams, kcal,"
                        + " protein_g, carb_g, fat_g, fiber_g FROM food_catalog WHERE " + where
                        + " ORDER BY CASE scope WHEN 'GLOBAL' THEN 0 ELSE 1 END, lower(name_fa), id LIMIT ? OFFSET ?",
                FOOD_ROW,
                pageArgs.toArray());
        return new Views.Paged<>(page, size, total, pages(total, size), rows);
    }

    public Views.Paged<SupplementItemView> searchSupplements(long coachId, String q, String category, int page, int size) {
        var where = new StringBuilder(VISIBLE);
        var args = new ArrayList<Object>();
        args.add(coachId);
        if (q != null) {
            where.append(" AND (lower(name_fa) LIKE ? OR lower(coalesce(name_en,'')) LIKE ?)");
            String like = "%" + q.toLowerCase(java.util.Locale.ROOT) + "%";
            args.add(like);
            args.add(like);
        }
        if (category != null) {
            where.append(" AND category = ?");
            args.add(category);
        }
        long total = count("supplement_catalog", where.toString(), args);
        var pageArgs = new ArrayList<>(args);
        pageArgs.add(size);
        pageArgs.add((long) page * size);
        var rows = db.query("SELECT id, scope, name_fa, name_en, category, default_unit, default_note"
                        + " FROM supplement_catalog WHERE " + where
                        + " ORDER BY CASE scope WHEN 'GLOBAL' THEN 0 ELSE 1 END, lower(name_fa), id LIMIT ? OFFSET ?",
                SUPPLEMENT_ROW,
                pageArgs.toArray());
        return new Views.Paged<>(page, size, total, pages(total, size), rows);
    }

    /** Creation always assigns ownership from the authenticated actor, never the body. */
    public long insertOwn(Kind kind, long coachId, Map<String, Object> fields) {
        checkFields(kind, fields);
        String sql = "INSERT INTO " + kind.table + " (scope, coach_id, "
                + String.join(", ", fields.keySet()) + ") VALUES ('COACH', ?, "
                + String.join(", ", java.util.Collections.nCopies(fields.size(), "?")) + ")";
        var key = new GeneratedKeyHolder();
        db.update(connection -> {
            var statement = connection.prepareStatement(sql, new String[]{"id"});
            statement.setLong(1, coachId);
            int index = 2;
            for (Object value : fields.values()) statement.setObject(index++, value);
            return statement;
        }, key);
        return java.util.Objects.requireNonNull(key.getKey()).longValue();
    }

    /** Single owner-scoped UPDATE; PATCH changes only supplied columns, even under concurrency. */
    public int patchOwn(Kind kind, long coachId, long id, Map<String, Object> fields) {
        checkFields(kind, fields);
        String assignments = String.join(", ", fields.keySet().stream().map(field -> field + " = ?").toList());
        var args = new ArrayList<>(fields.values());
        args.add(coachId);
        args.add(id);
        return db.update("UPDATE " + kind.table + " SET " + assignments
                + ", updated_at = CURRENT_TIMESTAMP WHERE " + OWN_ACTIVE, args.toArray());
    }

    public int deactivateOwn(Kind kind, long coachId, long id) {
        return db.update("UPDATE " + kind.table
                + " SET is_active = false, updated_at = CURRENT_TIMESTAMP WHERE " + OWN_ACTIVE, coachId, id);
    }

    public Optional<?> ownActive(Kind kind, long coachId, long id) {
        return db.query("SELECT id, scope, " + String.join(", ", kind.columns)
                + " FROM " + kind.table + " WHERE " + OWN_ACTIVE, kind.mapper, coachId, id)
                .stream().findFirst();
    }

    private static void checkFields(Kind kind, Map<String, Object> fields) {
        if (fields.isEmpty() || !kind.columns.containsAll(fields.keySet())) {
            throw new IllegalArgumentException("Invalid catalogue mutation fields");
        }
    }

    private long count(String table, String where, List<Object> args) {
        Long total = db.queryForObject("SELECT count(*) FROM " + table + " WHERE " + where, Long.class, args.toArray());
        return total == null ? 0 : total;
    }

    private static int pages(long total, int size) {
        return total == 0 ? 0 : (int) ((total + size - 1) / size);
    }

    private static String owner(String scope) {
        return "GLOBAL".equals(scope) ? "GLOBAL" : "OWN";
    }

    @SuppressWarnings("unused")
    private static BigDecimal decimal(ResultSet rs, String column) throws SQLException {
        return rs.getBigDecimal(column);
    }
}
