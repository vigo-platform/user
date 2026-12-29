package ir.vigoapp.user.service.plan;

import ir.vigoapp.contracts.storage.v1.FileMetadata;
import ir.vigoapp.contracts.storage.v1.FilePurpose;
import ir.vigoapp.contracts.storage.v1.FileStatus;
import ir.vigoapp.contracts.storage.v1.FileVisibility;
import ir.vigoapp.contracts.storage.v1.UploadMetadata;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.AccountStatus;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.Upload;
import ir.vigoapp.user.repository.PlanSubscriptionRepository;
import ir.vigoapp.user.repository.UserRepository;
import ir.vigoapp.user.service.storage.StorageClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.UUID;

@Service
@ConditionalOnProperty(name = "app.subscription-program-upload.enabled", havingValue = "true")
public class SubscriptionProgramUploadService {
    private final PlanSubscriptionRepository subscriptions;
    private final UserRepository users;
    private final SubscriptionProgramService programs;
    private final StorageClient storage;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public SubscriptionProgramUploadService(PlanSubscriptionRepository subscriptions, UserRepository users,
                                            SubscriptionProgramService programs, StorageClient storage,
                                            JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.subscriptions = subscriptions;
        this.users = users;
        this.programs = programs;
        this.storage = storage;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(3);
    }

    public void authorizeStaging(long coachId, long subscriptionId, String service) {
        var access = subscriptions.findProgramAccessByIdAndCoachIdAndDeletedAtIsNull(subscriptionId, coachId)
                .orElseThrow(ApiException::notFound);
        SubscriptionProgramService.requireLive(access.getStatus(), access.getStartsAt(), access.getEndsAt(), Instant.now());
        programs.requireProgramPrerequisites(subscriptionId);
        serviceCode(subscriptionId, service);
    }

    private String serviceCode(long id, String requested) {
        return SubscriptionProgramService.selectService(requested,
                ProgramProgress.required(subscriptions.findRequiredServices(id).orElse(null)));
    }

    private static UploadMetadata metadata(long coachId, StagedFile file, FilePurpose purpose, UUID correlationId) {
        return UploadMetadata.newBuilder().setOwnerUserId(coachId)
                .setVisibility(FileVisibility.FILE_VISIBILITY_PRIVATE).setPurpose(purpose)
                .setOriginalFilename(file.filename()).setContentType(file.contentType())
                .setCorrelationId(correlationId.toString()).build();
    }

    public UUID uploadDocument(long coachId, StagedFile file) {
        var metadata = metadata(coachId, file, FilePurpose.INTERNAL_DOCUMENT, UUID.randomUUID());
        var stored = storage.upload(metadata, file.contents(), file.size());
        return validateUpload(stored, coachId, file, FilePurpose.INTERNAL_DOCUMENT);
    }

    public Upload upload(long coachId, long subscriptionId, StagedFile file, String service) {
        String code = serviceCode(subscriptionId, service);
        UUID correlationId = UUID.randomUUID();
        var metadata = metadata(coachId, file, FilePurpose.ATHLETE_PROGRAM, correlationId);
        try {
            // Commit the attempt before sending any metadata or bytes to Storage.
            transaction.executeWithoutResult(status -> {
                requireLockedAccess(coachId, subscriptionId);
                jdbc.update("""
                        insert into subscription_program_uploads
                            (correlation_id, subscription_id, coach_id, size_bytes, checksum_sha256)
                        values (?, ?, ?, ?, ?)
                        """, correlationId, subscriptionId, coachId, file.size(), file.checksum());
            });
            // UploadFile has no pre-commit rejection receipt. Keep OPEN for every failed RPC.
            FileMetadata stored = storage.upload(metadata, file.contents(), file.size());
            UUID fileId = validateUpload(stored, coachId, file, FilePurpose.ATHLETE_PROGRAM);
            ApiException denial;
            try {
                denial = transaction.execute(status -> bind(coachId, subscriptionId, correlationId, fileId, stored, code));
            } catch (DataAccessException | TransactionException e) {
                rememberOpenFile(correlationId, fileId);
                throw e;
            }
            if (denial != null) throw denial;
            return new Upload(fileId, code);
        } catch (DataAccessException | TransactionException e) {
            // A failed finalization leaves the committed attempt open and the UUID undisclosed.
            throw new ApiException(503, "PROGRAM_UPLOAD_UNAVAILABLE", "Could not record the program upload",
                    "ثبت بارگذاری برنامه ممکن نیست");
        }
    }

