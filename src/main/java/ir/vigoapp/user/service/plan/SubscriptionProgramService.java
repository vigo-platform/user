package ir.vigoapp.user.service.plan;

import ir.vigoapp.user.notification.NotificationCommands;
import ir.vigoapp.contracts.storage.v1.FileMetadata;
import ir.vigoapp.contracts.storage.v1.FilePurpose;
import ir.vigoapp.contracts.storage.v1.FileStatus;
import ir.vigoapp.contracts.storage.v1.FileVisibility;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionLifecycle;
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
import ir.vigoapp.user.repository.ProgramDeliveryRepository;
import ir.vigoapp.user.repository.ProgramDeliveryRepository.LatestDelivery;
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

import static ir.vigoapp.user.dto.plan.SubscriptionProgram.DeliveryStatus.DELIVERED;
import static ir.vigoapp.user.dto.plan.SubscriptionProgram.DeliveryStatus.WAITING_FOR_PROGRAM;

@Service
@RequiredArgsConstructor
public class SubscriptionProgramService {

    private final PlanSubscriptionRepository subscriptions;
    private final PlanFileAssignmentRepository assignments;
    private final ProgramFileCatalog catalog;
    private final StorageClient storage;
    private final ProgramFileStorageEvidence evidence;
    private final ProgramDeliveryRepository deliveries;
    private final NotificationCommands notifications;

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
        boolean delivered = row.getDelivered();
        var lifecycle = SubscriptionLifecycle.of(row.getStatus(), row.getStartsAt(), row.getEndsAt(),
                row.getScheduledEndsAt(), now);
        var status = lifecycle.status();
        var required = ProgramProgress.required(row.getRequiredServices());
        var drafts = ProgramProgress.codes(row.getDraftServices());
        var published = ProgramProgress.codes(row.getPublishedServices());
        var missing = required.stream().filter(code -> !drafts.contains(code) && !published.contains(code)).toList();
        boolean eligible = live(status, row.getStartsAt(), row.getEndsAt(), now) && assessmentReady(row.getAssessmentStatus())
                && !"REQUIRED".equals(row.getBasicInfoStatus());
        boolean ready = eligible && drafts.stream().anyMatch(required::contains);
        String workflow = ProgramProgress.workflow(row, now);
        if (!delivered && ready) workflow = "READY_TO_PUBLISH";
        return new Summary(row.getSubscriptionId(), row.getAthleteId(), row.getAthleteDisplayName(),
                row.getPlanId(), row.getPlanTitle(), status, row.getStartsAt(), row.getEndsAt(),
                delivered ? DELIVERED : WAITING_FOR_PROGRAM, row.getProgramRevision() == null ? 0 : row.getProgramRevision(),
                row.getProgramAssignedAt(), row.getRosterAthleteId(), row.getAssessmentStatus(), eligible, row.getSource(),
                row.getAthleteId() != null, workflow, row.getSharedFileAvailable(), required, drafts,
                missing, published,
                ready, row.getAmount(), row.getCurrency(), row.getDurationDays(), row.getCoachNote(),
                row.getProgramSource(), row.getBasicInfoStatus(), row.getBasicInfoResponder(),
                lifecycle.scheduledEndsAt(), lifecycle.endedAt(), lifecycle.endReason(), lifecycle.canEnd());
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
        var latest = deliveries.latest(subscriptionId);
        int revision = latest.map(LatestDelivery::revision).orElse(0);
        requireProgramPrerequisites(subscriptionId);
        var detail = subscriptions.findCoachDetail(coachId, subscriptionId).orElseThrow(ApiException::notFound);
        var required = ProgramProgress.required(detail.getRequiredServices());
        var bundle = request.files() != null ? request.files()
                : List.of(new ServiceFile(selectService(null, required), request.fileId()));
        var services = new HashSet<String>();
        var ids = new HashSet<UUID>();
        for (var item : bundle) {
            selectService(item.service(), required);
            if (!services.add(item.service()) || !ids.add(item.fileId())) {
                throw new ApiException(400, "DUPLICATE_PROGRAM_FILE", "Each service needs a distinct file",
                        "برای هر خدمت یک فایل مجزا انتخاب کنید");
            }
        }
        var currentFiles = current.stream().map(f -> new ServiceFile(f.getServiceCode(), f.getFileId())).toList();
        var changes = bundle.stream().filter(item -> !currentFiles.contains(item)).toList();
        if (request.expectedRevision() != revision) {
            // Only a retry of the latest file publication can bypass optimistic locking.
            // Every file changed in that publication must be present in the retry; a
            // dynamic publication in between must never be skipped.
            boolean latestIsFile = latest.map(LatestDelivery::source).map("FILE"::equals).orElse(false);
            if (request.expectedRevision() == revision - 1 && latestIsFile && changes.isEmpty()
                    && current.stream().filter(f -> f.getRevision() == revision).allMatch(f ->
                    bundle.contains(new ServiceFile(f.getServiceCode(), f.getFileId())))) {
                return result(subscriptionId, current, required);
            }
            throw ApiException.conflict("PROGRAM_REVISION_CONFLICT");
        }
        if (changes.isEmpty()) return result(subscriptionId, current, required);

