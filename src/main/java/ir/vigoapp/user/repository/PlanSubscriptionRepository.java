package ir.vigoapp.user.repository;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import ir.vigoapp.user.entity.plan.subscription.PlanSubscription;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.time.Instant;
import java.util.Optional;
public interface PlanSubscriptionRepository extends JpaRepository<PlanSubscription,Long> {
 /** True when this athlete holds a live subscription to this plan. */
 @Query("""
  select count(s) > 0 from PlanSubscription s
  where s.planId=:planId and s.athleteId=:athleteId
    and s.status=:active and s.startsAt <= :now and s.endsAt > :now
  """)
 boolean hasActiveSubscription(@Param("planId") Long planId,@Param("athleteId") Long athleteId,
   @Param("active") SubscriptionStatus active,@Param("now") Instant now);

 /**
  * True when this athlete holds a live subscription with a different coach.
  *
  * <p>This is the single-active-coach policy: a plan subscription is the
  * coach-athlete relationship, so one live relationship with coach A forbids
  * starting a relationship with coach B. Several plans from the same coach are
  * allowed.
  */
 @Query("""
  select count(s) > 0 from PlanSubscription s
  where s.athleteId=:athleteId and s.coachId<>:coachId
    and s.status=:active and s.startsAt <= :now and s.endsAt > :now
  """)
 boolean hasActiveSubscriptionWithAnotherCoach(@Param("athleteId") Long athleteId,
   @Param("coachId") Long coachId,@Param("active") SubscriptionStatus active,@Param("now") Instant now);
 String ATHLETE_FILTER = """
  from PlanSubscription s join CoachPlan plan on plan.id = s.planId
  where s.athleteId = :athleteId and (
    (:active = true and s.status = ACTIVE and s.startsAt <= :now and s.endsAt > :now)
    or (:active = false
        and (s.status in (EXPIRED, CANCELLED) or (s.status = ACTIVE and s.endsAt <= :now)))
  )
  """;

 @Query(value = """
  select s.id as subscriptionId, s.planId as planId, s.coachId as coachId,
    coalesce(s.quoteTitle, plan.title) as planTitle, s.orderId as orderId,
    s.status as status, s.startsAt as startsAt, s.endsAt as endsAt, s.createdAt as createdAt,
    plan.archived as planArchived, s.quoteAmount as amount, s.quoteCurrency as currency,
    s.quoteDurationDays as durationDays
  """ + ATHLETE_FILTER + "order by s.createdAt desc, s.id desc",
  countQuery = "select count(s) " + ATHLETE_FILTER)
 Page<AthleteSubscription> findAthleteSubscriptions(long athleteId, boolean active, Instant now, Pageable pageable);

 interface AthleteSubscription {
  long getSubscriptionId();
  long getPlanId();
  long getCoachId();
  String getPlanTitle();
  Long getOrderId();
  SubscriptionStatus getStatus();
  Instant getStartsAt();
  Instant getEndsAt();
  Instant getCreatedAt();
  boolean getPlanArchived();
  Long getAmount();
  String getCurrency();
  Integer getDurationDays();
 }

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
    s.planId as planId, coalesce(s.quoteTitle, plan.title) as planTitle, s.status as status, s.startsAt as startsAt,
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

}
