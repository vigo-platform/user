package ir.vigoapp.user.dto.plan;

import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionLifecycle.EndReason;
import jakarta.validation.Valid;
import ir.vigoapp.user.entity.plan.subscription.AthleteBasicInfo;

import java.time.Instant;
import java.util.UUID;

public final class PlanPurchases {
    private PlanPurchases() {}

    public record PurchaseRequest(UUID idempotencyKey, @Valid AthleteBasicInfo basicInfo) {}

    public record Purchase(long orderId) {}

    public record Subscription(long subscriptionId, Long orderId, long planId, long coachId, String planTitle,
                               Long amount, String currency, Integer durationDays, SubscriptionStatus status,
                               boolean planArchived, Instant startsAt, Instant endsAt, Instant createdAt,
                               String assessmentStatus, SubscriptionProgram.DeliveryStatus deliveryStatus,
                               int programRevision, Instant programAssignedAt, boolean sharedFileAvailable,
                               String source, String workflowStatus, java.util.List<String> requiredServices,
                               java.util.List<String> publishedServices, String basicInfoStatus, String basicInfoResponder,
                               Instant scheduledEndsAt, Instant endedAt, EndReason endReason) {}
}
