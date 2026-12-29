package ir.vigoapp.user.repository;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import ir.vigoapp.user.entity.plan.subscription.PlanSubscription;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
public interface PlanSubscriptionRepository extends JpaRepository<PlanSubscription,Long> {
 /** True when this athlete holds a live subscription to this plan. */
 @Query("""
  select count(s) > 0 from PlanSubscription s
  where s.deletedAt is null and s.planId=:planId and s.athleteId=:athleteId
    and s.status=:active and s.startsAt <= :now and s.endsAt > :now
  """)
 boolean hasActiveSubscription(@Param("planId") Long planId,@Param("athleteId") Long athleteId,
   @Param("active") SubscriptionStatus active,@Param("now") Instant now);

 @Query("""
  select max(s.endsAt) from PlanSubscription s
  where s.deletedAt is null and s.planId = :planId and s.athleteId = :athleteId and s.status = ACTIVE
    and s.startsAt <= :now and s.endsAt > :now
  """)
 Optional<Instant> findLivePlanEnd(long planId, long athleteId, Instant now);

 @Query("""
  select count(s)>0 from PlanSubscription s join ProgramStatus st on st.subscriptionId = s.id
  where s.deletedAt is null and s.planId=:planId and s.status=ACTIVE and s.endsAt>:now and st.delivered = true
    and (st.source <> 'LEGACY' or st.requiredServices is not null)
  """)
 boolean needsSharedDocument(long planId, Instant now);

 Optional<PlanSubscription> findByCoachIdAndAssignmentKey(long coachId, java.util.UUID key);

 @Query("""
  select count(s) > 0 from PlanSubscription s where s.deletedAt is null and s.planId=:planId and s.status=ACTIVE
    and (s.rosterAthleteId=:rosterId or s.athleteId=:accountId)
    and ((s.startsAt <= :now and s.endsAt > :now)
      or (s.startsAt < :end and s.endsAt > :start))
  """)
 boolean overlaps(long planId, long rosterId, Long accountId, Instant now, Instant start, Instant end);

 String BASIC_INFO_STATUS = """
    case when s.basicInfo.ageYears is not null then 'COMPLETED'
         when s.basicInfoRequired = true then 'REQUIRED' else 'NOT_REQUIRED' end
  """;
 String BASIC_INFO_RESPONDER = """
    case when s.rosterAthleteId is not null and s.assessmentRequired = false then 'COACH' else 'ATHLETE' end
  """;
 String PROGRESS = BASIC_INFO_STATUS + " as basicInfoStatus, "
    + BASIC_INFO_RESPONDER + " as basicInfoResponder, " + """
    program.assessmentStatus as assessmentStatus, program.source as source,
    program.requiredServices as requiredServices, program.publishedServices as publishedServices,
    program.delivered as delivered, program.programSource as programSource,
    (plan.fileId is not null) as sharedFileAvailable
  """;
 String ATHLETE_FILTER = """
  from PlanSubscription s join CoachPlan plan on plan.id = s.planId
  join ProgramStatus program on program.subscriptionId = s.id
  where s.deletedAt is null and s.athleteId = :athleteId and (
    (:active = true and s.status = ACTIVE and s.startsAt <= :now and s.endsAt > :now)
    or (:active = false
        and (s.status in (EXPIRED, CANCELLED) or (s.status = ACTIVE and s.endsAt <= :now)))
  )
  """;

 @Query(value = """
  select s.id as subscriptionId, s.planId as planId, s.coachId as coachId,
    coalesce(s.quoteTitle, plan.title) as planTitle, s.orderId as orderId,
    s.status as status, s.startsAt as startsAt, s.endsAt as endsAt, s.scheduledEndsAt as scheduledEndsAt, s.createdAt as createdAt,
    plan.archived as planArchived, s.quoteAmount as amount, s.quoteCurrency as currency,
    s.quoteDurationDays as durationDays, program.revision as programRevision,
    program.assignedAt as programAssignedAt,
  """ + PROGRESS + ATHLETE_FILTER + "order by s.createdAt desc, s.id desc",
  countQuery = "select count(s) " + ATHLETE_FILTER)
 Page<AthleteSubscription> findAthleteSubscriptions(long athleteId, boolean active, Instant now, Pageable pageable);

