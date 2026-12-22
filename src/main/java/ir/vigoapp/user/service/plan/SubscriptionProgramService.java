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
import ir.vigoapp.user.dto.plan.SubscriptionProgram.LatestProgram;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Summary;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Preview;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.ProgramFile;
import ir.vigoapp.user.repository.ProgramFileCatalog;
import ir.vigoapp.user.service.storage.PrivateFileLinks;
import ir.vigoapp.user.repository.PlanFileAssignmentRepository;
import ir.vigoapp.user.repository.PlanSubscriptionRepository;
import ir.vigoapp.user.service.storage.ProgramFileStorageEvidence;
import ir.vigoapp.user.service.storage.StorageClient;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.List;
import java.util.HashSet;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.ServiceFile;
import ir.vigoapp.user.entity.plan.subscription.PlanFileAssignment;
import ir.vigoapp.user.repository.PlanSubscriptionRepository.CoachSubscription;
import ir.vigoapp.user.repository.CoachPlanRepository;

import static ir.vigoapp.user.dto.plan.SubscriptionProgram.DeliveryStatus.DELIVERED;
import static ir.vigoapp.user.dto.plan.SubscriptionProgram.DeliveryStatus.WAITING_FOR_PROGRAM;

@Service
@RequiredArgsConstructor
public class SubscriptionProgramService {

    private final PlanSubscriptionRepository subscriptions;
    private final PlanFileAssignmentRepository assignments;
    private final ProgramFileCatalog catalog;
    private final CoachPlanRepository plans;
    private final StorageClient storage;
    private final ProgramFileStorageEvidence evidence;

    @Transactional(readOnly = true)
    public Views.Paged<Summary> list(long coachId, Long rosterAthleteId, Boolean deliveredFilter, int page, int size) {
        if ((long) page * size > Integer.MAX_VALUE) throw new IllegalArgumentException("Page offset is too large");
        Instant now = Instant.now();
        return Views.page(subscriptions.findCoachSubscriptions(coachId, rosterAthleteId, deliveredFilter,
                PageRequest.of(page, size)), row -> summary(row, now));
    }

