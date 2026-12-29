package ir.vigoapp.user.api.plan;

import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.entity.plan.subscription.AthleteBasicInfo;
import ir.vigoapp.user.service.plan.SubscriptionBasicInfoService;
import ir.vigoapp.user.service.plan.SubscriptionBasicInfoService.History;
import ir.vigoapp.user.service.plan.SubscriptionBasicInfoService.View;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
public class SubscriptionBasicInfoController {
    public static final String ATHLETE_PATH = "/api/v1/users/me/subscriptions/{subscriptionId}/basic-info";
    public static final String COACH_PATH = "/api/v1/coaches/me/subscriptions/{subscriptionId}/basic-info";
    public static final String COACH_HISTORY_PATH = "/api/v1/coaches/me/athletes/{athleteId}/basic-info/history";
    private final SubscriptionBasicInfoService service;

    @GetMapping(COACH_HISTORY_PATH)
    public ResponseEntity<Envelope<History>> coachHistory(Authentication actor, @Positive @PathVariable long athleteId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Envelope.ok(service.history(id(actor), athleteId)));
    }

    @GetMapping(ATHLETE_PATH)
    public ResponseEntity<Envelope<View>> athleteRead(Authentication actor, @Positive @PathVariable long subscriptionId) {
        return ok(service.read(id(actor), subscriptionId, false));
    }

    @PutMapping(ATHLETE_PATH)
    public ResponseEntity<Envelope<View>> athleteWrite(Authentication actor, @Positive @PathVariable long subscriptionId,
                                                       @Valid @RequestBody AthleteBasicInfo info) {
        return ok(service.write(id(actor), subscriptionId, false, info));
    }

    @GetMapping(COACH_PATH)
    public ResponseEntity<Envelope<View>> coachRead(Authentication actor, @Positive @PathVariable long subscriptionId) {
        return ok(service.read(id(actor), subscriptionId, true));
    }

    @PutMapping(COACH_PATH)
    public ResponseEntity<Envelope<View>> coachWrite(Authentication actor, @Positive @PathVariable long subscriptionId,
                                                     @Valid @RequestBody AthleteBasicInfo info) {
        return ok(service.write(id(actor), subscriptionId, true, info));
    }

    private static long id(Authentication actor) { return Long.parseLong(actor.getName()); }
    private static ResponseEntity<Envelope<View>> ok(View view) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Envelope.ok(view));
    }
}
