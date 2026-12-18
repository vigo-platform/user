package ir.vigoapp.user.repository.athlete;

import ir.vigoapp.user.entity.athlete.CoachLinkGrant;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CoachLinkGrantRepository extends JpaRepository<CoachLinkGrant, Long> {
    boolean existsByCoachIdAndUserIdAndRevokedAtIsNull(long coachId, long userId);
}
