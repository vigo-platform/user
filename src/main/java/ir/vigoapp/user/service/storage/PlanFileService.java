package ir.vigoapp.user.service.storage;

import ir.vigoapp.contracts.storage.v1.FileMetadata;
import ir.vigoapp.contracts.storage.v1.FileStatus;
import ir.vigoapp.contracts.storage.v1.FilePurpose;
import ir.vigoapp.contracts.storage.v1.FileVisibility;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.entity.plan.CoachPlan;
import ir.vigoapp.user.repository.CoachPlanRepository;
import ir.vigoapp.user.repository.PlanSubscriptionRepository;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Plan document access.
 *
 * <p>This is the flow the sprint requires: the athlete asks User for the plan
 * file, User checks the subscription, and only then does User ask Storage for a
 * temporary URL. Storage never decides who is subscribed.
 */
@Service
public class PlanFileService {
    private final CoachPlanRepository plans;
    private final PlanSubscriptionRepository subscriptions;
    private final StorageClient storage;
    private final ProgramFileStorageEvidence evidence;

    public PlanFileService(CoachPlanRepository plans, PlanSubscriptionRepository subscriptions, StorageClient storage,
                           ProgramFileStorageEvidence evidence) {
        this.plans = plans;
        this.subscriptions = subscriptions;
        this.storage = storage;
        this.evidence = evidence;
    }

    public void requireOwner(long coachId, long planId) {
        plans.findByCoachIdAndId(coachId, planId).orElseThrow(ApiException::notFound);
    }

    /** Detach only the file the coach saw. Other plans may still refer to the same UUID. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void detach(long coachId, long planId, UUID expectedFileId) {
        var plan = plans.lock(planId).orElseThrow(ApiException::notFound);
        if (!plan.getCoachId().equals(coachId)) throw ApiException.forbidden();
        if (plan.getFileId() == null) return;
        if (!plan.getFileId().equals(expectedFileId)) throw ApiException.conflict("PLAN_FILE_CHANGED");
        if (subscriptions.needsSharedDocument(planId, Instant.now())) {
            throw new ApiException(409, "PLAN_FILE_IN_USE", "Replace the shared document instead of detaching it",
                    "این سند برای برنامهٔ منتشرشده لازم است. سند جدید را جایگزین کنید");
        }
        plan.setFileId(null);
    }

    /** Owner coach attaches a PRIVATE file to their own plan. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void attach(long callerId, long planId, UUID fileId) {
        CoachPlan plan = plans.lock(planId).orElseThrow(ApiException::notFound);
        if (!plan.getCoachId().equals(callerId)) throw ApiException.forbidden();
        FileMetadata metadata = requireDocument(fileId, callerId);
        if (metadata.getPurpose() == FilePurpose.ATHLETE_PROGRAM) {
            throw ApiException.conflict("PROGRAM_FILE_ALREADY_ASSIGNED");
        }
        if (metadata.getPurpose() != FilePurpose.INTERNAL_DOCUMENT) throw ApiException.forbidden();
        evidence.record(fileId, callerId, metadata);
        plan.setFileId(fileId);
        try {
            plans.saveAndFlush(plan);
        } catch (DataIntegrityViolationException failure) {
            if (failure.getCause() instanceof ConstraintViolationException violation
                    && ("plan_file_assignments_shared_scope_check".equals(violation.getConstraintName())
                        || "plan_file_assignments_upload_scope_check".equals(violation.getConstraintName()))) {
                throw ApiException.conflict("PROGRAM_FILE_ALREADY_ASSIGNED");
            }
            throw failure;
        }
    }

    /**
     * Temporary link for whoever may read this plan document:
     * the owning coach, an ADMIN, or an athlete with a live subscription.
     */
    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public StorageClient.TemporaryLink downloadLink(long callerId, Role role, long planId) {
        CoachPlan plan = plans.findById(planId).orElseThrow(ApiException::notFound);
        if (plan.getFileId() == null)
            throw new ApiException(404, "PLAN_FILE_MISSING", "This plan has no document",
                    "این پلن سند ندارد");

        Instant end = null;
        if (role == Role.ATHLETE) {
            end = subscriptions.findLivePlanEnd(planId, callerId, Instant.now()).orElseThrow(ApiException::forbidden);
        } else if (role != Role.ADMIN && !(role == Role.COACH && plan.getCoachId().equals(callerId))) {
            throw ApiException.forbidden();
        }

        // Existing shared references predate strict purpose validation on new attachments.
        requireDocument(plan.getFileId(), plan.getCoachId());
        var ttl = PrivateFileLinks.lifetime(end);
        var link = storage.privateDownloadUrl(plan.getFileId(), ttl);
        Instant limit = Instant.now().plus(ttl);
        if (role == Role.ATHLETE) {
            end = subscriptions.findLivePlanEnd(planId, callerId, Instant.now()).orElseThrow(ApiException::forbidden);
        }
        // A second findById would return the same managed entity even after a concurrent detach.
        if (!plans.existsByIdAndCoachIdAndFileId(planId, plan.getCoachId(), plan.getFileId())) {
            throw ApiException.conflict("PLAN_FILE_CHANGED");
        }
        PrivateFileLinks.validate(link, end, limit);
        return link;
    }

    private FileMetadata requireDocument(UUID fileId, long owner) {
        FileMetadata file = storage.metadata(fileId);
        if (!fileId.toString().equals(file.getFileId()) || file.getStatus() != FileStatus.FILE_STATUS_ACTIVE) {
            throw new ApiException(404, "STORAGE_NOT_FOUND", "File not found", "فایل یافت نشد");
        }
        if (file.getOwnerUserId() != owner || file.getPurpose() == FilePurpose.COACH_CERTIFICATE
                || file.getPurpose() == FilePurpose.PROFILE_IMAGE) throw ApiException.forbidden();
        if (file.getVisibility() != FileVisibility.FILE_VISIBILITY_PRIVATE || file.hasPublicUrl()) {
            throw new ApiException(400, "FILE_NOT_PRIVATE", "A plan document must be a PRIVATE file",
                    "سند پلن باید فایل خصوصی باشد");
        }
        return file;
    }
}
