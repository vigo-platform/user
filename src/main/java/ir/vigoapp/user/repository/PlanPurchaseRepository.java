package ir.vigoapp.user.repository;

import ir.vigoapp.user.entity.plan.subscription.PlanPurchase;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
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
}
