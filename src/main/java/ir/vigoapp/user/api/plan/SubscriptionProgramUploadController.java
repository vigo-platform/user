package ir.vigoapp.user.api.plan;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Upload;
import ir.vigoapp.user.service.plan.SubscriptionProgramUploadService;
import ir.vigoapp.user.service.storage.StorageClient.StorageUnavailableException;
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
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Semaphore;

@RestController
@ConditionalOnProperty(name = "app.subscription-program-upload.enabled", havingValue = "true")
@Import(ProgramUploadMultipart.ResolverConfiguration.class)
public class SubscriptionProgramUploadController {
    public static final String PATH = "/api/v1/coaches/me/subscriptions/{subscription_id}/program-files";
    private final SubscriptionProgramUploadService uploads;
    private final Path stagingDirectory;
    private final Semaphore slots = new Semaphore(2);

    public SubscriptionProgramUploadController(SubscriptionProgramUploadService uploads,
            @Value("${app.subscription-program-upload.staging-directory:${java.io.tmpdir}}") String directory) {
        this.uploads = uploads;
        this.stagingDirectory = Path.of(directory);
        if (directory.isBlank() || !Files.isDirectory(stagingDirectory) || !Files.isWritable(stagingDirectory)) {
            throw new IllegalStateException("Program upload staging requires a writable directory");
        }
    }

    @PostMapping(PATH)
    public ResponseEntity<Envelope<Upload>> upload(Authentication authentication,
                                                   @PathVariable("subscription_id") @Positive long subscriptionId,
                                                   HttpServletRequest request) throws IOException {
        if (!slots.tryAcquire()) {
            throw new ApiException(429, "PROGRAM_UPLOAD_BUSY", "Program upload capacity is temporarily full",
                    "ظرفیت بارگذاری برنامه موقتاً تکمیل است");
        }
        try {
            long coachId = Long.parseLong(authentication.getName());
            uploads.authorizeStaging(coachId, subscriptionId);
            try (var staged = ProgramUploadMultipart.stage(request, stagingDirectory)) {
                return ResponseEntity.status(201).cacheControl(CacheControl.noStore())
                        .body(Envelope.ok(uploads.upload(coachId, subscriptionId, staged)));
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

    @ExceptionHandler(StorageUnavailableException.class)
    ResponseEntity<Envelope<Void>> storageError(StorageUnavailableException failure) {
        String persian = switch (failure.status()) {
            case 400 -> "فایل برنامه نامعتبر است";
            case 413 -> "حجم فایل برنامه بیش از حد مجاز است";
            default -> "سرویس ذخیره‌سازی موقتاً در دسترس نیست";
        };
        return uploadError(failure.status(), failure.code(), failure.getMessage(), persian);
    }

    private ResponseEntity<Envelope<Void>> uploadError(int status, String code, String message, String persian) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(Envelope.error(code, message, persian, null));
    }
}