 interface Delivery {
  Integer getProgramRevision();
  boolean getDelivered();
  Instant getProgramAssignedAt();
  String getAssessmentStatus();
  String getBasicInfoStatus();
  String getBasicInfoResponder();
  String getSource();
  /** FILE or DYNAMIC: source of the latest publication across both delivery sources. */
  String getProgramSource();
  String getRequiredServices();
  String getPublishedServices();
  Instant getScheduledEndsAt();
  boolean getSharedFileAvailable();
  SubscriptionStatus getStatus();
  Instant getStartsAt();
  Instant getEndsAt();
 }
 interface AthleteSubscription extends Delivery {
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
 @Query("select s from PlanSubscription s where s.id=:id and s.coachId=:coachId and s.deletedAt is null")
 Optional<PlanSubscription> findByIdAndCoachId(long id, long coachId);

 /** Only the soft-delete operation may lock an already hidden subscription. */
 @Lock(LockModeType.PESSIMISTIC_WRITE)
 @Query("select s from PlanSubscription s where s.id=:id and s.coachId=:coachId")
 Optional<PlanSubscription> lockIncludingDeleted(long id, long coachId);

 @Query("select p.requiredServices from ProgramStatus p join PlanSubscription s on s.id=p.subscriptionId where p.subscriptionId=:subscriptionId and s.deletedAt is null")
 Optional<String> findRequiredServices(long subscriptionId);

 @Query("select p.assessmentStatus as assessmentStatus, " + BASIC_INFO_STATUS + " as basicInfoStatus "
    + "from ProgramStatus p join PlanSubscription s on s.id=p.subscriptionId where p.subscriptionId=:subscriptionId and s.deletedAt is null")
 Optional<ProgramPrerequisites> findProgramPrerequisites(long subscriptionId);

 interface ProgramPrerequisites {
  String getAssessmentStatus();
  String getBasicInfoStatus();
 }

 Optional<PlanSubscription> findByIdAndCoachIdAndDeletedAtIsNull(long id, long coachId);
 Optional<PlanSubscription> findByIdAndAthleteIdAndDeletedAtIsNull(long id, long athleteId);

 /** One measurement point per owned, non-deleted subscription, including historical terms. */
 @Query("""
  select s.id as subscriptionId, s.planId as planId,
    coalesce(s.quoteTitle, plan.title) as planTitle, s.startsAt as startsAt,
    s.basicInfo.ageYears as ageYears, s.basicInfo.heightCm as heightCm, s.basicInfo.weightKg as weightKg
  from PlanSubscription s
  join CoachPlan plan on plan.id = s.planId
  join CoachAthlete roster on roster.coachId = s.coachId and
    (roster.id = s.rosterAthleteId or (s.rosterAthleteId is null and roster.userId = s.athleteId))
  where s.coachId = :coachId and roster.id = :rosterAthleteId and s.deletedAt is null
    and s.status <> PENDING_PAYMENT and s.startsAt is not null
    and s.basicInfo.ageYears is not null and s.basicInfo.heightCm is not null and s.basicInfo.weightKg is not null
  order by s.startsAt asc, s.id asc
  """)
 List<BasicInfoHistoryPoint> findBasicInfoHistory(long coachId, long rosterAthleteId);

 interface BasicInfoHistoryPoint {
  long getSubscriptionId();
  long getPlanId();
  String getPlanTitle();
  Instant getStartsAt();
  int getAgeYears();
  BigDecimal getHeightCm();
  BigDecimal getWeightKg();
 }

 @Lock(LockModeType.PESSIMISTIC_WRITE)
 @Query("select s from PlanSubscription s where s.id=:id and s.athleteId=:athleteId and s.deletedAt is null")
 Optional<PlanSubscription> lockForAthlete(long id, long athleteId);

 Optional<ProgramAccess> findProgramAccessByIdAndCoachIdAndDeletedAtIsNull(long id, long coachId);

