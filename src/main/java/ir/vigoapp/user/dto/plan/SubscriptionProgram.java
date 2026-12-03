package ir.vigoapp.user.dto.plan;

import com.fasterxml.jackson.annotation.JsonProperty;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

import java.time.Instant;
import java.util.UUID;

public final class SubscriptionProgram {
    private SubscriptionProgram() { }

    public enum DeliveryStatus { WAITING_FOR_PROGRAM, DELIVERED }

    public record Summary(
            @JsonProperty("subscription_id") long subscriptionId,
            @JsonProperty("athlete_id") long athleteId,
            @JsonProperty("athlete_display_name") String athleteDisplayName,
            @JsonProperty("plan_id") long planId,
            @JsonProperty("plan_title") String planTitle,
            @JsonProperty("subscription_status") SubscriptionStatus subscriptionStatus,
            @JsonProperty("starts_at") Instant startsAt,
            @JsonProperty("ends_at") Instant endsAt,
            @JsonProperty("delivery_status") DeliveryStatus deliveryStatus,
            @JsonProperty("program_revision") int programRevision,
            @JsonProperty("program_assigned_at") Instant programAssignedAt) { }

    public record AssignmentRequest(
            @JsonProperty("file_id") @NotNull UUID fileId,
            @JsonProperty("expected_revision") @NotNull @PositiveOrZero Integer expectedRevision) { }

    public record Upload(@JsonProperty("file_id") UUID fileId) { }

    public record Assignment(
            @JsonProperty("subscription_id") long subscriptionId,
            @JsonProperty("file_id") UUID fileId,
            @JsonProperty("delivery_status") DeliveryStatus deliveryStatus,
            @JsonProperty("program_revision") int programRevision,
            @JsonProperty("program_assigned_at") Instant programAssignedAt) { }

    public record Download(
            @JsonProperty("subscription_id") long subscriptionId,
            @JsonProperty("program_revision") int programRevision,
            String url,
            @JsonProperty("expires_at") String expiresAt) { }
}
