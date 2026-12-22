package ir.vigoapp.user.service.storage;

import ir.vigoapp.contracts.storage.v1.FileMetadata;
import ir.vigoapp.contracts.storage.v1.FileVisibility;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.contracts.storage.v1.FilePurpose;
import ir.vigoapp.user.entity.plan.CoachPlan;
import ir.vigoapp.user.repository.CoachPlanRepository;
import ir.vigoapp.user.repository.PlanSubscriptionRepository;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** The athlete reaches a plan document only through User, and only while subscribed. */
class PlanFileServiceTest {
    final CoachPlanRepository plans = mock(CoachPlanRepository.class);
    final PlanSubscriptionRepository subscriptions = mock(PlanSubscriptionRepository.class);
    final StorageClient storage = mock(StorageClient.class);
    final PlanFileService service = new PlanFileService(plans, subscriptions, storage, mock(ProgramFileStorageEvidence.class));

    static final long PLAN = 10L;
    static final long COACH = 3L;
    static final long ATHLETE = 5L;
    static final UUID FILE = UUID.randomUUID();

    private CoachPlan plan(UUID fileId) {
        var plan = new CoachPlan() { };
        plan.setId(PLAN);
        // coachId is a read-only mirrored column, so it is set directly for the test.
        org.springframework.test.util.ReflectionTestUtils.setField(plan, "coachId", COACH);
        plan.setFileId(fileId);
        return plan;
    }

    private static FileMetadata metadata(FileVisibility visibility, long owner) {
        return FileMetadata.newBuilder().setFileId(FILE.toString()).setOwnerUserId(owner)
                .setVisibility(visibility).setPurpose(FilePurpose.INTERNAL_DOCUMENT).setStatus(ir.vigoapp.contracts.storage.v1.FileStatus.FILE_STATUS_ACTIVE).build();
    }

    @Test
    void subscribedAthleteGetsATemporaryLink() {
        when(plans.existsByIdAndCoachIdAndFileId(PLAN, COACH, FILE)).thenReturn(true);
        when(plans.findById(PLAN)).thenReturn(Optional.of(plan(FILE)));
        when(subscriptions.findLivePlanEnd(eq(PLAN), eq(ATHLETE), any(Instant.class)))
                .thenReturn(Optional.of(Instant.now().plusSeconds(1200)));
        when(storage.metadata(FILE)).thenReturn(metadata(FileVisibility.FILE_VISIBILITY_PRIVATE, COACH));
        when(storage.privateDownloadUrl(eq(FILE), any())).thenReturn(new StorageClient.TemporaryLink("https://signed", Instant.now().plusSeconds(500).toString()));

        assertThat(service.downloadLink(ATHLETE, Role.ATHLETE, PLAN).url()).isEqualTo("https://signed");
    }

