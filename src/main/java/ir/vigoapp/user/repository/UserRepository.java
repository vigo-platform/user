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

 Optional<UserAccount> findByEmail(String email);
 Optional<UserAccount> findByPhone(String phone);
 boolean existsByEmail(String email);
 boolean existsByPhone(String phone);
 @Lock(LockModeType.PESSIMISTIC_WRITE) @Query("select u from UserAccount u where u.id=:id") Optional<UserAccount> lock(@Param("id") long id);
 @Modifying(clearAutomatically=true,flushAutomatically=true)
 @Query("update UserAccount u set u.passwordHash=:hash,u.credentialVersion=u.credentialVersion+1,u.credentialsChangedAt=:now,u.updatedAt=:now,u.version=u.version+1 where u.id=:id and u.credentialVersion=:expected")
 int changePassword(@Param("id") long id,@Param("expected") long expected,@Param("hash") String hash,@Param("now") java.time.Instant now);
}
