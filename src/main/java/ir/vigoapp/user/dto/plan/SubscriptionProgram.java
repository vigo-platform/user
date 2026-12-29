package ir.vigoapp.user.dto.plan;

import com.fasterxml.jackson.annotation.JsonProperty;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionLifecycle.EndReason;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

import java.time.Instant;
import java.util.UUID;
import java.util.List;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.NotBlank;

public final class SubscriptionProgram {
    private SubscriptionProgram() { }

    public enum DeliveryStatus { WAITING_FOR_PROGRAM, DELIVERED }

    public enum FileStatus { DRAFT, CURRENT, SUPERSEDED, DELETING }

    public record ProgramFile(
            @JsonProperty("file_id") UUID fileId,
            @JsonProperty("file_status") FileStatus fileStatus,
            @JsonProperty("original_filename") String originalFilename,
            @JsonProperty("content_type") String contentType,
            @JsonProperty("size_bytes") Long sizeBytes,
            @JsonProperty("uploaded_at") Instant uploadedAt,
            @JsonProperty("program_revision") Integer programRevision,
            @JsonProperty("program_assigned_at") Instant programAssignedAt, String service) { }

    public record Preview(@JsonProperty("file_id") UUID fileId, String url,
                          @JsonProperty("expires_at") String expiresAt) { }

    public record Summary(
            @JsonProperty("subscription_id") long subscriptionId,
            @JsonProperty("athlete_id") Long athleteId,
            @JsonProperty("athlete_display_name") String athleteDisplayName,
            @JsonProperty("plan_id") long planId,
            @JsonProperty("plan_title") String planTitle,
            @JsonProperty("subscription_status") SubscriptionStatus subscriptionStatus,
            @JsonProperty("starts_at") Instant startsAt,
            @JsonProperty("ends_at") Instant endsAt,
            @JsonProperty("delivery_status") DeliveryStatus deliveryStatus,
            @JsonProperty("program_revision") int programRevision,
            @JsonProperty("program_assigned_at") Instant programAssignedAt,
            @JsonProperty("roster_athlete_id") Long rosterAthleteId,
            @JsonProperty("assessment_status") String assessmentStatus,
            @JsonProperty("can_send_program") boolean canSendProgram,
            String source,
            @JsonProperty("account_linked") boolean accountLinked,
            @JsonProperty("workflow_status") String workflowStatus,
            @JsonProperty("shared_file_available") boolean sharedFileAvailable,
            @JsonProperty("required_services") List<String> requiredServices,
            @JsonProperty("draft_services") List<String> draftServices,
            @JsonProperty("missing_services") List<String> missingServices,
            @JsonProperty("published_services") List<String> publishedServices,
            @JsonProperty("can_publish") boolean canPublish,
            Long amount, String currency, @JsonProperty("duration_days") Integer durationDays,
            String description,
            /** Source of the latest publication across file and dynamic deliveries; null when none. */
            @JsonProperty("program_source") String programSource,
            @JsonProperty("basic_info_status") String basicInfoStatus,
            @JsonProperty("basic_info_responder") String basicInfoResponder,
            @JsonProperty("scheduled_ends_at") Instant scheduledEndsAt,
            @JsonProperty("ended_at") Instant endedAt,
            @JsonProperty("end_reason") EndReason endReason,
            @JsonProperty("can_end") boolean canEnd) { }

    public record ServiceFile(@NotBlank @Size(max=64) String service, @JsonProperty("file_id") @NotNull UUID fileId) { }

    /** Current published file IDs across service revisions, not drafts or superseded files. */
    public record LatestProgram(Summary program, List<ServiceFile> files) { }

    public record AssignmentRequest(
            @JsonProperty("file_id") UUID fileId,
            @JsonProperty("expected_revision") @NotNull @PositiveOrZero Integer expectedRevision,
            @Size(min = 1, max = 64) List<@NotNull @Valid ServiceFile> files) {
        public AssignmentRequest(UUID fileId, Integer expectedRevision) { this(fileId, expectedRevision, null); }
    }

    public record Upload(@JsonProperty("file_id") UUID fileId, String service) { }

    public record Assignment(
            @JsonProperty("subscription_id") long subscriptionId,
            @JsonProperty("file_id") UUID fileId,
            @JsonProperty("delivery_status") DeliveryStatus deliveryStatus,
            @JsonProperty("program_revision") int programRevision,
            @JsonProperty("program_assigned_at") Instant programAssignedAt, List<ServiceFile> files) { }

    public record Download(
            @JsonProperty("subscription_id") long subscriptionId,
            @JsonProperty("program_revision") int programRevision,
            String service, String url,
            @JsonProperty("expires_at") String expiresAt) { }
}
