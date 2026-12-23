package ir.vigoapp.user.api.plan;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Upload;
import ir.vigoapp.user.service.plan.SubscriptionProgramUploadService;
import ir.vigoapp.user.service.plan.SubscriptionProgramUploadService.StagedFile;
import ir.vigoapp.user.service.storage.PlanFileService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Positive;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Import;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.Function;

@RestController
@ConditionalOnProperty(name = "app.subscription-program-upload.enabled", havingValue = "true")
@Import(ProgramUploadMultipart.ResolverConfiguration.class)
public class SubscriptionProgramUploadController {
    public static final String PATH = "/api/v1/coaches/me/subscriptions/{subscription_id}/program-files";
    public static final String SHARED_PATH = "/api/v1/coaches/plans/{plan_id}/file";
    private final SubscriptionProgramUploadService uploads;
    private final PlanFileService plans;
    private final Path stagingDirectory;
    private final Semaphore slots = new Semaphore(2);

    public SubscriptionProgramUploadController(SubscriptionProgramUploadService uploads, PlanFileService plans,
            @Value("${app.subscription-program-upload.staging-directory:${java.io.tmpdir}}") String directory) {
        this.uploads = uploads;
        this.plans = plans;
        this.stagingDirectory = Path.of(directory);
        if (directory.isBlank() || !Files.isDirectory(stagingDirectory) || !Files.isWritable(stagingDirectory)) {
            throw new IllegalStateException("Program upload staging requires a writable directory");
        }
    }

    @PostMapping(PATH)
    public ResponseEntity<Envelope<Upload>> upload(Authentication authentication,
                                                   @PathVariable("subscription_id") @Positive long subscriptionId,
                                                   @RequestHeader(name="X-Program-Service", required=false) String service,
                                                   HttpServletRequest request) throws IOException {
        long coachId = Long.parseLong(authentication.getName());
        return stage(request, () -> uploads.authorizeStaging(coachId, subscriptionId, service),
                file -> uploads.upload(coachId, subscriptionId, file, service));
    }

    @PostMapping(SHARED_PATH)
    public ResponseEntity<Envelope<Map<String, Object>>> uploadShared(Authentication authentication,
            @PathVariable("plan_id") @Positive long planId, HttpServletRequest request) throws IOException {
        long coachId = Long.parseLong(authentication.getName());
        return stage(request, () -> plans.requireOwner(coachId, planId), file -> {
            var id = uploads.uploadDocument(coachId, file);
            plans.attach(coachId, planId, id);
            return Map.of("plan_id", planId, "file_id", id);
        });
    }

    private <T> ResponseEntity<Envelope<T>> stage(HttpServletRequest request, Runnable authorize,
                                                  Function<StagedFile, T> action) throws IOException {
        if (!slots.tryAcquire()) {
            throw new ApiException(429, "PROGRAM_UPLOAD_BUSY", "Program upload capacity is temporarily full",
                    "ظرفیت بارگذاری برنامه موقتاً تکمیل است");
        }
        try {
            authorize.run();
            try (var staged = ProgramUploadMultipart.stage(request, stagingDirectory)) {
                return ResponseEntity.status(201).cacheControl(CacheControl.noStore())
                        .body(Envelope.ok(action.apply(staged)));
            }
        } finally {
            slots.release();
        }
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Envelope<Void>> uploadError(ApiException failure) {
        return uploadError(failure.status, failure.code, failure.getMessage(), failure.persian);
    }

    @ExceptionHandler(IOException.class)
    ResponseEntity<Envelope<Void>> stagingError() {
        return uploadError(503, "PROGRAM_UPLOAD_UNAVAILABLE", "Program upload temporarily unavailable",
                "بارگذاری برنامه موقتاً در دسترس نیست");
    }

    private ResponseEntity<Envelope<Void>> uploadError(int status, String code, String message, String persian) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(Envelope.error(code, message, persian, null));
    }
}
