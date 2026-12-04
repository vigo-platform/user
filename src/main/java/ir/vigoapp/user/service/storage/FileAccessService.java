package ir.vigoapp.user.service.storage;

import ir.vigoapp.contracts.storage.v1.FileMetadata;
import ir.vigoapp.contracts.storage.v1.FilePurpose;
import ir.vigoapp.contracts.storage.v1.FileVisibility;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.entity.CoachCertificate;
import ir.vigoapp.user.repository.CoachApplicationRepository;
import ir.vigoapp.user.repository.CoachCertificateRepository;
import ir.vigoapp.user.repository.CoachRepository;
import ir.vigoapp.user.repository.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The only place where User authorizes access to a stored file.
 *
 * <p>Rules:
 * - A public link is produced only for a PUBLIC file.
 * - A private link is produced only after the caller is proven to own the file or
 *   to be an ADMIN, and only for a file Storage reports as PRIVATE.
 * - A file id supplied by a client is never trusted alone: it must match a
 *   reference already stored against the caller's business entity. That is what
 *   blocks a user from naming somebody else's file.
 */
@Service
public class FileAccessService {
    /** Matches the multipart limit in application.yaml. */
    static final long MAX_PROFILE_IMAGE_BYTES = 20L * 1024 * 1024;

    private final StorageClient storage;
    private final CoachRepository coaches;
    private final CoachCertificateRepository certificates;
    private final CoachApplicationRepository applications;
    private final UserRepository users;

    public FileAccessService(StorageClient storage, CoachRepository coaches,
                             CoachCertificateRepository certificates,
                             CoachApplicationRepository applications, UserRepository users) {
        this.storage = storage; this.coaches = coaches; this.certificates = certificates;
        this.applications = applications; this.users = users;
    }

    /** Public profile image of an approved coach, or null when none is configured. */
    @Transactional(readOnly = true)
    public String publicProfileImageUrl(long coachId) {
        var profile = coaches.findById(coachId).orElse(null);
        if (profile == null || profile.getProfileImageFileId() == null) return null;
        FileMetadata metadata = storage.metadata(profile.getProfileImageFileId());
        if (metadata.getVisibility() != FileVisibility.FILE_VISIBILITY_PUBLIC) return null;
        // Only the reference we stored is resolved; a client cannot inject a file id here.
        return storage.publicUrl(profile.getProfileImageFileId());
    }

    /**
     * Uploads a profile image and links it to the caller's coach profile in one step.
     *
     * <p>This is the only way a browser can put an image into Storage: User accepts
     * the upload, forwards the bytes over the internal gRPC contract as PUBLIC with
     * purpose PROFILE_IMAGE, and keeps only the returned file reference. Storage is
     * never reachable from the client.
     */
    @Transactional
    public Map<String, Object> uploadProfileImage(long callerId, MultipartFile file) {
        var profile = coaches.findById(callerId).orElseThrow(ApiException::notFound);
        if (file == null || file.isEmpty())
            throw new ApiException(400, "VALIDATION_FAILED", "A file is required", "فایل الزامی است");
        if (file.getSize() > MAX_PROFILE_IMAGE_BYTES)
            throw new ApiException(413, "FILE_TOO_LARGE", "Image exceeds the size limit",
                    "حجم تصویر بیشتر از حد مجاز است");

        FileMetadata uploaded;
        try {
            uploaded = storage.upload(file.getInputStream(), callerId,
                    FileVisibility.FILE_VISIBILITY_PUBLIC, FilePurpose.PROFILE_IMAGE,
                    file.getOriginalFilename(), file.getContentType());
        } catch (java.io.IOException e) {
            throw new ApiException(400, "VALIDATION_FAILED", "File could not be read", "فایل قابل خواندن نیست");
        } catch (StorageClient.StorageUnavailableException e) {
            throw new ApiException(e.status(), e.code(), e.getMessage(), "سرویس ذخیره‌سازی در دسترس نیست");
        }

        UUID fileId = UUID.fromString(uploaded.getFileId());
        profile.setProfileImageFileId(fileId);
        coaches.saveAndFlush(profile);

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("coach_id", callerId);
        result.put("profile_image_file_id", fileId.toString());
        result.put("profile_image_url", storage.publicUrl(fileId));
        return result;
    }

    /** Links a previously uploaded PUBLIC image to the caller's own coach profile. */
    @Transactional
    public void setProfileImage(long callerId, UUID fileId) {
        var profile = coaches.findById(callerId).orElseThrow(ApiException::notFound);
        FileMetadata metadata = storage.metadata(fileId);
        if (metadata.getVisibility() != FileVisibility.FILE_VISIBILITY_PUBLIC)
            throw new ApiException(400, "FILE_NOT_PUBLIC", "Profile image must be a PUBLIC file",
                    "تصویر پروفایل باید فایل عمومی باشد");
        if (metadata.getOwnerUserId() != callerId) throw ApiException.forbidden();
        profile.setProfileImageFileId(fileId);
        coaches.saveAndFlush(profile);
    }

    /**
     * Temporary link to one of the caller's own certificate documents.
     *
     * <p>Ownership is proven through the application: the certificate belongs to
     * an application, and that application's email must match the caller's own
     * verified address. ADMIN may read any certificate.
     */
    @Transactional(readOnly = true)
    public StorageClient.TemporaryLink ownCertificateLink(long callerId, Role role, UUID fileId) {
        if (role != Role.COACH && role != Role.ADMIN) throw ApiException.forbidden();
        if (role != Role.ADMIN && !isOwnedCertificate(callerId, fileId)) throw ApiException.forbidden();
        FileMetadata metadata = storage.metadata(fileId);
        if (metadata.getVisibility() != FileVisibility.FILE_VISIBILITY_PRIVATE)
            throw new ApiException(400, "FILE_NOT_PRIVATE", "Only private documents use temporary links",
                    "فقط اسناد خصوصی لینک موقت دارند");
        return storage.privateDownloadUrl(fileId, Duration.ofMinutes(10));
    }

    private boolean isOwnedCertificate(long callerId, UUID fileId) {
        List<CoachCertificate> rows = certificates.findByFileId(fileId);
        if (rows.isEmpty()) return false;
        String callerEmail = users.findById(callerId).map(u -> u.getEmail()).orElse(null);
        if (callerEmail == null) return false;
        return rows.stream()
                .map(row -> applications.findById(row.getApplicationId()).orElse(null))
                .filter(java.util.Objects::nonNull)
                .anyMatch(application -> callerEmail.equalsIgnoreCase(application.getEmail()));
    }
}
