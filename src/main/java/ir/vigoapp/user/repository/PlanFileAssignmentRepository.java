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
            insert into plan_file_assignments (file_id, subscription_id, revision, assigned_at)
            values (:fileId, :subscriptionId, :revision, :assignedAt)
            on conflict (file_id) do nothing
            """, nativeQuery = true)
    int assignProgram(@Param("fileId") UUID fileId, @Param("subscriptionId") long subscriptionId,
                      @Param("revision") int revision, @Param("assignedAt") Instant assignedAt);
}