    private void rememberOpenFile(UUID correlationId, UUID fileId) {
        try {
            transaction.executeWithoutResult(status -> jdbc.update("""
                    update subscription_program_uploads set file_id = ?
                    where correlation_id = ? and state = 'OPEN' and file_id is null
                    """, fileId, correlationId));
        } catch (DataAccessException | TransactionException ignored) {
            // The initial attempt and checksum were committed before the RPC.
        }
    }

    private ApiException bind(long coachId, long subscriptionId, UUID correlationId, UUID fileId, FileMetadata stored, String code) {
        ApiException denial = null;
        try {
            requireLockedAccess(coachId, subscriptionId);
            programs.requirePostCutoverUpload(stored);
        } catch (ApiException e) {
            denial = e;
        }

        // A validated UUID is recorded even when authorization changed during the RPC.
        finishAttempt(correlationId, fileId, denial == null ? "READY" : "QUARANTINED", stored);
        int reserved = jdbc.update("""
                insert into plan_file_assignments (file_id, upload_subscription_id, service_code) values (?, ?, ?)
                on conflict do nothing
                """, fileId, subscriptionId, code);
        if (reserved == 0) {
            jdbc.update("update subscription_program_uploads set state = 'QUARANTINED' where correlation_id = ?",
                    correlationId);
            if (denial == null) denial = ApiException.conflict("PROGRAM_FILE_ALREADY_ASSIGNED");
        }
        return denial;
    }

    private void finishAttempt(UUID correlationId, UUID fileId, String state, FileMetadata stored) {
        int updated = jdbc.update("""
                update subscription_program_uploads set file_id = ?, state = ?, finished_at = clock_timestamp(),
                    original_filename = nullif(left(?, 255), ''), content_type = nullif(left(?, 255), '')
                where correlation_id = ? and state = 'OPEN'
                """, fileId, state, stored.getOriginalFilename(), stored.getContentType(), correlationId);
        if (updated != 1) throw new IllegalStateException("Program upload attempt was already finalized");
    }

    private void requireLockedAccess(long coachId, long subscriptionId) {
        var subscription = subscriptions.findByIdAndCoachId(subscriptionId, coachId).orElseThrow(ApiException::notFound);
        var coach = users.lock(coachId).orElseThrow(ApiException::forbidden);
        if (coach.getStatus() != AccountStatus.ACTIVE || coach.getRole() != Role.COACH) throw ApiException.forbidden();
        SubscriptionProgramService.requireLive(subscription.getStatus(), subscription.getStartsAt(),
                subscription.getEndsAt(), Instant.now());
        programs.requireProgramPrerequisites(subscriptionId);
    }

    private static UUID validateUpload(FileMetadata stored, long coachId, StagedFile file, FilePurpose purpose) {
        try {
            UUID id = UUID.fromString(stored.getFileId());
            if (id.toString().equals(stored.getFileId())
                    && (id.getMostSignificantBits() != 0L || id.getLeastSignificantBits() != 0L)
                    && stored.getOwnerUserId() == coachId && stored.getStatus() == FileStatus.FILE_STATUS_ACTIVE
                    && stored.getVisibility() == FileVisibility.FILE_VISIBILITY_PRIVATE
                    && stored.getPurpose() == purpose && stored.getSizeBytes() == file.size()
                    && stored.getChecksumSha256().equals(file.checksum()) && !stored.hasPublicUrl()) {
                return id;
            }
        } catch (IllegalArgumentException ignored) {
            // A malformed file ID must never be sent to the coach.
        }
        throw new ApiException(503, "STORAGE_INVALID_FILE_METADATA", "Storage returned invalid program file metadata",
                "اطلاعات فایل برنامه اعلام‌شده توسط سرویس ذخیره‌سازی نامعتبر است");
    }

    public record StagedFile(String filename, String contentType, long size, String checksum, InputStream contents)
            implements Closeable {
        @Override
        public void close() throws IOException {
            contents.close();
        }
    }
}
