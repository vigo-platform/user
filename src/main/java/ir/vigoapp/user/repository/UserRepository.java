package ir.vigoapp.user.repository;
import ir.vigoapp.user.entity.UserAccount;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;
import java.util.*;
public interface UserRepository extends JpaRepository<UserAccount,Long>, JpaSpecificationExecutor<UserAccount> {
 // Serialize registration and roster writes even when the account does not exist yet.
 @Query(value="select 1 from pg_advisory_xact_lock(hashtextextended(:email, 0))", nativeQuery=true)
 int serializeEmail(@Param("email") String email);

 @Lock(LockModeType.PESSIMISTIC_WRITE)
 Optional<UserAccount> findForUpdateByEmail(String email);

 // Ordinary OTP signup has no selected invitation. Only an unambiguous active
 // roster with an assigned term is eligible. Never link an email-only invite.
 @Modifying(flushAutomatically=true)
 @Query(value="""
    update coach_athletes ca set user_id=:userId, link_method='EXISTING_ACCOUNT',
        linked_at=now(), updated_at=now(), version=version+1
    where ca.email=:email and ca.user_id is null and ca.archived_at is null
      and ca.id = (select min(x.id) from coach_athletes x
                   where x.email=:email and x.user_id is null and x.archived_at is null
                   having count(*)=1)
      and exists (select 1 from plan_subscriptions s where s.roster_athlete_id=ca.id
                  and s.coach_id=ca.coach_id and s.deleted_at is null and s.status <> 'CANCELLED')
    """, nativeQuery=true)
 int linkAssignedAthlete(String email, long userId);

 Optional<UserAccount> findByEmail(String email);
 Optional<UserAccount> findByPhone(String phone);
 boolean existsByEmail(String email);
 boolean existsByPhone(String phone);
 @Lock(LockModeType.PESSIMISTIC_WRITE) @Query("select u from UserAccount u where u.id=:id") Optional<UserAccount> lock(@Param("id") long id);
 @Modifying(clearAutomatically=true,flushAutomatically=true)
 @Query("update UserAccount u set u.passwordHash=:hash,u.credentialVersion=u.credentialVersion+1,u.credentialsChangedAt=:now,u.updatedAt=:now,u.version=u.version+1 where u.id=:id and u.credentialVersion=:expected")
 int changePassword(@Param("id") long id,@Param("expected") long expected,@Param("hash") String hash,@Param("now") java.time.Instant now);
}
