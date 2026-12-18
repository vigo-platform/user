package ir.vigoapp.user.repository.athlete;

import ir.vigoapp.user.domain.athlete.InvitationStatus;
import ir.vigoapp.user.entity.athlete.AthleteInvitation;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Optional;

public interface AthleteInvitationRepository extends JpaRepository<AthleteInvitation, Long> {
    @Query("""
            select i.athleteId from AthleteInvitation i join CoachAthlete a on a.id = i.athleteId
            where a.coachId = :coachId and i.id = :id
            """)
    Optional<Long> ownedAthleteId(long coachId, long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<AthleteInvitation> findByAthleteIdAndStatus(long athleteId, InvitationStatus status);

    boolean existsByEmailAndCodeHmac(String email, String codeHmac);

    default void closePending(long athleteId, String reason) {
        findByAthleteIdAndStatus(athleteId, InvitationStatus.PENDING)
                .ifPresent(invite -> invite.close(reason, Instant.now()));
    }
}
