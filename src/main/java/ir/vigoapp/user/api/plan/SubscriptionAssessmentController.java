package ir.vigoapp.user.api.plan;

import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.service.plan.assessment.AssessmentV1.Problem;
import ir.vigoapp.user.service.plan.assessment.AssessmentV1.View;
import ir.vigoapp.user.service.plan.assessment.SubscriptionAssessmentService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Positive;
import java.io.IOException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

@RestController
@ConditionalOnProperty(name = "app.assessment.enabled", havingValue = "true")
public class SubscriptionAssessmentController {
    public static final String ATHLETE_PATH = "/api/v1/users/me/subscriptions/{subscription_id}/assessment";
    public static final String COACH_PATH = "/api/v1/coaches/me/subscriptions/{subscription_id}/assessment";
    private static final int MAX_BODY_BYTES = 8192;

    private final SubscriptionAssessmentService assessments;
    private final ObjectReader bodyReader;

    public SubscriptionAssessmentController(SubscriptionAssessmentService assessments, ObjectMapper json) {
        this.assessments = assessments;
        this.bodyReader = json.readerFor(new TypeReference<Map<String, Object>>() {})
                .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @GetMapping(ATHLETE_PATH)
    public ResponseEntity<Envelope<View>> get(Authentication auth,
            @PathVariable("subscription_id") @Positive long id) {
        return ok(assessments.athlete(Long.parseLong(auth.getName()), id));
    }

    @PutMapping(ATHLETE_PATH)
    public ResponseEntity<Envelope<View>> update(Authentication auth,
            @PathVariable("subscription_id") @Positive long id, HttpServletRequest request) {
        Map<String, Object> body;
        try {
            String contentType = request.getContentType();
            if (contentType == null || !MediaType.APPLICATION_JSON.includes(MediaType.parseMediaType(contentType))) {
                return invalidRequest();
            }
            byte[] content = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
            if (content.length > MAX_BODY_BYTES) return invalidRequest();
            body = bodyReader.readValue(content);
        } catch (IOException | JacksonException | IllegalArgumentException ignored) {
            return invalidRequest();
        }
        if (body == null) return invalidRequest();
        return ok(assessments.write(Long.parseLong(auth.getName()), id, body));
    }

    @GetMapping(COACH_PATH)
    public ResponseEntity<Envelope<View>> coach(Authentication auth,
            @PathVariable("subscription_id") @Positive long id) {
        return ok(assessments.coach(Long.parseLong(auth.getName()), id));
    }

    private static ResponseEntity<Envelope<View>> ok(View view) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Envelope.ok(view));
    }

    @ExceptionHandler({HandlerMethodValidationException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<Envelope<View>> invalidRequest() {
        return badRequest(null);
    }

    private static <T> ResponseEntity<Envelope<T>> badRequest(T issues) {
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
                .body(Envelope.error("VALIDATION_FAILED", "Validation failed", "پاسخ‌ها را بررسی کن", issues));
    }

    @ExceptionHandler(Problem.class)
    ResponseEntity<?> problem(Problem p) {
        if (p.status == 400) return badRequest(p.issues);
        return ResponseEntity.status(p.status).cacheControl(CacheControl.noStore()).body(switch (p.status) {
            case 404 -> Envelope.error(p.getMessage(), "Resource not found", "منبع یافت نشد", null);
            default -> Envelope.error(p.getMessage(), "Assessment state conflict", "وضعیت ارزیابی تغییر کرده است", null);
        });
    }
}
