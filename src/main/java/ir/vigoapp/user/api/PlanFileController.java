package ir.vigoapp.user.api;

import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.service.storage.PlanFileService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.security.core.Authentication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

/**
 * Plan document routes. The athlete never receives a Storage URL before User has
 * checked the subscription; there is no generic "give me a file" endpoint.
 */
@RestController
@RequestMapping("/api/v1/coaches/plans")
public class PlanFileController implements FileRequestErrors {
    private final PlanFileService files;

    public PlanFileController(PlanFileService files) { this.files = files; }

    private static long id(Authentication a) { return Long.parseLong(a.getName()); }

    private static Role role(Authentication a) {
        return Role.valueOf(a.getAuthorities().stream()
                .map(x -> x.getAuthority()).filter(x -> x.startsWith("ROLE_"))
                .map(x -> x.substring("ROLE_".length())).findFirst().orElse("ATHLETE"));
    }

    /** Athlete with a live subscription, the owning coach, or an ADMIN. */
    @GetMapping("/{plan_id}/file/download-url")
    public ResponseEntity<?> downloadUrl(Authentication a, @PathVariable @Positive long plan_id) {
        var link = files.downloadLink(id(a), role(a), plan_id);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Envelope.ok(Map.of("plan_id", plan_id, "url", link.url(), "expires_at", link.expiresAt())));
    }

    /** Owner coach attaches a private document to the plan. */
    @PutMapping("/{plan_id}/file")
    public Envelope<?> attach(Authentication a, @PathVariable @Positive long plan_id,
                              @Valid @RequestBody PlanFile body) {
        files.attach(id(a), plan_id, body.file_id());
        return Envelope.ok(Map.of("plan_id", plan_id, "file_id", body.file_id().toString()));
    }

    @DeleteMapping("/{plan_id}/file")
    public Envelope<Void> detach(Authentication a, @PathVariable @Positive long plan_id,
                                 @RequestParam("file_id") UUID fileId) {
        files.detach(id(a), plan_id, fileId);
        return Envelope.ok(null);
    }

    public record PlanFile(@NotNull UUID file_id) { }
}
