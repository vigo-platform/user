package ir.vigoapp.user.repository.athlete;

import ir.vigoapp.user.domain.athlete.InvitationStatus;
import ir.vigoapp.user.entity.athlete.AthleteInvitation;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface AthleteInvitationRepository extends JpaRepository<AthleteInvitation, Long> {
    @Query("""
            select i.athleteId from AthleteInvitation i join CoachAthlete a on a.id = i.athleteId
            where a.coachId = :coachId and i.id = :id
            """)
    Optional<Long> ownedAthleteId(long coachId, long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<AthleteInvitation> findByAthleteIdAndStatus(long athleteId, InvitationStatus status);

    Optional<AthleteInvitation> findByCodeLookupHmac(String codeLookupHmac);

    // Only pre-migration, still-live invitations require an email-bound HMAC comparison.
    List<AthleteInvitation> findByCodeLookupHmacIsNullAndStatusAndExpiresAtAfter(InvitationStatus status, Instant now);

    // Code allocation is global, unlike the per-email lock on the caller's roster.
    @Query(value = "select 1 from pg_advisory_xact_lock(hashtextextended('athlete-invitation-code', 2))", nativeQuery = true)
    int serializeCodeIssuance();

    boolean existsByCodeLookupHmac(String codeLookupHmac);

    @Query("select i.athleteId from AthleteInvitation i where i.id = :id")
    Optional<Long> athleteIdOf(long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<AthleteInvitation> findForUpdateById(long id);

    // Independent namespace from the email lock. Also serializes a completion ID
    // reused with another email or invitation before either transaction commits.
    @Query(value = "select 1 from pg_advisory_xact_lock(hashtextextended(:digest, 1))", nativeQuery = true)
    int serializeCompletion(String digest);

    Optional<AthleteInvitation> findByCompletionHash(String digest);

    boolean existsByEmailAndCodeHmac(String email, String codeHmac);

    /** Caller holds the normalized email's transaction lock. Zero excludes no invitation. */
    @Modifying(flushAutomatically = true)
    @Query("""
            update AthleteInvitation i set i.status = ir.vigoapp.user.domain.athlete.InvitationStatus.REVOKED,
                i.revokeReason = 'ACCOUNT_REGISTERED',
                i.updatedAt = :now, i.version = i.version + 1
            where i.email = :email and i.status = ir.vigoapp.user.domain.athlete.InvitationStatus.PENDING
                and i.id <> :acceptedId
            """)
    int revokePendingForRegistration(String email, long acceptedId, Instant now);

    default void closePending(long athleteId, String reason) {
        findByAthleteIdAndStatus(athleteId, InvitationStatus.PENDING)
                .ifPresent(invite -> invite.close(reason, Instant.now()));
    }
}
