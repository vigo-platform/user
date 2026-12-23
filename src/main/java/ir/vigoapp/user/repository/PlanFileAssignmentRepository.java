package ir.vigoapp.user.repository;

import ir.vigoapp.user.entity.plan.subscription.PlanFileAssignment;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface PlanFileAssignmentRepository extends Repository<PlanFileAssignment, UUID> {
    @Query(value = """
            select file_id, subscription_id, service_code, revision, assigned_at
            from subscription_current_program_files where subscription_id = :id
            order by service_code
            """, nativeQuery = true)
    java.util.List<PlanFileAssignment> latest(long id);

    @Query(value = """
            select exists (select 1 from subscription_program_rollout where files_created_after < :createdAt)
            """, nativeQuery = true)
    boolean isAfterUploadCutoff(@Param("createdAt") Instant createdAt);

    @Modifying
    @Query(value = """
            insert into subscription_program_storage_evidence (file_id, coach_id, size_bytes, checksum_sha256)
            select :fileId, :coachId, :size, :checksum
            where not exists (select 1 from subscription_program_uploads where file_id = :fileId)
            on conflict (file_id) do nothing
            """, nativeQuery = true)
    void recordStorageEvidence(@Param("fileId") UUID fileId, @Param("coachId") long coachId,
                               @Param("size") long size, @Param("checksum") String checksum);

    @Modifying
    @Query(value = """
            update plan_file_assignments set subscription_id = :subscriptionId, revision = :revision, assigned_at = :assignedAt, service_code = :service
            where file_id = :fileId and upload_subscription_id = :subscriptionId and subscription_id is null
              and exists (select 1 from subscription_program_uploads
                          where file_id = :fileId and subscription_id = :subscriptionId and state = 'READY')
            """, nativeQuery = true)
    int publishDraft(UUID fileId, long subscriptionId, int revision, Instant assignedAt, String service);

    @Modifying
    @Query(value = """
            insert into plan_file_assignments (file_id, subscription_id, revision, assigned_at, service_code)
            values (:fileId, :subscriptionId, :revision, :assignedAt, :service)
            on conflict (file_id) do nothing
            """, nativeQuery = true)
    int assignLegacyProgram(UUID fileId, long subscriptionId, int revision, Instant assignedAt, String service);
}
