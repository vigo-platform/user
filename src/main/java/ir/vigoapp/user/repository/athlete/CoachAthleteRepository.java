package ir.vigoapp.user.repository.athlete;

import ir.vigoapp.user.entity.athlete.CoachAthlete;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;

public interface CoachAthleteRepository extends JpaRepository<CoachAthlete, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<CoachAthlete> findForUpdateById(long id);

    Optional<CoachAthlete> findByCoachIdAndEmail(long coachId, String email);
    Optional<CoachAthlete> findByCoachIdAndUserId(long coachId, long userId);
    boolean existsByCoachIdAndId(long coachId, long id);

    @Query("select a.email from CoachAthlete a where a.coachId = :coachId and a.id = :id")
    String emailOf(long coachId, long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<CoachAthlete> findByCoachIdAndId(long coachId, long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<CoachAthlete> findForUpdateByCoachIdAndUserId(long coachId, long userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<CoachAthlete> findForUpdateByCoachIdAndEmail(long coachId, String email);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<CoachAthlete> findByCoachIdAndEmailAndUserIdIsNull(long coachId, String email);
}
