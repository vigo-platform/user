package ir.vigoapp.user.domain.plan.subscription;

import java.time.Instant;

import static ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus.ACTIVE;
import static ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus.EXPIRED;

/** Consistent effective lifetime for naturally expired and coach-ended subscriptions. */
public record SubscriptionLifecycle(SubscriptionStatus status, Instant scheduledEndsAt,
                                    Instant endedAt, EndReason endReason, boolean canEnd) {
    public enum EndReason { NATURAL_EXPIRY, COACH_ENDED }

    public static boolean isLive(SubscriptionStatus status, Instant startsAt, Instant endsAt, Instant now) {
        return status == ACTIVE && startsAt != null && !startsAt.isAfter(now)
                && endsAt != null && endsAt.isAfter(now);
    }

    public static SubscriptionLifecycle of(SubscriptionStatus storedStatus, Instant startsAt, Instant endsAt,
                                           Instant originalEndsAt, Instant now) {
        var effective = storedStatus == ACTIVE && endsAt != null && !endsAt.isAfter(now) ? EXPIRED : storedStatus;
        boolean ended = effective == EXPIRED;
        return new SubscriptionLifecycle(effective, originalEndsAt == null ? endsAt : originalEndsAt,
                ended ? endsAt : null, ended ? (originalEndsAt == null ? EndReason.NATURAL_EXPIRY : EndReason.COACH_ENDED) : null,
                isLive(storedStatus, startsAt, endsAt, now));
    }
}
