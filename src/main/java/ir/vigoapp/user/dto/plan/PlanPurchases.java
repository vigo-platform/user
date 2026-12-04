package ir.vigoapp.user.dto.plan;

import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.UUID;

public final class PlanPurchases {
    private PlanPurchases() {}

    public record PurchaseRequest(@NotNull UUID idempotencyKey) {}

    public record Purchase(long orderId) {}

    public record Subscription(long subscriptionId, Long orderId, long planId, long coachId, String planTitle,
                               Long amount, String currency, Integer durationDays, SubscriptionStatus status,
                               boolean planArchived, Instant startsAt, Instant endsAt, Instant createdAt) {}
}
