package ir.vigoapp.user.service.storage;

import ir.vigoapp.contracts.storage.v1.FileMetadata;
import ir.vigoapp.contracts.storage.v1.FilePurpose;
import ir.vigoapp.contracts.storage.v1.FileVisibility;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.entity.CoachApplication;
import ir.vigoapp.user.entity.CoachCertificate;
import ir.vigoapp.user.entity.CoachProfile;
import ir.vigoapp.user.entity.UserAccount;
import ir.vigoapp.user.repository.CoachApplicationRepository;
import ir.vigoapp.user.repository.CoachCertificateRepository;
import ir.vigoapp.user.repository.CoachRepository;
import ir.vigoapp.user.repository.UserRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/** Business authorization stays in User: Storage never decides who may read a file. */
class FileAccessServiceTest {
    final StorageClient storage = mock(StorageClient.class);
    final CoachRepository coaches = mock(CoachRepository.class);
    final CoachCertificateRepository certificates = mock(CoachCertificateRepository.class);
    final CoachApplicationRepository applications = mock(CoachApplicationRepository.class);
    final UserRepository users = mock(UserRepository.class);
    final FileAccessService service = new FileAccessService(storage, coaches, certificates, applications, users);

    static final long COACH_ID = 7L;
    static final UUID FILE = UUID.randomUUID();

    private static FileMetadata metadata(FileVisibility visibility, long owner) {
        return FileMetadata.newBuilder().setFileId(FILE.toString()).setOwnerUserId(owner)
                .setVisibility(visibility).setStatus(ir.vigoapp.contracts.storage.v1.FileStatus.FILE_STATUS_ACTIVE).build();
    }

    @Test
    void publicCardUrlOnlyForPublicFile() {
        var profile = new CoachProfile();
        profile.setUserId(COACH_ID);
        profile.setProfileImageFileId(FILE);
        when(coaches.findById(COACH_ID)).thenReturn(Optional.of(profile));
        when(storage.metadata(FILE)).thenReturn(metadata(FileVisibility.FILE_VISIBILITY_PUBLIC, COACH_ID));
        when(storage.publicUrl(FILE)).thenReturn("https://cdn.example/abc");

        assertThat(service.publicProfileImageUrl(COACH_ID)).isEqualTo("https://cdn.example/abc");

        clearInvocations(storage);
        when(storage.metadata(FILE)).thenReturn(metadata(FileVisibility.FILE_VISIBILITY_PRIVATE, COACH_ID));
        assertThat(service.publicProfileImageUrl(COACH_ID)).isNull();
        verify(storage, never()).publicUrl(FILE);
    }

