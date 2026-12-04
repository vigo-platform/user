package ir.vigoapp.user.api.plan;

import ir.vigoapp.user.dto.plan.PlanPurchases.Settlement;
import ir.vigoapp.user.service.plan.PlanPurchaseService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class OrderSettlementController {
    public static final String SETTLEMENT_PATH = "/internal/v1/orders/{order_id}/settlement";

    private final PlanPurchaseService purchases;

    @PostMapping(SETTLEMENT_PATH)
    public ResponseEntity<Void> settle(@PathVariable("order_id") @Positive long orderId,
                                       @Valid @RequestBody Settlement settlement) {
        purchases.activate(settlement.purchaseReference(), orderId, settlement.settledAt());
        return ResponseEntity.noContent().build();
    }
}