        // Lock and validate all changed bindings before publishing the delta atomically.
        // Existing current files keep their original revision and are never reassigned.
        var managed = new HashSet<UUID>();
        for (var item : changes) {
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
        for (var item : changes) {
            int changed = managed.contains(item.fileId())
                    ? assignments.publishDraft(item.fileId(), subscriptionId, revision + 1, assignedAt, item.service())
                    : assignments.assignLegacyProgram(item.fileId(), subscriptionId, revision + 1, assignedAt, item.service());
            if (changed != 1) throw ApiException.conflict("PROGRAM_FILE_ALREADY_ASSIGNED");
        }
        notifications.programPublished(subscription.getAthleteId(), revision + 1,
                changes.stream().map(ServiceFile::service).toList());
        return result(subscriptionId, assignments.latest(subscriptionId), required);
    }

    private static int revision(List<PlanFileAssignment> files) {
        return files.stream().mapToInt(PlanFileAssignment::getRevision).max().orElse(0);
    }

    private Assignment result(long id, List<PlanFileAssignment> current, List<String> required) {
        var latest = deliveries.latest(id);
        int revision = latest.map(LatestDelivery::revision).orElse(0);
        Instant time = latest.map(LatestDelivery::publishedAt).orElse(null);
        var files = current.stream().map(f -> new ServiceFile(f.getServiceCode(), f.getFileId())).toList();
        var services = deliveries.current(id).stream().map(ProgramDeliveryRepository.ServiceDelivery::service).toList();
        boolean delivered = services.containsAll(required);
        return new Assignment(id, files.size() == 1 ? files.getFirst().fileId() : null,
                delivered ? DELIVERED : WAITING_FOR_PROGRAM, revision, time, files);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Download download(long athleteId, long subscriptionId, String service) {
        var access = subscriptions.findProgramAccessByIdAndAthleteIdAndDeletedAtIsNull(subscriptionId, athleteId)
                .orElseThrow(ApiException::notFound);
        requireLive(access.getStatus(), access.getStartsAt(), access.getEndsAt(), Instant.now());
        var files = assignments.latest(subscriptionId);
        var currentDeliveries = deliveries.current(subscriptionId);
        var required = ProgramProgress.required(subscriptions.findRequiredServices(subscriptionId).orElse(null));
        if (currentDeliveries.isEmpty()) throw notAssigned();
        String code;
        if (service != null) {
            var delivery = currentDeliveries.stream().filter(d -> service.equals(d.service())).findFirst();
            if (delivery.isPresent()) {
                // A dynamic program is read through GET .../program, never through a signed file URL.
                if (!"FILE".equals(delivery.get().source())) throw sourceNotFile();
                code = service;
            } else if (required.contains(service)) {
                throw notAssigned();
            } else {
                code = selectService(service, files.stream().map(PlanFileAssignment::getServiceCode).toList());
            }
        } else {
            if (files.isEmpty()) throw sourceNotFile();
            code = selectService(null, files.stream().map(PlanFileAssignment::getServiceCode).toList());
        }
        var current = files.stream().filter(f -> code.equals(f.getServiceCode())).findFirst()
                .orElseThrow(SubscriptionProgramService::sourceNotFile);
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
        int programRevision = deliveries.latest(subscriptionId).map(LatestDelivery::revision).orElse(revision(latest));
        return new Download(subscriptionId, programRevision, code, link.url(), link.expiresAt());
    }

    private static ApiException notAssigned() {
        return new ApiException(404, "PROGRAM_NOT_ASSIGNED", "No program has been assigned",
                "برنامه‌ای اختصاص داده نشده است");
    }

    private static ApiException sourceNotFile() {
        return new ApiException(409, "PROGRAM_SOURCE_NOT_FILE",
                "The current program is delivered in the app, not as a file",
                "برنامهٔ فعلی درون برنامه ارائه می‌شود، نه به‌صورت فایل");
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
        subscriptions.findProgramAccessByIdAndCoachIdAndDeletedAtIsNull(subscriptionId, coachId).orElseThrow(ApiException::notFound);
        return catalog.list(coachId, subscriptionId, page, size);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Preview preview(long coachId, long subscriptionId, UUID fileId) {
        var access = subscriptions.findProgramAccessByIdAndCoachIdAndDeletedAtIsNull(subscriptionId, coachId).orElseThrow(ApiException::notFound);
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

    /** Shared basic-info and assessment prerequisites for both file and dynamic publication, after locking the owned live subscription. */
    public void requireProgramPrerequisites(long subscriptionId) {
        var prerequisites = subscriptions.findProgramPrerequisites(subscriptionId).orElseThrow(ApiException::notFound);
        if ("REQUIRED".equals(prerequisites.getBasicInfoStatus())) {
            throw new ApiException(409, "BASIC_INFO_REQUIRED", "Basic athlete information must be completed first",
                    "ابتدا اطلاعات پایه ورزشکار را تکمیل کنید");
        }
        var state = prerequisites.getAssessmentStatus();
        if (assessmentReady(state)) return;
        if ("REQUIRED".equals(state)) {
            throw new ApiException(409, "ASSESSMENT_REQUIRED", "The athlete must submit the assessment first",
                    "ابتدا ورزشکار باید فرم ارزیابی این اشتراک را ثبت نهایی کند");
        }
        throw new ApiException(409, "ASSESSMENT_SCOPE_UNAVAILABLE", "Assessment scope is unavailable",
                "اطلاعات لازم برای فرم ارزیابی این خرید در دسترس نیست");
    }

    private static boolean live(SubscriptionStatus status, Instant startsAt, Instant endsAt, Instant now) {
        return SubscriptionLifecycle.isLive(status, startsAt, endsAt, now);
    }

    public static void requireLive(SubscriptionStatus status, Instant startsAt, Instant endsAt, Instant now) {
        if (!live(status, startsAt, endsAt, now)) throw PrivateFileLinks.inactiveSubscription();
    }
}