    @Test
    void profileImageMustBePublicAndOwnedByCaller() {
        var profile = new CoachProfile();
        profile.setUserId(COACH_ID);
        when(coaches.findById(COACH_ID)).thenReturn(Optional.of(profile));

        when(storage.metadata(FILE)).thenReturn(metadata(FileVisibility.FILE_VISIBILITY_PRIVATE, COACH_ID));
        assertThatThrownBy(() -> service.setProfileImage(COACH_ID, FILE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("FILE_NOT_PUBLIC"));

        when(storage.metadata(FILE)).thenReturn(metadata(FileVisibility.FILE_VISIBILITY_PUBLIC, COACH_ID + 1));
        assertThatThrownBy(() -> service.setProfileImage(COACH_ID, FILE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status).isEqualTo(403));

        when(storage.metadata(FILE)).thenReturn(metadata(FileVisibility.FILE_VISIBILITY_PUBLIC, COACH_ID));
        service.setProfileImage(COACH_ID, FILE);
        assertThat(profile.getProfileImageFileId()).isEqualTo(FILE);
    }

    @Test
    void arbitraryFileIdCannotBeExchangedForADownloadLink() {
        when(certificates.findByFileId(FILE)).thenReturn(List.of());
        assertThatThrownBy(() -> service.ownCertificateLink(COACH_ID, Role.COACH, FILE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status).isEqualTo(403));
        verify(storage, never()).privateDownloadUrl(any(), any());
    }

    @Test
    void anotherApplicantsCertificateIsDenied() {
        UUID applicationId = UUID.randomUUID();
        var certificate = new CoachCertificate();
        certificate.setFileId(FILE);
        certificate.setApplicationId(applicationId);
        when(certificates.findByFileId(FILE)).thenReturn(List.of(certificate));

        var application = new CoachApplication();
        application.setId(applicationId);
        application.setEmail("someone-else@example.com");
        when(applications.findById(applicationId)).thenReturn(Optional.of(application));

        var caller = new UserAccount();
        caller.setId(COACH_ID);
        caller.setEmail("caller@example.com");
        when(users.findById(COACH_ID)).thenReturn(Optional.of(caller));

        assertThatThrownBy(() -> service.ownCertificateLink(COACH_ID, Role.COACH, FILE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status).isEqualTo(403));
    }

    @Test
    void ownerGetsShortLivedLinkForPrivateCertificate() {
        UUID applicationId = UUID.randomUUID();
        var certificate = new CoachCertificate();
        certificate.setFileId(FILE);
        certificate.setApplicationId(applicationId);
        when(certificates.findByFileId(FILE)).thenReturn(List.of(certificate));

        var application = new CoachApplication();
        application.setId(applicationId);
        application.setEmail("coach@example.com");
        when(applications.findById(applicationId)).thenReturn(Optional.of(application));

        var caller = new UserAccount();
        caller.setId(COACH_ID);
        caller.setEmail("COACH@example.com");
        when(users.findById(COACH_ID)).thenReturn(Optional.of(caller));

        when(storage.metadata(FILE)).thenReturn(metadata(FileVisibility.FILE_VISIBILITY_PRIVATE, COACH_ID));
        when(storage.privateDownloadUrl(eq(FILE), any())).thenReturn(new StorageClient.TemporaryLink("https://signed", "2026-11-28T10:10:00Z"));

        assertThat(service.ownCertificateLink(COACH_ID, Role.COACH, FILE).url()).isEqualTo("https://signed");
    }

    @Test
    void publicFileIsNeverServedThroughAPrivateLink() {
        UUID applicationId = UUID.randomUUID();
        var certificate = new CoachCertificate();
        certificate.setFileId(FILE);
        certificate.setApplicationId(applicationId);
        when(certificates.findByFileId(FILE)).thenReturn(List.of(certificate));
        var application = new CoachApplication();
        application.setId(applicationId);
        application.setEmail("coach@example.com");
        when(applications.findById(applicationId)).thenReturn(Optional.of(application));
        var caller = new UserAccount();
        caller.setId(COACH_ID);
        caller.setEmail("coach@example.com");
        when(users.findById(COACH_ID)).thenReturn(Optional.of(caller));
        when(storage.metadata(FILE)).thenReturn(metadata(FileVisibility.FILE_VISIBILITY_PUBLIC, COACH_ID));

        assertThatThrownBy(() -> service.ownCertificateLink(COACH_ID, Role.COACH, FILE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("FILE_NOT_PRIVATE"));
    }

    // ── Browser-facing profile image upload ────────────────────────────────

    @Test
    void uploadProfileImageForwardsBytesAsPublicProfileImageAndLinksIt() throws Exception {
        var profile = new CoachProfile();
        profile.setUserId(COACH_ID);
        when(coaches.findById(COACH_ID)).thenReturn(Optional.of(profile));
        when(storage.upload(any(), eq(COACH_ID), eq(FileVisibility.FILE_VISIBILITY_PUBLIC),
                eq(FilePurpose.PROFILE_IMAGE), eq("avatar.png"), eq("image/png")))
                .thenReturn(FileMetadata.newBuilder().setFileId(FILE.toString()).setOwnerUserId(COACH_ID)
                        .setVisibility(FileVisibility.FILE_VISIBILITY_PUBLIC).build());
        when(storage.publicUrl(FILE)).thenReturn("https://cdn.example/avatar");

        var file = new org.springframework.mock.web.MockMultipartFile(
                "file", "avatar.png", "image/png", new byte[]{1, 2, 3});
        var result = service.uploadProfileImage(COACH_ID, file);

        assertThat(result).containsEntry("profile_image_file_id", FILE.toString())
                .containsEntry("profile_image_url", "https://cdn.example/avatar");
        assertThat(profile.getProfileImageFileId()).isEqualTo(FILE);
        verify(coaches).saveAndFlush(profile);
    }

    @Test
    void emptyOrOversizedUploadIsRejectedBeforeCallingStorage() {
        var profile = new CoachProfile();
        profile.setUserId(COACH_ID);
        when(coaches.findById(COACH_ID)).thenReturn(Optional.of(profile));

        var empty = new org.springframework.mock.web.MockMultipartFile("file", "a.png", "image/png", new byte[0]);
        assertThatThrownBy(() -> service.uploadProfileImage(COACH_ID, empty))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status).isEqualTo(400));

        var huge = org.mockito.Mockito.mock(org.springframework.web.multipart.MultipartFile.class);
        when(huge.isEmpty()).thenReturn(false);
        when(huge.getSize()).thenReturn(FileAccessService.MAX_PROFILE_IMAGE_BYTES + 1);
        assertThatThrownBy(() -> service.uploadProfileImage(COACH_ID, huge))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status).isEqualTo(413));

        verify(storage, never()).upload(any(), anyLong(), any(), any(), any(), any());
    }

    @Test
    void callerWithoutACoachProfileCannotUpload() {
        when(coaches.findById(COACH_ID)).thenReturn(Optional.empty());
        var file = new org.springframework.mock.web.MockMultipartFile("file", "a.png", "image/png", new byte[]{1});
        assertThatThrownBy(() -> service.uploadProfileImage(COACH_ID, file))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status).isEqualTo(404));
        verify(storage, never()).upload(any(), anyLong(), any(), any(), any(), any());
    }
}
