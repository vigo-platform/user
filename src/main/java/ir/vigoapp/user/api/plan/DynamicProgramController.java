package ir.vigoapp.user.api.plan;

import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.dto.plan.DynamicProgram.AthleteProgram;
import ir.vigoapp.user.dto.plan.DynamicProgram.DraftSaved;
import ir.vigoapp.user.dto.plan.DynamicProgram.DraftView;
import ir.vigoapp.user.dto.plan.DynamicProgram.Issue;
import ir.vigoapp.user.dto.plan.DynamicProgram.Overview;
import ir.vigoapp.user.dto.plan.DynamicProgram.PublishResult;
import ir.vigoapp.user.dto.plan.DynamicProgram.RevisionDetail;
import ir.vigoapp.user.dto.plan.DynamicProgram.RevisionList;
import ir.vigoapp.user.service.plan.dynamic.DynamicProgramService;
import ir.vigoapp.user.service.plan.dynamic.ProgramDocumentCodec;
import ir.vigoapp.user.service.plan.dynamic.ProgramDraftService;
import ir.vigoapp.user.service.plan.dynamic.ProgramProblem;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Coach builder and athlete read endpoints of the Dynamic Program Builder. */
@RestController
@RequestMapping("/api/v1")
@ConditionalOnProperty(name = "app.dynamic-program.enabled", havingValue = "true")
public class DynamicProgramController {
    public static final String COACH_PROGRAM = "/api/v1/coaches/me/subscriptions/{subscription_id}/program";
    public static final String COACH_PROGRAM_PATTERNS = COACH_PROGRAM + "/**";
    public static final String ATHLETE_PROGRAM = "/api/v1/users/me/subscriptions/{subscription_id}/program";
    public static final int MAX_DRAFT_BYTES = 262144;
    private static final int MAX_PUBLISH_BYTES = 4096;
    private static final Set<String> DRAFT_FIELDS = Set.of("draft_version", "assessment_revision", "content");
    private static final Set<String> PUBLISH_FIELDS = Set.of("expected_revision", "draft_version", "kinds");

    private final DynamicProgramService programs;
    private final ProgramDraftService drafts;
    private final ObjectReader bodyReader;

