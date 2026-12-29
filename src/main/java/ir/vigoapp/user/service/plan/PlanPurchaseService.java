package ir.vigoapp.user.service.plan;

import ir.vigoapp.user.dto.Views;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionLifecycle;
import ir.vigoapp.user.entity.plan.subscription.AthleteBasicInfo;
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

@Service
@RequiredArgsConstructor
public class PlanPurchaseService {
    private final PlanPurchaseStore store;
    private final OrderClient orders;
    private final PlanSubscriptionRepository subscriptions;

    public Purchase purchase(long athleteId, long planId, UUID purchaseKey, AthleteBasicInfo basicInfo) {
        var purchase = store.prepare(athleteId, planId, purchaseKey, basicInfo);
        if (purchase.getOrderId() != null) return new Purchase(purchase.getOrderId());

        long orderId = orders.create(purchase);
        store.recordOrder(purchase.getId(), orderId);
        return new Purchase(orderId);
    }

    public void activate(long purchaseReference, long orderId, Instant settledAt) {
        var recordedAt = store.recordSettlement(purchaseReference, orderId, settledAt);
        store.activate(purchaseReference, orderId, recordedAt);
    }

    @Transactional(readOnly = true)
    public Views.Paged<Subscription> list(long athleteId, boolean active, int page, int size) {
        if ((long) page * size > Integer.MAX_VALUE) throw new IllegalArgumentException("Page offset is too large");
        var now = Instant.now();
        return Views.page(subscriptions.findAthleteSubscriptions(athleteId, active, now, PageRequest.of(page, size)),
                row -> {
                    var lifecycle = SubscriptionLifecycle.of(row.getStatus(), row.getStartsAt(), row.getEndsAt(),
                            row.getScheduledEndsAt(), now);
                    return new Subscription(row.getSubscriptionId(), row.getOrderId(), row.getPlanId(), row.getCoachId(),
                        row.getPlanTitle(), row.getAmount(), row.getCurrency(), row.getDurationDays(),
                        lifecycle.status(), row.getPlanArchived(),
                        row.getStartsAt(), row.getEndsAt(), row.getCreatedAt(), row.getAssessmentStatus(),
                        row.getDelivered() ? DeliveryStatus.DELIVERED : DeliveryStatus.WAITING_FOR_PROGRAM,
                        row.getProgramRevision() == null ? 0 : row.getProgramRevision(), row.getProgramAssignedAt(),
                        active && row.getSharedFileAvailable(), row.getSource(), ProgramProgress.workflow(row, now),
                        ProgramProgress.required(row.getRequiredServices()), ProgramProgress.codes(row.getPublishedServices()),
                        row.getBasicInfoStatus(), row.getBasicInfoResponder(),
                        lifecycle.scheduledEndsAt(), lifecycle.endedAt(), lifecycle.endReason());
                });
    }
}
