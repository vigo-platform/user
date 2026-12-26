package ir.vigoapp.user.api.plan;

import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.dto.Views;
import ir.vigoapp.user.dto.plan.DynamicProgram.ExerciseItem;
import ir.vigoapp.user.dto.plan.DynamicProgram.FoodItem;
import ir.vigoapp.user.dto.plan.DynamicProgram.Issue;
import ir.vigoapp.user.dto.plan.DynamicProgram.SupplementItemView;
import ir.vigoapp.user.repository.ProgramCatalogRepository;
import ir.vigoapp.user.service.plan.dynamic.ProgramProblem;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Read-only catalogue for the builder: GLOBAL rows plus the calling coach's own items. */
@RestController
@RequestMapping("/api/v1/program-catalog")
@ConditionalOnProperty(name = "app.dynamic-program.enabled", havingValue = "true")
public class ProgramCatalogController {
    public static final String BASE = "/api/v1/program-catalog";
    private static final Set<String> EXERCISE_CATEGORIES = Set.of("STRENGTH", "CARDIO", "MOBILITY", "CORE", "FLEXIBILITY", "PLYOMETRIC");
    private static final Set<String> EQUIPMENT_LEVELS = Set.of("NONE", "BASIC", "ADVANCED", "GYM");
    private static final Set<String> FOOD_CATEGORIES = Set.of("PROTEIN", "CARBOHYDRATE", "FAT", "VEGETABLE", "FRUIT",
            "DAIRY", "LEGUME", "GRAIN", "BEVERAGE", "OTHER");
    private static final Set<String> SUPPLEMENT_CATEGORIES = Set.of("PROTEIN", "CREATINE", "VITAMIN", "MINERAL",
            "OMEGA", "AMINO_ACID", "PRE_WORKOUT", "OTHER");
    private static final int MAX_QUERY_LENGTH = 120;
    private static final int MAX_PAGE_SIZE = 100;

    private final ProgramCatalogRepository catalog;

    public ProgramCatalogController(ProgramCatalogRepository catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/exercises")
    public ResponseEntity<Envelope<Views.Paged<ExerciseItem>>> exercises(Authentication auth,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String category,
            @RequestParam(name = "equipment_level", required = false) String equipmentLevel,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        var issues = new ArrayList<Issue>();
        String query = query(q, issues);
        choice(category, EXERCISE_CATEGORIES, "category", issues);
        choice(equipmentLevel, EQUIPMENT_LEVELS, "equipment_level", issues);
        paging(page, size, issues);
        fail(issues);
        return ok(catalog.searchExercises(actor(auth), query, category, equipmentLevel, page, size));
    }

    @GetMapping("/foods")
    public ResponseEntity<Envelope<Views.Paged<FoodItem>>> foods(Authentication auth,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String category,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        var issues = new ArrayList<Issue>();
        String query = query(q, issues);
        choice(category, FOOD_CATEGORIES, "category", issues);
        paging(page, size, issues);
        fail(issues);
        return ok(catalog.searchFoods(actor(auth), query, category, page, size));
    }

    @GetMapping("/supplements")
    public ResponseEntity<Envelope<Views.Paged<SupplementItemView>>> supplements(Authentication auth,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String category,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        var issues = new ArrayList<Issue>();
        String query = query(q, issues);
        choice(category, SUPPLEMENT_CATEGORIES, "category", issues);
        paging(page, size, issues);
        fail(issues);
        return ok(catalog.searchSupplements(actor(auth), query, category, page, size));
    }

    private static void paging(int page, int size, List<Issue> issues) {
        if (page < 0) issues.add(new Issue("page", "OUT_OF_RANGE"));
        if (size < 1 || size > MAX_PAGE_SIZE) issues.add(new Issue("size", "OUT_OF_RANGE"));
    }

    private static String query(String q, List<Issue> issues) {
        if (q == null) return null;
        String trimmed = q.trim();
        if (trimmed.isEmpty()) return null;
        if (trimmed.length() > MAX_QUERY_LENGTH) {
            issues.add(new Issue("q", "TOO_LONG"));
            return null;
        }
        return trimmed;
    }

    private static void choice(String value, Set<String> allowed, String field, List<Issue> issues) {
        if (value == null) return;
        if (!allowed.contains(value)) issues.add(new Issue(field, "UNKNOWN_VALUE"));
    }

    private static void fail(List<Issue> issues) {
        if (!issues.isEmpty()) throw ProgramProblem.validation(issues);
    }

    private static <T> ResponseEntity<Envelope<T>> ok(T data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Envelope.ok(data));
    }

    private static long actor(Authentication authentication) {
        return Long.parseLong(authentication.getName());
    }

    @ExceptionHandler(ProgramProblem.class)
    ResponseEntity<Envelope<Object>> problem(ProgramProblem problem) {
        Object data = "VALIDATION_FAILED".equals(problem.code) ? Map.of("issues", problem.issues) : problem.data;
        return ResponseEntity.status(problem.status).cacheControl(CacheControl.noStore())
                .body(Envelope.error(problem.code, problem.getMessage(), problem.persian(), data));
    }
}