    @Transactional(readOnly = true)
    public Summary detail(long coachId, long id) {
        return summary(subscriptions.findCoachDetail(coachId, id).orElseThrow(ApiException::notFound), Instant.now());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LatestProgram latestPublished(long coachId, long rosterAthleteId) {
        return subscriptions.findLatestPublishedForRoster(coachId, rosterAthleteId)
                .map(row -> new LatestProgram(summary(row, Instant.now()),
                        assignments.latest(row.getSubscriptionId()).stream()
                                .map(file -> new ServiceFile(file.getServiceCode(), file.getFileId())).toList()))
                .orElse(null);
    }

    static Summary summary(CoachSubscription row, Instant now) {
        boolean delivered = row.getProgramRevision() != null;
        var status = row.getStatus();
        if (status == SubscriptionStatus.ACTIVE && row.getEndsAt() != null && !row.getEndsAt().isAfter(now)) {
            status = SubscriptionStatus.EXPIRED;
        }
        var required = ProgramProgress.required(row.getRequiredServices());
        var drafts = ProgramProgress.codes(row.getDraftServices());
        var missing = required.stream().filter(code -> !drafts.contains(code)).toList();
        boolean eligible = live(status, row.getStartsAt(), row.getEndsAt(), now) && assessmentReady(row.getAssessmentStatus());
        boolean ready = eligible && missing.isEmpty() && (row.getSharedFileAvailable() || !requiresShared(row));
        String workflow = ProgramProgress.workflow(row, now);
        if (!delivered && eligible && !drafts.isEmpty()) {
            workflow = ready ? "READY_TO_PUBLISH" : missing.isEmpty() ? "WAITING_FOR_PLAN_FILE" : "PROGRAM_DRAFT";
        }
        return new Summary(row.getSubscriptionId(), row.getAthleteId(), row.getAthleteDisplayName(),
                row.getPlanId(), row.getPlanTitle(), status, row.getStartsAt(), row.getEndsAt(),
                delivered ? DELIVERED : WAITING_FOR_PROGRAM, delivered ? row.getProgramRevision() : 0,
                row.getProgramAssignedAt(), row.getRosterAthleteId(), row.getAssessmentStatus(), eligible, row.getSource(),
                row.getAthleteId() != null, workflow, row.getSharedFileAvailable(), required, drafts,
                delivered && drafts.isEmpty() ? List.of() : missing, ProgramProgress.codes(row.getPublishedServices()),
                ready, row.getAmount(), row.getCurrency(), row.getDurationDays(), row.getCoachNote());
    }

    private static boolean requiresShared(CoachSubscription row) {
        return row.getRequiredServices() != null || !"LEGACY".equals(row.getSource());
    }

    static String selectService(String requested, List<String> services) {
        if (requested == null && services.size() == 1) return services.getFirst();
        if (requested == null || requested.isBlank()) {
            throw new ApiException(400, "PROGRAM_SERVICE_REQUIRED", "Select a service for this file",
                    "خدمت مربوط به فایل را مشخص کنید");
        }
        if (!services.contains(requested)) {
            throw new ApiException(400, "PROGRAM_SERVICE_INVALID", "Service is not available on this plan",
                    "این خدمت برای برنامه انتخاب‌شده وجود ندارد");
        }
        return requested;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Assignment assign(long coachId, long subscriptionId, AssignmentRequest request) {
        var subscription = subscriptions.findByIdAndCoachId(subscriptionId, coachId).orElseThrow(ApiException::notFound);
        requireLive(subscription.getStatus(), subscription.getStartsAt(), subscription.getEndsAt(), Instant.now());
        if ((request.files() == null) == (request.fileId() == null)) {
            throw new ApiException(400, "VALIDATION_FAILED", "Specify either files or file_id",
                    "فهرست فایل‌ها یا شناسهٔ یک فایل را وارد کنید");
        }
        var current = assignments.latest(subscriptionId);
        int revision = current.isEmpty() ? 0 : current.getFirst().getRevision();
        if (!current.isEmpty() && replay(current, request)) {
            return result(subscriptionId, revision, current.getFirst().getAssignedAt(),
                    current.stream().map(f -> new ServiceFile(f.getServiceCode(), f.getFileId())).toList());
        }
        requireAssessment(subscriptionId);
        if (request.expectedRevision() != revision) throw ApiException.conflict("PROGRAM_REVISION_CONFLICT");
        var detail = subscriptions.findCoachDetail(coachId, subscriptionId).orElseThrow(ApiException::notFound);
        var required = ProgramProgress.required(detail.getRequiredServices());
        var bundle = request.files() != null ? request.files()
                : List.of(new ServiceFile(required.getFirst(), request.fileId()));
        var services = new HashSet<String>();
        var ids = new HashSet<UUID>();
        for (var item : bundle) {
            selectService(item.service(), required);
            if (!services.add(item.service()) || !ids.add(item.fileId())) {
                throw new ApiException(400, "DUPLICATE_PROGRAM_FILE", "Each service needs a distinct file",
                        "برای هر خدمت یک فایل مجزا انتخاب کنید");
            }
        }
        if (!services.containsAll(required)) {
            throw new ApiException(409, "PROGRAM_FILES_INCOMPLETE", "Upload all required service files",
                    "فایل همهٔ خدمات این پلن باید قبل از انتشار انتخاب شوند");
        }
        if (requiresShared(detail)) {
            var plan = plans.lockForPurchase(subscription.getPlanId()).orElseThrow(ApiException::notFound);
            if (plan.getFileId() == null) throw new ApiException(409, "PLAN_FILE_REQUIRED",
                    "Attach the shared plan document before publishing", "ابتدا سند مشترک پلن را بارگذاری کنید");
        }

        // All bindings share one transaction and one revision. No partial publication is visible.
        var managed = new HashSet<UUID>();
        for (var item : bundle) {
            UUID id = item.fileId();
            if (catalog.isManagedDraft(coachId, subscriptionId, id, item.service())) managed.add(id);
            else if (!ProgramProgress.LEGACY.equals(item.service())) {
                throw new ApiException(409, "PROGRAM_DRAFT_REQUIRED", "Select a draft of this subscription",
                        "فایل باید از پیش‌نویس‌های همین اشتراک انتخاب شود");
            }
            var file = requirePrivateProgram(id, coachId);
            requirePostCutoverUpload(file);
            if (!managed.contains(id)) evidence.record(id, coachId, file);
        }
        var assignedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        requireLive(subscription.getStatus(), subscription.getStartsAt(), subscription.getEndsAt(), assignedAt);
        for (var item : bundle) {
            int changed = managed.contains(item.fileId())
                    ? assignments.publishDraft(item.fileId(), subscriptionId, revision + 1, assignedAt, item.service())
                    : assignments.assignLegacyProgram(item.fileId(), subscriptionId, revision + 1, assignedAt, item.service());
            if (changed != 1) throw ApiException.conflict("PROGRAM_FILE_ALREADY_ASSIGNED");
        }
        return result(subscriptionId, revision + 1, assignedAt, bundle);
    }

    private static boolean replay(List<PlanFileAssignment> current, AssignmentRequest request) {
        if (request.fileId() != null) return current.size() == 1 && current.getFirst().getFileId().equals(request.fileId());
        return request.files().size() == current.size() && current.stream().allMatch(f ->
                request.files().contains(new ServiceFile(f.getServiceCode(), f.getFileId())));
    }

    private static Assignment result(long id, int revision, Instant time, List<ServiceFile> files) {
        return new Assignment(id, files.size() == 1 ? files.getFirst().fileId() : null, DELIVERED, revision, time,
                files.stream().sorted(java.util.Comparator.comparing(ServiceFile::service)).toList());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Download download(long athleteId, long subscriptionId, String service) {
        var access = subscriptions.findProgramAccessByIdAndAthleteId(subscriptionId, athleteId)
                .orElseThrow(ApiException::notFound);
        requireLive(access.getStatus(), access.getStartsAt(), access.getEndsAt(), Instant.now());
        var files = assignments.latest(subscriptionId);
        if (files.isEmpty()) throw new ApiException(404, "PROGRAM_NOT_ASSIGNED", "No program has been assigned",
                "برنامه‌ای اختصاص داده نشده است");
        String code = selectService(service, files.stream().map(PlanFileAssignment::getServiceCode).toList());
        var current = files.stream().filter(f -> code.equals(f.getServiceCode())).findFirst().orElseThrow();
        requirePrivateProgram(current.getFileId(), access.getCoachId());
        var ttl = PrivateFileLinks.lifetime(access.getEndsAt());
        var link = storage.privateDownloadUrl(current.getFileId(), ttl);
        Instant responseReceivedAt = Instant.now();

        var subscription = subscriptions.findByIdAndAthleteId(subscriptionId, athleteId).orElseThrow(ApiException::notFound);
        var latest = assignments.latest(subscriptionId);
        requireLive(subscription.getStatus(), subscription.getStartsAt(), subscription.getEndsAt(), Instant.now());
        if (subscription.getCoachId().longValue() != access.getCoachId()
                || latest.stream().noneMatch(f -> f.getFileId().equals(current.getFileId()))) {
            throw ApiException.conflict("PROGRAM_REVISION_CONFLICT");
        }
        PrivateFileLinks.validate(link, subscription.getEndsAt(), responseReceivedAt.plus(ttl));
        return new Download(subscriptionId, current.getRevision(), code, link.url(), link.expiresAt());
    }

    private FileMetadata requirePrivateProgram(UUID fileId, long coachId) {
        var file = storage.metadata(fileId);
        if (!fileId.toString().equals(file.getFileId()) || file.hasPublicUrl()) {
            throw new ApiException(503, "STORAGE_INVALID_FILE_METADATA", "Invalid private file metadata",
                    "اطلاعات فایل خصوصی نامعتبر است");
        }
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

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Views.Paged<ProgramFile> files(long coachId, long subscriptionId, int page, int size) {
        subscriptions.findProgramAccessByIdAndCoachId(subscriptionId, coachId).orElseThrow(ApiException::notFound);
        return catalog.list(coachId, subscriptionId, page, size);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Preview preview(long coachId, long subscriptionId, UUID fileId) {
        var access = subscriptions.findProgramAccessByIdAndCoachId(subscriptionId, coachId).orElseThrow(ApiException::notFound);
        requireLive(access.getStatus(), access.getStartsAt(), access.getEndsAt(), Instant.now());
        catalog.requireVisible(coachId, subscriptionId, fileId);
        requirePrivateProgram(fileId, coachId);
        var ttl = PrivateFileLinks.lifetime(access.getEndsAt());
        var link = storage.privateDownloadUrl(fileId, ttl);
        Instant limit = Instant.now().plus(ttl);
        var subscription = subscriptions.findByIdAndCoachId(subscriptionId, coachId).orElseThrow(ApiException::notFound);
        requireLive(subscription.getStatus(), subscription.getStartsAt(), subscription.getEndsAt(), Instant.now());
        catalog.requireVisible(coachId, subscriptionId, fileId);
        PrivateFileLinks.validate(link, subscription.getEndsAt(), limit);
        return new Preview(fileId, link.url(), link.expiresAt());
    }

    public void deleteDraft(long coachId, long subscriptionId, UUID fileId) {
        if (catalog.beginDelete(coachId, subscriptionId, fileId)) {
            storage.deleteProgram(fileId, coachId);
            catalog.finishDelete(fileId);
        }
    }

    private static boolean assessmentReady(String status) {
        return "SUBMITTED".equals(status) || "NOT_REQUIRED".equals(status);
    }

    void requireAssessment(long subscriptionId) {
        var state = subscriptions.findAssessmentStatus(subscriptionId).orElseThrow(ApiException::notFound);
        if (assessmentReady(state)) return;
        if ("REQUIRED".equals(state)) {
            throw new ApiException(409, "ASSESSMENT_REQUIRED", "The athlete must submit the assessment first",
                    "ابتدا ورزشکار باید فرم ارزیابی این اشتراک را ثبت نهایی کند");
        }
        throw new ApiException(409, "ASSESSMENT_SCOPE_UNAVAILABLE", "Assessment scope is unavailable",
                "اطلاعات لازم برای فرم ارزیابی این خرید در دسترس نیست");
    }

    private static boolean live(SubscriptionStatus status, Instant startsAt, Instant endsAt, Instant now) {
        return status == SubscriptionStatus.ACTIVE && startsAt != null && !startsAt.isAfter(now)
                && endsAt != null && endsAt.isAfter(now);
    }

    static void requireLive(SubscriptionStatus status, Instant startsAt, Instant endsAt, Instant now) {
        if (!live(status, startsAt, endsAt, now)) throw PrivateFileLinks.inactiveSubscription();
    }
}
