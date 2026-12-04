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
}
