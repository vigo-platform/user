package ir.vigoapp.user.api.plan;

import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.dto.Views;
import ir.vigoapp.user.dto.plan.DynamicProgram.ExerciseItem;
import ir.vigoapp.user.dto.plan.DynamicProgram.FoodItem;
import ir.vigoapp.user.dto.plan.DynamicProgram.Issue;
import ir.vigoapp.user.dto.plan.DynamicProgram.SupplementItemView;
import ir.vigoapp.user.repository.ProgramCatalogRepository;
import ir.vigoapp.user.repository.ProgramCatalogRepository.Kind;
import ir.vigoapp.user.service.plan.dynamic.ProgramCatalogService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Positive;
import ir.vigoapp.user.service.plan.dynamic.ProgramProblem;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Builder catalogue reads (GLOBAL + OWN) and personal item mutations (OWN only). */
@RestController
@RequestMapping("/api/v1/program-catalog")
@ConditionalOnProperty(name = "app.dynamic-program.enabled", havingValue = "true")
public class ProgramCatalogController {
    public static final String BASE = "/api/v1/program-catalog";
    private static final int MAX_QUERY_LENGTH = 120;
    private static final int MAX_PAGE_SIZE = 100;

    private static final int MAX_BODY_BYTES = 8192;
    private final ProgramCatalogRepository catalog;
    private final ProgramCatalogService management;
    private final ObjectReader bodyReader;

    public ProgramCatalogController(ProgramCatalogRepository catalog, ProgramCatalogService management, ObjectMapper json) {
        this.catalog = catalog;
        this.management = management;
        this.bodyReader = json.readerFor(JsonNode.class)
                .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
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
        choice(category, ProgramCatalogService.EXERCISE_CATEGORIES, "category", issues);
        choice(equipmentLevel, ProgramCatalogService.EQUIPMENT_LEVELS, "equipment_level", issues);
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
        choice(category, ProgramCatalogService.FOOD_CATEGORIES, "category", issues);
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
        choice(category, ProgramCatalogService.SUPPLEMENT_CATEGORIES, "category", issues);
        paging(page, size, issues);
        fail(issues);
        return ok(catalog.searchSupplements(actor(auth), query, category, page, size));
    }

    @PostMapping("/exercises")
    public ResponseEntity<Envelope<Object>> createExercise(Authentication auth, HttpServletRequest request) {
        return created(management.create(Kind.EXERCISE, actor(auth), readBody(request)));
    }

    @PatchMapping("/exercises/{id}")
    public ResponseEntity<Envelope<Object>> patchExercise(Authentication auth, @PathVariable("id") @Positive long id,
                                                          HttpServletRequest request) {
        return ok(management.patch(Kind.EXERCISE, actor(auth), id, readBody(request)));
    }

    @DeleteMapping("/exercises/{id}")
    public ResponseEntity<Envelope<Void>> deleteExercise(Authentication auth, @PathVariable("id") @Positive long id) {
        management.delete(Kind.EXERCISE, actor(auth), id);
        return ok(null);
    }

    @PostMapping("/foods")
    public ResponseEntity<Envelope<Object>> createFood(Authentication auth, HttpServletRequest request) {
        return created(management.create(Kind.FOOD, actor(auth), readBody(request)));
    }

    @PatchMapping("/foods/{id}")
    public ResponseEntity<Envelope<Object>> patchFood(Authentication auth, @PathVariable("id") @Positive long id,
                                                          HttpServletRequest request) {
        return ok(management.patch(Kind.FOOD, actor(auth), id, readBody(request)));
    }

    @DeleteMapping("/foods/{id}")
    public ResponseEntity<Envelope<Void>> deleteFood(Authentication auth, @PathVariable("id") @Positive long id) {
        management.delete(Kind.FOOD, actor(auth), id);
        return ok(null);
    }

    @PostMapping("/supplements")
    public ResponseEntity<Envelope<Object>> createSupplement(Authentication auth, HttpServletRequest request) {
        return created(management.create(Kind.SUPPLEMENT, actor(auth), readBody(request)));
    }

    @PatchMapping("/supplements/{id}")
    public ResponseEntity<Envelope<Object>> patchSupplement(Authentication auth, @PathVariable("id") @Positive long id,
                                                          HttpServletRequest request) {
        return ok(management.patch(Kind.SUPPLEMENT, actor(auth), id, readBody(request)));
    }

    @DeleteMapping("/supplements/{id}")
    public ResponseEntity<Envelope<Void>> deleteSupplement(Authentication auth, @PathVariable("id") @Positive long id) {
        management.delete(Kind.SUPPLEMENT, actor(auth), id);
        return ok(null);
    }

    private JsonNode readBody(HttpServletRequest request) {
        try {
            String contentType = request.getContentType();
            if (contentType == null || !MediaType.APPLICATION_JSON.includes(MediaType.parseMediaType(contentType))) {
                throw ProgramProblem.validation(List.of(new Issue("body", "INVALID_FORMAT")));
            }
            byte[] bytes = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                throw ProgramProblem.validation(List.of(new Issue("body", "TOO_LONG")));
            }
            return bodyReader.readValue(bytes);
        } catch (IOException | JacksonException | IllegalArgumentException unreadable) {
            throw ProgramProblem.validation(List.of(new Issue("body", "INVALID_FORMAT")));
        }
    }

    private static ResponseEntity<Envelope<Object>> created(Object data) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(Envelope.ok(data));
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