 Optional<ProgramAccess> findProgramAccessByIdAndAthleteIdAndDeletedAtIsNull(long id, long athleteId);

 @Lock(LockModeType.PESSIMISTIC_READ)
 @Query("select s from PlanSubscription s where s.id=:id and s.athleteId=:athleteId and s.deletedAt is null")
 Optional<PlanSubscription> findByIdAndAthleteId(long id, long athleteId);

 interface ProgramAccess {
  long getCoachId();
  SubscriptionStatus getStatus();
  Instant getStartsAt();
  Instant getEndsAt();
 }

 String COACH_FILTER = """
  from PlanSubscription s
  left join UserAccount athlete on athlete.id = s.athleteId
  join CoachPlan plan on plan.id = s.planId
  join ProgramStatus program on program.subscriptionId = s.id
  left join CoachAthlete roster on roster.coachId = s.coachId and
     (roster.id = s.rosterAthleteId or (s.rosterAthleteId is null and roster.userId = s.athleteId))
  """;
 String FILTER = """
  where s.deletedAt is null and s.coachId = :coachId and (:rosterAthleteId is null or roster.id = :rosterAthleteId)
    and (:delivered is null or (:delivered = true and program.delivered = true)
         or (:delivered = false and program.delivered = false))
  """;

 String COACH_SELECT = """
  select s.id as subscriptionId, s.athleteId as athleteId,
    coalesce(athlete.displayName, trim(concat(roster.firstName,' ',roster.lastName))) as athleteDisplayName,
    s.planId as planId, coalesce(s.quoteTitle, plan.title) as planTitle, s.status as status, s.startsAt as startsAt,
    s.endsAt as endsAt, s.scheduledEndsAt as scheduledEndsAt, program.revision as programRevision, program.assignedAt as programAssignedAt,
    roster.id as rosterAthleteId, program.draftServices as draftServices, s.coachNote as coachNote,
    s.quoteAmount as amount, s.quoteDurationDays as durationDays, s.quoteCurrency as currency,
  """ + PROGRESS + COACH_FILTER;

 // List with a hard limit avoids Page's extra count. The dashboard counts the same actionable set.
 @Query(COACH_SELECT + """
  where s.deletedAt is null and s.coachId=:coachId and s.status=ACTIVE and s.startsAt<=:now and s.endsAt>:now
    and program.delivered = false and program.assessmentStatus in ('SUBMITTED','NOT_REQUIRED')
    and (s.basicInfoRequired = false or s.basicInfo.ageYears is not null)
  order by s.createdAt desc, s.id desc limit 5
  """)
 java.util.List<CoachSubscription> recentPendingPrograms(long coachId, Instant now);

 @Query(COACH_SELECT + " where s.deletedAt is null and s.coachId=:coachId and s.id=:id")
 Optional<CoachSubscription> findCoachDetail(long coachId, long id);

 // Latest publication (not creation date); includes completed, cancelled and expired history.
 @Query(COACH_SELECT + """
  where s.deletedAt is null and s.coachId=:coachId and roster.id=:rosterAthleteId
    and program.revision is not null
  order by program.assignedAt desc, s.id desc limit 1
  """)
 Optional<CoachSubscription> findLatestPublishedForRoster(long coachId, long rosterAthleteId);

 @Query(value = COACH_SELECT + FILTER + " order by s.createdAt desc, s.id desc",
  countQuery = "select count(s) " + COACH_FILTER + FILTER)
 Page<CoachSubscription> findCoachSubscriptions(long coachId, Long rosterAthleteId, Boolean delivered, Pageable pageable);

 interface CoachSubscription extends Delivery {
  Long getRosterAthleteId();
  long getSubscriptionId();
  Long getAthleteId();
  String getDraftServices();
  String getCoachNote();
  Long getAmount();
  Integer getDurationDays();
  String getCurrency();
  String getAthleteDisplayName();
  long getPlanId();
  String getPlanTitle();
  SubscriptionStatus getStatus();
  Instant getStartsAt();
  Instant getEndsAt();
 }
}
