package ir.vigoapp.user.service.plan;

import ir.vigoapp.contracts.storage.v1.FileMetadata;
import ir.vigoapp.contracts.storage.v1.FilePurpose;
import ir.vigoapp.contracts.storage.v1.FileStatus;
import ir.vigoapp.contracts.storage.v1.FileVisibility;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import ir.vigoapp.user.dto.Views;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Assignment;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.AssignmentRequest;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Download;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Summary;
import ir.vigoapp.user.repository.PlanFileAssignmentRepository;
import ir.vigoapp.user.repository.PlanSubscriptionRepository;
import ir.vigoapp.user.service.storage.ProgramFileStorageEvidence;
import ir.vigoapp.user.service.storage.StorageClient;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static ir.vigoapp.user.dto.plan.SubscriptionProgram.DeliveryStatus.DELIVERED;
import static ir.vigoapp.user.dto.plan.SubscriptionProgram.DeliveryStatus.WAITING_FOR_PROGRAM;

@Service
@RequiredArgsConstructor
public class SubscriptionProgramService {
    private static final long MAX_DOWNLOAD_TTL_SECONDS = 600;

    private final PlanSubscriptionRepository subscriptions;
    private final PlanFileAssignmentRepository assignments;
    private final StorageClient storage;
    private final ProgramFileStorageEvidence evidence;

