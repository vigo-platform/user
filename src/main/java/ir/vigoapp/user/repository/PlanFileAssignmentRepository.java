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
    Optional<PlanFileAssignment> findFirstBySubscriptionIdOrderByRevisionDesc(long subscriptionId);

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
            insert into plan_file_assignments (file_id, subscription_id, revision, assigned_at)
            values (:fileId, :subscriptionId, :revision, :assignedAt)
            on conflict (file_id) do update
                set subscription_id = excluded.subscription_id, revision = excluded.revision, assigned_at = excluded.assigned_at
                where plan_file_assignments.subscription_id is null
                  and plan_file_assignments.upload_subscription_id = excluded.subscription_id
            """, nativeQuery = true)
    int assignProgram(@Param("fileId") UUID fileId, @Param("subscriptionId") long subscriptionId,
                      @Param("revision") int revision, @Param("assignedAt") Instant assignedAt);
}
