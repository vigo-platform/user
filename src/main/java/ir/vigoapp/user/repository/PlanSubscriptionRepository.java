package ir.vigoapp.user.repository;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import ir.vigoapp.user.entity.plan.subscription.PlanSubscription;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.time.Instant;
import java.util.*;
public interface PlanSubscriptionRepository extends JpaRepository<PlanSubscription,Long> {
 Optional<PlanSubscription> findByOrderId(Long orderId);

 /** True when this athlete holds a live subscription to this plan. */
 @Query("""
  select count(s) > 0 from PlanSubscription s
  where s.planId=:planId and s.athleteId=:athleteId
    and s.status=:active and s.endsAt > :now
  """)
 boolean hasActiveSubscription(@Param("planId") Long planId,@Param("athleteId") Long athleteId,
   @Param("active") SubscriptionStatus active,@Param("now") Instant now);
 List<PlanSubscription> findByAthleteIdOrderByCreatedAtDesc(Long athleteId);

 @Lock(LockModeType.PESSIMISTIC_WRITE)
 Optional<PlanSubscription> findByIdAndCoachId(long id, long coachId);

 Optional<ProgramAccess> findProgramAccessByIdAndCoachId(long id, long coachId);

 Optional<ProgramAccess> findProgramAccessByIdAndAthleteId(long id, long athleteId);

 @Lock(LockModeType.PESSIMISTIC_READ)
 Optional<PlanSubscription> findByIdAndAthleteId(long id, long athleteId);

 interface ProgramAccess {
  long getCoachId();
  SubscriptionStatus getStatus();
  Instant getStartsAt();
  Instant getEndsAt();
 }

 @Query(value = """
  select s.id as subscriptionId, s.athleteId as athleteId, athlete.displayName as athleteDisplayName,
    s.planId as planId, plan.title as planTitle, s.status as status, s.startsAt as startsAt,
    s.endsAt as endsAt, program.revision as programRevision, program.assignedAt as programAssignedAt
  from PlanSubscription s
  join UserAccount athlete on athlete.id = s.athleteId
  join CoachPlan plan on plan.id = s.planId
  left join PlanFileAssignment program on program.subscriptionId = s.id and program.revision = (
    select max(version.revision) from PlanFileAssignment version where version.subscriptionId = s.id
  )
  where s.coachId = :coachId
  order by s.createdAt desc, s.id desc
  """, countQuery = "select count(s) from PlanSubscription s where s.coachId = :coachId")
 Page<CoachSubscription> findCoachSubscriptions(@Param("coachId") long coachId, Pageable pageable);

 interface CoachSubscription {
  long getSubscriptionId();
  long getAthleteId();
  String getAthleteDisplayName();
  long getPlanId();
  String getPlanTitle();
  SubscriptionStatus getStatus();
  Instant getStartsAt();
  Instant getEndsAt();
  Integer getProgramRevision();
  Instant getProgramAssignedAt();
 }

 /**
  * Atomically activates a subscription exactly once. A repeated payment event, or
  * one arriving after cancellation, updates no row.
  */
 @Modifying(clearAutomatically=true,flushAutomatically=true)
 @Query("""
  update PlanSubscription s set s.status=:active,s.startsAt=:starts,s.endsAt=:ends,s.updatedAt=:now
  where s.id=:id and s.status=:pending
  """)
 int activate(@Param("id") Long id,@Param("active") SubscriptionStatus active,@Param("pending") SubscriptionStatus pending,
   @Param("starts") Instant starts,@Param("ends") Instant ends,@Param("now") Instant now);
}
