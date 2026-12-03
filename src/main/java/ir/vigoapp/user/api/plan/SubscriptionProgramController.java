package ir.vigoapp.user.api.plan;

import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.dto.Views;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Assignment;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.AssignmentRequest;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Download;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Summary;
import ir.vigoapp.user.service.plan.SubscriptionProgramService;
import ir.vigoapp.user.service.storage.StorageClient.StorageUnavailableException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class SubscriptionProgramController {
    private final SubscriptionProgramService programs;

    @GetMapping("/coaches/me/subscriptions")
    public Envelope<Views.Paged<Summary>> list(Authentication authentication,
                                              @RequestParam(defaultValue = "0") @Min(0) int page,
                                              @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return Envelope.ok(programs.list(userId(authentication), page, size));
    }

    @PutMapping("/coaches/me/subscriptions/{subscription_id}/program")
    public Envelope<Assignment> assign(Authentication authentication,
                                       @PathVariable("subscription_id") @Positive long subscriptionId,
                                       @RequestBody @Valid AssignmentRequest request) {
        return Envelope.ok(programs.assign(userId(authentication), subscriptionId, request));
    }

    @GetMapping("/users/me/subscriptions/{subscription_id}/program/download-url")
    public ResponseEntity<Envelope<Download>> download(Authentication authentication,
                                                        @PathVariable("subscription_id") @Positive long subscriptionId) {
        var link = programs.download(userId(authentication), subscriptionId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Envelope.ok(link));
    }

    @ExceptionHandler(StorageUnavailableException.class)
    ResponseEntity<Envelope<Void>> storageError(StorageUnavailableException failure) {
        String persian = switch (failure.status()) {
            case 404 -> "فایل یافت نشد";
            case 400 -> "شناسه فایل نامعتبر است";
            case 409 -> "فایل برای این عملیات قابل استفاده نیست";
            default -> "سرویس ذخیره‌سازی موقتاً در دسترس نیست";
        };
        return ResponseEntity.status(failure.status()).body(Envelope.error(failure.code(), failure.getMessage(), persian, null));
    }

    private static long userId(Authentication authentication) {
        return Long.parseLong(authentication.getName());
    }
}
