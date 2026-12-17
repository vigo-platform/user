package ir.vigoapp.user.repository;

import ir.vigoapp.user.entity.plan.subscription.PlanPurchase;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;
import java.util.UUID;

public interface PlanPurchaseRepository extends JpaRepository<PlanPurchase, Long> {
    Optional<PlanPurchase> findByAthleteIdAndPurchaseKey(long athleteId, UUID purchaseKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from PlanPurchase p where p.id = :id")
    Optional<PlanPurchase> lock(long id);

    /**
     * Reads only the athlete id, deliberately without loading the entity.
     *
     * <p>Settlement locks the athlete row before re-reading the purchase. Loading the
     * entity first would leave a stale copy in the persistence context, so the later
     * locked read would return the cached instance and miss a concurrent update.
     */
    @Query("select p.athleteId from PlanPurchase p where p.id = :id")
    Optional<Long> findAthleteId(long id);

    // Runs once under the existing plan lock. Do not use the three-label card preview.
    @Modifying(flushAutomatically = true)
    @Query(value = """
        INSERT INTO plan_purchase_assessment_scopes(purchase_id, form_version, services, features)
        SELECT p.id, 1,
          COALESCE((SELECT jsonb_agg(c.code ORDER BY c.code)
                    FROM coach_plan_includes i JOIN plan_include_catalog c ON c.id = i.include_id
                    WHERE i.plan_id = p.plan_id), '[]'),
          COALESCE((SELECT jsonb_agg(c.code ORDER BY c.code)
                    FROM coach_plan_features f JOIN plan_feature_catalog c ON c.id = f.feature_id
                    WHERE f.plan_id = p.plan_id), '[]')
        FROM plan_purchases p WHERE p.id = ?1
        """, nativeQuery = true)
    int saveAssessmentScope(long purchaseId);
}