    public DynamicProgramController(DynamicProgramService programs, ProgramDraftService drafts, ObjectMapper json) {
        this.programs = programs;
        this.drafts = drafts;
        this.bodyReader = json.readerFor(JsonNode.class)
                .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    // ------------------------------------------------------------------ coach endpoints

    @GetMapping("/coaches/me/subscriptions/{subscription_id}/program")
    public ResponseEntity<Envelope<Overview>> overview(Authentication auth,
            @PathVariable("subscription_id") @Positive long subscriptionId) {
        return ok(programs.overview(actor(auth), subscriptionId));
    }

    @GetMapping("/coaches/me/subscriptions/{subscription_id}/program/draft")
    public ResponseEntity<Envelope<DraftView>> draft(Authentication auth,
            @PathVariable("subscription_id") @Positive long subscriptionId) {
        return ok(drafts.get(actor(auth), subscriptionId));
    }

    @PutMapping("/coaches/me/subscriptions/{subscription_id}/program/draft")
    public ResponseEntity<Envelope<DraftSaved>> save(Authentication auth,
            @PathVariable("subscription_id") @Positive long subscriptionId, HttpServletRequest request) {
        JsonNode body = readBody(request, MAX_DRAFT_BYTES, true);
        var issues = new ArrayList<Issue>();
        if (!body.isObject()) throw ProgramProblem.validation(List.of(new Issue("body", "INVALID_VALUE_TYPE")));
        unknowns(body, DRAFT_FIELDS, issues);
        Integer draftVersion = integer(body, "draft_version", 0, true, issues);
        Integer assessmentRevision = integer(body, "assessment_revision", 1, false, issues);
        JsonNode content = body.get("content");
        if (content != null && !content.isNull() && !content.isObject()) {
            issues.add(new Issue("content", "INVALID_VALUE_TYPE"));
        }
        if (!issues.isEmpty()) throw ProgramProblem.validation(issues);
        return ok(drafts.save(actor(auth), subscriptionId, draftVersion, assessmentRevision, content));
    }

    @PostMapping("/coaches/me/subscriptions/{subscription_id}/program/publish")
    public ResponseEntity<Envelope<PublishResult>> publish(Authentication auth,
            @PathVariable("subscription_id") @Positive long subscriptionId, HttpServletRequest request) {
        JsonNode body = readBody(request, MAX_PUBLISH_BYTES, false);
        var issues = new ArrayList<Issue>();
        if (!body.isObject()) throw ProgramProblem.validation(List.of(new Issue("body", "INVALID_VALUE_TYPE")));
        unknowns(body, PUBLISH_FIELDS, issues);
        Integer expectedRevision = integer(body, "expected_revision", 0, true, issues);
        Integer draftVersion = integer(body, "draft_version", 1, true, issues);
        List<String> kinds = publishKinds(body, issues);
        if (!issues.isEmpty()) throw ProgramProblem.validation(issues);
        PublishResult result = programs.publish(actor(auth), subscriptionId, expectedRevision, draftVersion, kinds);
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(Envelope.ok(result));
    }

    @GetMapping("/coaches/me/subscriptions/{subscription_id}/program/revisions")
    public ResponseEntity<Envelope<RevisionList>> revisions(Authentication auth,
            @PathVariable("subscription_id") @Positive long subscriptionId) {
        return ok(programs.revisions(actor(auth), subscriptionId));
    }

    @GetMapping("/coaches/me/subscriptions/{subscription_id}/program/revisions/{revision}")
    public ResponseEntity<Envelope<RevisionDetail>> revision(Authentication auth,
            @PathVariable("subscription_id") @Positive long subscriptionId,
            @PathVariable("revision") @Positive int revision) {
        return ok(programs.revision(actor(auth), subscriptionId, revision));
    }

    // ------------------------------------------------------------------ athlete endpoint

    @GetMapping("/users/me/subscriptions/{subscription_id}/program")
    public ResponseEntity<Envelope<AthleteProgram>> athlete(Authentication auth,
            @PathVariable("subscription_id") @Positive long subscriptionId) {
        return ok(programs.athlete(actor(auth), subscriptionId));
    }

    // ------------------------------------------------------------------ request helpers and errors

    private JsonNode readBody(HttpServletRequest request, int maxBytes, boolean tooLargeIs413) {
        try {
            String contentType = request.getContentType();
            if (contentType == null || !MediaType.APPLICATION_JSON.includes(MediaType.parseMediaType(contentType))) {
                throw ProgramProblem.validation(List.of(new Issue("body", "INVALID_FORMAT")));
            }
            byte[] content = request.getInputStream().readNBytes(maxBytes + 1);
            if (content.length > maxBytes) {
                if (tooLargeIs413) throw ProgramProblem.tooLarge();
                throw ProgramProblem.validation(List.of(new Issue("body", "TOO_LONG")));
            }
            JsonNode body = bodyReader.readValue(content);
            if (body == null) throw ProgramProblem.validation(List.of(new Issue("body", "INVALID_FORMAT")));
            return body;
        } catch (IOException | JacksonException | IllegalArgumentException unreadable) {
            throw ProgramProblem.validation(List.of(new Issue("body", "INVALID_FORMAT")));
        }
    }

    private static void unknowns(JsonNode body, Set<String> allowed, List<Issue> issues) {
        for (String name : body.propertyNames()) {
            if (!allowed.contains(name)) issues.add(new Issue(name, "UNKNOWN_FIELD"));
        }
    }

    /** Omission preserves the original whole-draft publish; an explicit selection must be valid and nonempty. */
    private static List<String> publishKinds(JsonNode body, List<Issue> issues) {
        JsonNode node = body.get("kinds");
        if (node == null) return null;
        if (!node.isArray()) {
            issues.add(new Issue("kinds", "INVALID_VALUE_TYPE"));
            return List.of();
        }
        if (node.isEmpty()) {
            issues.add(new Issue("kinds", "REQUIRED"));
            return List.of();
        }
        if (node.size() > ProgramDocumentCodec.KIND_ORDER.size()) {
            issues.add(new Issue("kinds", "OUT_OF_RANGE"));
            return List.of();
        }
        var seen = new HashSet<String>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode item = node.get(i);
            String path = "kinds[" + i + "]";
            if (!item.isString()) issues.add(new Issue(path, "INVALID_VALUE_TYPE"));
            else if (!ProgramDocumentCodec.KIND_ORDER.contains(item.stringValue())) {
                issues.add(new Issue(path, "UNKNOWN_VALUE"));
            } else if (!seen.add(item.stringValue())) {
                issues.add(new Issue(path, "DUPLICATE"));
            }
        }
        return ProgramDocumentCodec.KIND_ORDER.stream().filter(seen::contains).toList();
    }

    private static Integer integer(JsonNode body, String field, int min, boolean required, List<Issue> issues) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            if (required) issues.add(new Issue(field, "REQUIRED"));
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            issues.add(new Issue(field, "INVALID_VALUE_TYPE"));
            return null;
        }
        int value = node.intValue();
        if (value < min) {
            issues.add(new Issue(field, "OUT_OF_RANGE"));
            return null;
        }
        return value;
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
