package ir.vigoapp.user.entity.plan.subscription;

import jakarta.persistence.Column;
import jakarta.persistence.Embedded;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "plan_purchases")
public class PlanPurchase {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(name = "plan_id", nullable = false, updatable = false) private Long planId;
    @Column(name = "coach_id", nullable = false, updatable = false) private Long coachId;
    @Column(name = "athlete_id", nullable = false, updatable = false) private Long athleteId;
    @Column(name = "purchase_key", nullable = false, updatable = false) private UUID purchaseKey;
    @Column(name = "quote_title", nullable = false, length = 100, updatable = false) private String quoteTitle;
    @Column(name = "quote_amount", nullable = false, updatable = false) private Long quoteAmount;
    @Column(name = "quote_currency", nullable = false, length = 3, updatable = false) private String quoteCurrency;
    @Column(name = "quote_duration_days", nullable = false, updatable = false) private Integer quoteDurationDays;
    @Embedded private AthleteBasicInfo basicInfo;
    @Column(name = "order_id") private Long orderId;
    @Column(name = "subscription_id") private Long subscriptionId;
    @Column(name = "settled_at") private Instant settledAt;
    @Column(name = "settlement_kind", length = 7) private String settlementKind;
}