    @Transactional(readOnly = true)
    public Views.Paged<Summary> list(long coachId, int page, int size) {
        Instant now = Instant.now();
        return Views.page(subscriptions.findCoachSubscriptions(coachId, PageRequest.of(page, size)), row -> {
            boolean delivered = row.getProgramRevision() != null;
            var status = row.getStatus();
            if (status == SubscriptionStatus.ACTIVE && row.getEndsAt() != null && !row.getEndsAt().isAfter(now)) {
                status = SubscriptionStatus.EXPIRED;
            }
            return new Summary(row.getSubscriptionId(), row.getAthleteId(), row.getAthleteDisplayName(),
                    row.getPlanId(), row.getPlanTitle(), status, row.getStartsAt(), row.getEndsAt(),
                    delivered ? DELIVERED : WAITING_FOR_PROGRAM,
                    delivered ? row.getProgramRevision() : 0, row.getProgramAssignedAt());
        });
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Assignment assign(long coachId, long subscriptionId, AssignmentRequest request) {
        var subscription = subscriptions.findByIdAndCoachId(subscriptionId, coachId).orElseThrow(ApiException::notFound);
        requireLive(subscription.getStatus(), subscription.getStartsAt(), subscription.getEndsAt(), Instant.now());

        var current = assignments.findFirstBySubscriptionIdOrderByRevisionDesc(subscriptionId).orElse(null);
        if (current != null && current.getFileId().equals(request.fileId())) {
            return new Assignment(subscriptionId, current.getFileId(), DELIVERED,
                    current.getRevision(), current.getAssignedAt());
        }

        int revision = current == null ? 0 : current.getRevision();
        if (request.expectedRevision() != revision) throw ApiException.conflict("PROGRAM_REVISION_CONFLICT");

        var file = requirePrivateProgram(request.fileId(), coachId);
        requirePostCutoverUpload(file);
        evidence.record(request.fileId(), coachId, file);
        Instant now = Instant.now();
        requireLive(subscription.getStatus(), subscription.getStartsAt(), subscription.getEndsAt(), now);
        Instant assignedAt = now.truncatedTo(ChronoUnit.MICROS);

        if (assignments.assignProgram(request.fileId(), subscriptionId, revision + 1, assignedAt) == 0) {
            throw ApiException.conflict("PROGRAM_FILE_ALREADY_ASSIGNED");
        }
        return new Assignment(subscriptionId, request.fileId(), DELIVERED, revision + 1, assignedAt);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Download download(long athleteId, long subscriptionId) {
        var access = subscriptions.findProgramAccessByIdAndAthleteId(subscriptionId, athleteId)
                .orElseThrow(ApiException::notFound);
        requireLive(access.getStatus(), access.getStartsAt(), access.getEndsAt(), Instant.now());
        var current = assignments.findFirstBySubscriptionIdOrderByRevisionDesc(subscriptionId)
                .orElseThrow(() -> new ApiException(404, "PROGRAM_NOT_ASSIGNED", "No program has been assigned",
                        "برنامه‌ای اختصاص داده نشده است"));

        requirePrivateProgram(current.getFileId(), access.getCoachId());
        long secondsLeft = Duration.between(Instant.now(), access.getEndsAt()).toSeconds();
        if (secondsLeft < 1) throw inactiveSubscription();
        long requestedTtl = Math.min(MAX_DOWNLOAD_TTL_SECONDS, secondsLeft);
        var link = storage.privateDownloadUrl(current.getFileId(), Duration.ofSeconds(requestedTtl));
        Instant responseReceivedAt = Instant.now();

        // Load fresh state and serialize with cancellation or replacement at the final authorization check.
        var subscription = subscriptions.findByIdAndAthleteId(subscriptionId, athleteId).orElseThrow(ApiException::notFound);
        var latest = assignments.findFirstBySubscriptionIdOrderByRevisionDesc(subscriptionId);
        Instant now = Instant.now();
        requireLive(subscription.getStatus(), subscription.getStartsAt(), subscription.getEndsAt(), now);
        if (subscription.getCoachId().longValue() != access.getCoachId()
                || latest.filter(revision -> revision.getFileId().equals(current.getFileId())).isEmpty()) {
            throw ApiException.conflict("PROGRAM_REVISION_CONFLICT");
        }
        validateLinkExpiry(link.expiresAt(), now, subscription.getEndsAt(), responseReceivedAt.plusSeconds(requestedTtl));
        return new Download(subscriptionId, current.getRevision(), link.url(), link.expiresAt());
    }

    private FileMetadata requirePrivateProgram(UUID fileId, long coachId) {
        var file = storage.metadata(fileId);
        if (file.getStatus() != FileStatus.FILE_STATUS_ACTIVE) {
            throw new ApiException(404, "STORAGE_NOT_FOUND", "File not found", "فایل یافت نشد");
        }
        if (file.getOwnerUserId() != coachId) throw ApiException.forbidden();
        if (file.getVisibility() != FileVisibility.FILE_VISIBILITY_PRIVATE || file.getPurpose() != FilePurpose.ATHLETE_PROGRAM) {
            throw new ApiException(400, "INVALID_PROGRAM_FILE", "A program requires a private athlete-program file",
                    "فایل برنامه ورزشکار باید خصوصی باشد");
        }
        return file;
    }

    void requirePostCutoverUpload(FileMetadata file) {
        Instant createdAt;
        try {
            createdAt = Instant.parse(file.getCreatedAt());
        } catch (DateTimeParseException invalid) {
            throw new ApiException(503, "STORAGE_INVALID_FILE_METADATA", "Storage returned an invalid upload timestamp",
                    "زمان بارگذاری اعلام‌شده توسط سرویس ذخیره‌سازی نامعتبر است");
        }
        if (!assignments.isAfterUploadCutoff(createdAt)) {
            throw ApiException.conflict("PROGRAM_FILE_BEFORE_CUTOVER");
        }
    }

    private static void validateLinkExpiry(String expiresAt, Instant now, Instant subscriptionEnd, Instant maxExpiry) {
        if (expiresAt != null) {
            try {
                Instant expiry = Instant.parse(expiresAt);
                if (expiry.isAfter(now) && !expiry.isAfter(subscriptionEnd) && !expiry.isAfter(maxExpiry)) return;
            } catch (DateTimeParseException ignored) {
                // A malformed expiration must never be forwarded to the athlete.
            }
        }
        throw new ApiException(503, "STORAGE_INVALID_LINK", "Storage returned an invalid download expiration",
                "زمان انقضای لینک دانلود اعلام‌شده توسط سرویس ذخیره‌سازی نامعتبر است");
    }

    static void requireLive(SubscriptionStatus status, Instant startsAt, Instant endsAt, Instant now) {
        if (status != SubscriptionStatus.ACTIVE || startsAt == null || startsAt.isAfter(now)
                || endsAt == null || !endsAt.isAfter(now)) {
            throw inactiveSubscription();
        }
    }

    private static ApiException inactiveSubscription() {
        return new ApiException(403, "SUBSCRIPTION_NOT_ACTIVE", "Subscription is not active", "اشتراک فعال نیست");
    }
}
