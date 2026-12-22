package ir.vigoapp.user.api.plan;

import ir.vigoapp.user.api.FileRequestErrors;
import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.dto.Views;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Assignment;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.AssignmentRequest;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Download;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Summary;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Preview;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.ProgramFile;
import ir.vigoapp.user.service.plan.SubscriptionProgramService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class SubscriptionProgramController implements FileRequestErrors {
    private final SubscriptionProgramService programs;

    @GetMapping("/coaches/me/subscriptions")
    public ResponseEntity<Envelope<Views.Paged<Summary>>> list(Authentication authentication,
                                              @RequestParam(required = false) @Positive Long rosterAthleteId,
                                              @RequestParam(required = false) Boolean delivered,
                                              @RequestParam(defaultValue = "0") @Min(0) int page,
                                              @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return ok(programs.list(userId(authentication), rosterAthleteId, delivered, page, size));
    }

    @GetMapping("/coaches/me/subscriptions/{subscription_id}/program-files")
    public ResponseEntity<Envelope<Views.Paged<ProgramFile>>> files(Authentication auth,
            @PathVariable("subscription_id") @Positive long id,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return ok(programs.files(userId(auth), id, page, size));
    }

    @GetMapping("/coaches/me/subscriptions/{subscription_id}/program-files/{file_id}/download-url")
    public ResponseEntity<Envelope<Preview>> preview(Authentication auth,
            @PathVariable("subscription_id") @Positive long id, @PathVariable("file_id") UUID fileId) {
        return ok(programs.preview(userId(auth), id, fileId));
    }

    @DeleteMapping("/coaches/me/subscriptions/{subscription_id}/program-files/{file_id}")
    public ResponseEntity<Envelope<Void>> delete(Authentication auth,
            @PathVariable("subscription_id") @Positive long id, @PathVariable("file_id") UUID fileId) {
        programs.deleteDraft(userId(auth), id, fileId);
        return ok(null);
    }

    @PutMapping("/coaches/me/subscriptions/{subscription_id}/program")
    public ResponseEntity<Envelope<Assignment>> assign(Authentication authentication,
                                       @PathVariable("subscription_id") @Positive long subscriptionId,
                                       @RequestBody @Valid AssignmentRequest request) {
        return ok(programs.assign(userId(authentication), subscriptionId, request));
    }

    @GetMapping("/users/me/subscriptions/{subscription_id}/program/download-url")
    public ResponseEntity<Envelope<Download>> download(Authentication authentication,
            @PathVariable("subscription_id") @Positive long subscriptionId,
            @RequestParam(required = false) String service) {
        return ok(programs.download(userId(authentication), subscriptionId, service));
    }

    private static <T> ResponseEntity<Envelope<T>> ok(T data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Envelope.ok(data));
    }

    private static long userId(Authentication authentication) {
        return Long.parseLong(authentication.getName());
    }
}
