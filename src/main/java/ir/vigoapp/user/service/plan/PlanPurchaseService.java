package ir.vigoapp.user.service.plan;

import ir.vigoapp.user.dto.Views;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.DeliveryStatus;
import ir.vigoapp.user.dto.plan.PlanPurchases.Purchase;
import ir.vigoapp.user.dto.plan.PlanPurchases.Subscription;
import ir.vigoapp.user.repository.PlanSubscriptionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

import static ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus.ACTIVE;
import static ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus.EXPIRED;

@Service
@RequiredArgsConstructor
public class PlanPurchaseService {
    private final PlanPurchaseStore store;
    private final OrderClient orders;
    private final PlanSubscriptionRepository subscriptions;

    public Purchase purchase(long athleteId, long planId, UUID purchaseKey) {
        var purchase = store.prepare(athleteId, planId, purchaseKey);
        if (purchase.getOrderId() != null) return new Purchase(purchase.getOrderId());

        long orderId = orders.create(purchase);
        store.recordOrder(purchase.getId(), orderId);
        return new Purchase(orderId);
    }

    public void activate(long purchaseReference, long orderId, Instant settledAt) {
        store.activate(purchaseReference, orderId, settledAt);
    }

    @Transactional(readOnly = true)
    public Views.Paged<Subscription> list(long athleteId, boolean active, int page, int size) {
        if ((long) page * size > Integer.MAX_VALUE) throw new IllegalArgumentException("Page offset is too large");
        var now = Instant.now();
        return Views.page(subscriptions.findAthleteSubscriptions(athleteId, active, now, PageRequest.of(page, size)),
                row -> new Subscription(row.getSubscriptionId(), row.getOrderId(), row.getPlanId(), row.getCoachId(),
                        row.getPlanTitle(), row.getAmount(), row.getCurrency(), row.getDurationDays(),
                        !active && row.getStatus() == ACTIVE ? EXPIRED : row.getStatus(), row.getPlanArchived(),
                        row.getStartsAt(), row.getEndsAt(), row.getCreatedAt(), row.getAssessmentStatus(),
                        row.getProgramRevision() == null ? DeliveryStatus.WAITING_FOR_PROGRAM : DeliveryStatus.DELIVERED,
                        row.getProgramRevision() == null ? 0 : row.getProgramRevision(), row.getProgramAssignedAt(),
                        active && row.getSharedFileAvailable(), row.getSource(), ProgramProgress.workflow(row, now),
                        ProgramProgress.required(row.getRequiredServices()), ProgramProgress.codes(row.getPublishedServices())));
    }
}
