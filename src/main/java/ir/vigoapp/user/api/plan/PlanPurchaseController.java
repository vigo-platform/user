package ir.vigoapp.user.api.plan;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.dto.Views;
import ir.vigoapp.user.dto.plan.PlanPurchases.Purchase;
import ir.vigoapp.user.dto.plan.PlanPurchases.PurchaseRequest;
import ir.vigoapp.user.dto.plan.PlanPurchases.Subscription;
import ir.vigoapp.user.service.plan.PlanPurchaseService;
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
public class PlanPurchaseController {
    private final PlanPurchaseService purchases;

    @PostMapping("/users/me/plans/{plan_id}/purchase")
    public ResponseEntity<Envelope<Purchase>> purchase(Authentication authentication,
            @PathVariable("plan_id") @Positive long planId,
            @RequestHeader(value = "Idempotency-Key", required = false) UUID headerKey,
            @RequestBody(required = false) @Valid PurchaseRequest request) {
        UUID bodyKey = request == null ? null : request.idempotencyKey();
        if ((headerKey == null && bodyKey == null)
                || (headerKey != null && bodyKey != null && !headerKey.equals(bodyKey))) {
            throw new ApiException(400, "VALIDATION_FAILED", "A consistent idempotency key is required",
                    "کلید یکتای درخواست خرید الزامی است");
        }
        var purchase = purchases.purchase(athleteId(authentication), planId, headerKey == null ? bodyKey : headerKey,
                request == null ? null : request.basicInfo());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Envelope.ok(purchase));
    }

    @GetMapping("/users/me/subscriptions")
    public ResponseEntity<Envelope<Views.Paged<Subscription>>> list(Authentication authentication,
            @RequestParam(defaultValue = "true") boolean active,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Envelope.ok(purchases.list(athleteId(authentication), active, page, size)));
    }

    private static long athleteId(Authentication authentication) {
        return Long.parseLong(authentication.getName());
    }
}
