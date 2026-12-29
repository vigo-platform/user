package ir.vigoapp.user.api.plan;

import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.dto.Views.Paged;
import ir.vigoapp.user.dto.plan.CoachAssignment.Create;
import ir.vigoapp.user.dto.plan.CoachAssignment.Edit;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Summary;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.LatestProgram;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import ir.vigoapp.user.service.athlete.CoachAssignmentService;
import ir.vigoapp.user.service.plan.SubscriptionProgramService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/coaches/me")
@PreAuthorize("hasRole('COACH')")
@RequiredArgsConstructor
public class CoachAssignmentController {
    private final CoachAssignmentService assignments;
    private final SubscriptionProgramService programs;

    @PostMapping("/athletes/{athleteId}/subscriptions")
    @ResponseStatus(HttpStatus.CREATED)
    public Envelope<Summary> create(Authentication actor, @Positive @PathVariable long athleteId,
                                    @Valid @RequestBody Create body) {
        return Envelope.ok(assignments.create(id(actor), athleteId, body));
    }

    @GetMapping("/athletes/{athleteId}/subscriptions")
    public Envelope<Paged<Summary>> list(Authentication actor, @Positive @PathVariable long athleteId,
            @RequestParam(required = false) Boolean delivered,
            @Min(0) @RequestParam(defaultValue = "0") int page,
            @Min(1) @Max(100) @RequestParam(defaultValue = "20") int size) {
        return Envelope.ok(programs.list(id(actor), athleteId, delivered, page, size));
    }

    @GetMapping("/athletes/{athleteId}/programs/latest")
    public ResponseEntity<Envelope<LatestProgram>> latestProgram(Authentication actor, @Positive @PathVariable long athleteId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Envelope.ok(assignments.latestProgram(id(actor), athleteId)));
    }

    @GetMapping("/subscriptions/{subscriptionId}")
    public Envelope<Summary> detail(Authentication actor, @Positive @PathVariable long subscriptionId) {
        return Envelope.ok(programs.detail(id(actor), subscriptionId));
    }

    @PatchMapping("/subscriptions/{subscriptionId}")
    public Envelope<Summary> edit(Authentication actor, @Positive @PathVariable long subscriptionId,
                                  @Valid @RequestBody Edit body) {
        return Envelope.ok(assignments.edit(id(actor), subscriptionId, body));
    }

    @PatchMapping("/subscriptions/{subscriptionId}/cancel")
    public Envelope<Summary> cancel(Authentication actor, @Positive @PathVariable long subscriptionId) {
        return Envelope.ok(assignments.cancel(id(actor), subscriptionId));
    }

    @PatchMapping("/subscriptions/{subscriptionId}/end")
    public ResponseEntity<Envelope<Summary>> end(Authentication actor, @Positive @PathVariable long subscriptionId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Envelope.ok(assignments.end(id(actor), subscriptionId)));
    }

    @DeleteMapping("/subscriptions/{subscriptionId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(Authentication actor, @Positive @PathVariable long subscriptionId) {
        assignments.delete(id(actor), subscriptionId);
    }

    private static long id(Authentication actor) { return Long.parseLong(actor.getName()); }
}
