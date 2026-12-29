package ir.vigoapp.user.entity.plan.subscription;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import jakarta.persistence.*;
import java.time.Instant;

/** Access state and the immutable checkout terms for a purchased plan. */
@Getter
@Setter
@NoArgsConstructor
@Entity @Table(name="plan_subscriptions")
public class PlanSubscription {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
 @Column(name="plan_id",nullable=false) private Long planId;
 @Column(name="coach_id",nullable=false) private Long coachId;
 @Column(name="athlete_id") private Long athleteId;
 @Column(name="roster_athlete_id",updatable=false) private Long rosterAthleteId;
 @Column(name="assignment_key",updatable=false) private java.util.UUID assignmentKey;
 @Column(name="assignment_fingerprint",length=64,updatable=false) private String assignmentFingerprint;
 @Column(name="coach_note",length=2000) private String coachNote;
 @Column(name="assessment_required",updatable=false) private boolean assessmentRequired;
 @Column(name="basic_info_required",nullable=false,updatable=false) private boolean basicInfoRequired;
 @Embedded private AthleteBasicInfo basicInfo;
 @Column(name="order_id") private Long orderId;
 @Column(name="quote_title", length=100, updatable=false) private String quoteTitle;
 @Column(name="quote_amount") private Long quoteAmount;
 @Column(name="quote_currency", length=3, updatable=false) private String quoteCurrency;
 @Column(name="quote_duration_days") private Integer quoteDurationDays;
 @Enumerated(EnumType.STRING) @Column(nullable=false,length=20) private SubscriptionStatus status=SubscriptionStatus.PENDING_PAYMENT;
 @Column(name="starts_at") private Instant startsAt;
 @Column(name="ends_at") private Instant endsAt;
 /** Original deadline, populated only when the coach ends the subscription early. */
 @Column(name="scheduled_ends_at") private Instant scheduledEndsAt;
 @Column(name="created_at",nullable=false) private Instant createdAt=Instant.now();
 @Column(name="deleted_at") private Instant deletedAt;
 @Column(name="updated_at",nullable=false) private Instant updatedAt=createdAt;
}
