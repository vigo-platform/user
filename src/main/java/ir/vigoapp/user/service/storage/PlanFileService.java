package ir.vigoapp.user.service.storage;

import ir.vigoapp.contracts.storage.v1.FileMetadata;
import ir.vigoapp.contracts.storage.v1.FileVisibility;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import ir.vigoapp.user.entity.plan.CoachPlan;
import ir.vigoapp.user.repository.CoachPlanRepository;
import ir.vigoapp.user.repository.PlanSubscriptionRepository;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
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

    /** Owner coach attaches a PRIVATE file to their own plan. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void attach(long callerId, long planId, UUID fileId) {
        CoachPlan plan = plans.findById(planId).orElseThrow(ApiException::notFound);
        if (!plan.getCoachId().equals(callerId)) throw ApiException.forbidden();
        FileMetadata metadata = storage.metadata(fileId);
        if (metadata.getVisibility() != FileVisibility.FILE_VISIBILITY_PRIVATE)
            throw new ApiException(400, "FILE_NOT_PRIVATE", "A plan document must be a PRIVATE file",
                    "سند پلن باید فایل خصوصی باشد");
        if (metadata.getOwnerUserId() != callerId) throw ApiException.forbidden();
        evidence.record(fileId, callerId, metadata);
        plan.setFileId(fileId);
        try {
            plans.saveAndFlush(plan);
        } catch (DataIntegrityViolationException failure) {
            if (failure.getCause() instanceof ConstraintViolationException violation
                    && "plan_file_assignments_shared_scope_check".equals(violation.getConstraintName())) {
                throw ApiException.conflict("PROGRAM_FILE_ALREADY_ASSIGNED");
            }
            throw failure;
        }
    }

    /**
     * Temporary link for whoever may read this plan document:
     * the owning coach, an ADMIN, or an athlete with a live subscription.
     */
    @Transactional(readOnly = true)
    public StorageClient.TemporaryLink downloadLink(long callerId, Role role, long planId) {
        CoachPlan plan = plans.findById(planId).orElseThrow(ApiException::notFound);
        if (plan.getFileId() == null)
            throw new ApiException(404, "PLAN_FILE_MISSING", "This plan has no document",
                    "این پلن سند ندارد");

        boolean allowed = role == Role.ADMIN
                || (role == Role.COACH && plan.getCoachId().equals(callerId))
                || (role == Role.ATHLETE && subscriptions.hasActiveSubscription(
                        planId, callerId, SubscriptionStatus.ACTIVE, Instant.now()));
        if (!allowed) throw ApiException.forbidden();

        FileMetadata metadata = storage.metadata(plan.getFileId());
        if (metadata.getVisibility() != FileVisibility.FILE_VISIBILITY_PRIVATE)
            throw new ApiException(400, "FILE_NOT_PRIVATE", "Only private documents use temporary links",
                    "فقط اسناد خصوصی لینک موقت دارند");
        return storage.privateDownloadUrl(plan.getFileId(), Duration.ofMinutes(10));
    }
}