    @Test
    void documentReplacedWhileSigningDoesNotReturnTheOldLink() {
        when(plans.findById(PLAN)).thenReturn(Optional.of(plan(FILE)));
        when(storage.metadata(FILE)).thenReturn(metadata(FileVisibility.FILE_VISIBILITY_PRIVATE, COACH));
        when(storage.privateDownloadUrl(eq(FILE), any())).thenReturn(
                new StorageClient.TemporaryLink("https://signed", Instant.now().plusSeconds(120).toString()));
        when(plans.existsByIdAndCoachIdAndFileId(PLAN, COACH, FILE)).thenReturn(false);
        assertThatThrownBy(() -> service.downloadLink(COACH, Role.COACH, PLAN))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("PLAN_FILE_CHANGED"));
    }

    @Test
    void athleteWithoutSubscriptionIsDeniedBeforeStorageIsAsked() {
        when(plans.findById(PLAN)).thenReturn(Optional.of(plan(FILE)));
        when(subscriptions.findLivePlanEnd(eq(PLAN), eq(ATHLETE), any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.downloadLink(ATHLETE, Role.ATHLETE, PLAN))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status).isEqualTo(403));
        verify(storage, never()).privateDownloadUrl(any(), any());
    }

    @Test
    void coachWhoDoesNotOwnThePlanIsDenied() {
        when(plans.findById(PLAN)).thenReturn(Optional.of(plan(FILE)));
        assertThatThrownBy(() -> service.downloadLink(COACH + 1, Role.COACH, PLAN))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status).isEqualTo(403));
    }

    @Test
    void owningCoachAndAdminAreAllowed() {
        when(plans.existsByIdAndCoachIdAndFileId(PLAN, COACH, FILE)).thenReturn(true);
        when(plans.findById(PLAN)).thenReturn(Optional.of(plan(FILE)));
        when(storage.metadata(FILE)).thenReturn(metadata(FileVisibility.FILE_VISIBILITY_PRIVATE, COACH));
        when(storage.privateDownloadUrl(eq(FILE), any())).thenReturn(new StorageClient.TemporaryLink("https://signed", Instant.now().plusSeconds(500).toString()));

        assertThat(service.downloadLink(COACH, Role.COACH, PLAN).url()).isEqualTo("https://signed");
        assertThat(service.downloadLink(999, Role.ADMIN, PLAN).url()).isEqualTo("https://signed");
    }

    @Test
    void planWithoutDocumentIsNotFound() {
        when(plans.findById(PLAN)).thenReturn(Optional.of(plan(null)));
        assertThatThrownBy(() -> service.downloadLink(ATHLETE, Role.ATHLETE, PLAN))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("PLAN_FILE_MISSING"));
    }

    @Test
    void onlyTheOwnerMayAttachAPrivateFile() {
        when(plans.lock(PLAN)).thenReturn(Optional.of(plan(null)));
        when(storage.metadata(FILE)).thenReturn(metadata(FileVisibility.FILE_VISIBILITY_PRIVATE, COACH));

        assertThatThrownBy(() -> service.attach(COACH + 1, PLAN, FILE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status).isEqualTo(403));

        service.attach(COACH, PLAN, FILE);
        verify(plans).saveAndFlush(any(CoachPlan.class));
    }

    @Test
    void detachNeedsTheOwnerAndExpectedCurrentDocument() {
        var current = plan(FILE);
        when(plans.lock(PLAN)).thenReturn(Optional.of(current));
        assertThatThrownBy(() -> service.detach(COACH+1, PLAN, FILE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status).isEqualTo(403));
        assertThatThrownBy(() -> service.detach(COACH, PLAN, UUID.randomUUID()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("PLAN_FILE_CHANGED"));
        assertThat(current.getFileId()).isEqualTo(FILE);
        service.detach(COACH, PLAN, FILE);
        service.detach(COACH, PLAN, FILE);
        assertThat(current.getFileId()).isNull();
        verifyNoInteractions(storage);
    }

    @Test
    void activeDeliveryRequiresAnAtomicReplacementOfTheSharedDocument() {
        var current = plan(FILE);
        when(plans.lock(PLAN)).thenReturn(Optional.of(current));
        when(subscriptions.needsSharedDocument(eq(PLAN), any())).thenReturn(true);
        assertThatThrownBy(() -> service.detach(COACH, PLAN, FILE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("PLAN_FILE_IN_USE"));
        assertThat(current.getFileId()).isEqualTo(FILE);
    }

    @Test
    void publicFileCannotBeAttachedAsPlanDocument() {
        when(plans.lock(PLAN)).thenReturn(Optional.of(plan(null)));
        when(storage.metadata(FILE)).thenReturn(metadata(FileVisibility.FILE_VISIBILITY_PUBLIC, COACH));

        assertThatThrownBy(() -> service.attach(COACH, PLAN, FILE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("FILE_NOT_PRIVATE"));
    }

    @Test
    void refusesToShareAnAthleteProgramOrCertificateEvenForTheSameOwner() {
        when(plans.lock(PLAN)).thenReturn(Optional.of(plan(null)));
        for (var purpose : new FilePurpose[]{FilePurpose.ATHLETE_PROGRAM, FilePurpose.COACH_CERTIFICATE}) {
            when(storage.metadata(FILE)).thenReturn(metadata(FileVisibility.FILE_VISIBILITY_PRIVATE, COACH)
                    .toBuilder().setPurpose(purpose).build());
            assertThatThrownBy(() -> service.attach(COACH, PLAN, FILE)).isInstanceOf(ApiException.class);
        }
        verify(plans, never()).saveAndFlush(any());
    }

    @Test
    void sharedDownloadIsBoundedBySubscriptionExpiry() {
        when(plans.existsByIdAndCoachIdAndFileId(PLAN, COACH, FILE)).thenReturn(true);
        when(plans.findById(PLAN)).thenReturn(Optional.of(plan(FILE)));
        when(subscriptions.findLivePlanEnd(eq(PLAN), eq(ATHLETE), any()))
                .thenReturn(Optional.of(Instant.now().plusSeconds(15)));
        when(storage.metadata(FILE)).thenReturn(metadata(FileVisibility.FILE_VISIBILITY_PRIVATE, COACH));
        when(storage.privateDownloadUrl(eq(FILE), any())).thenReturn(
                new StorageClient.TemporaryLink("https://signed", Instant.now().plusSeconds(300).toString()));
        assertThatThrownBy(() -> service.downloadLink(ATHLETE, Role.ATHLETE, PLAN))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("STORAGE_INVALID_LINK"));
        verify(storage).privateDownloadUrl(eq(FILE), argThat(ttl -> ttl.toSeconds() <= 15));
    }

    @Test
    void subscriptionProgramCannotBeAttachedAsSharedPlanDocument() {
        when(plans.lock(PLAN)).thenReturn(Optional.of(plan(null)));
        when(storage.metadata(FILE)).thenReturn(metadata(FileVisibility.FILE_VISIBILITY_PRIVATE, COACH));
        var violation = mock(ConstraintViolationException.class);
        when(violation.getConstraintName()).thenReturn("plan_file_assignments_shared_scope_check");
        when(plans.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("Shared file conflict", violation));

        assertThatThrownBy(() -> service.attach(COACH, PLAN, FILE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("PROGRAM_FILE_ALREADY_ASSIGNED"));
    }
}
