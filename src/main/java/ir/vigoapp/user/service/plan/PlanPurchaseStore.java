package ir.vigoapp.user.service.plan;

import ir.vigoapp.user.notification.NotificationCommands;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.AccountStatus;
import ir.vigoapp.user.domain.CoachStatus;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.entity.plan.subscription.PlanPurchase;
import ir.vigoapp.user.entity.plan.subscription.AthleteBasicInfo;
import ir.vigoapp.user.entity.plan.subscription.PlanSubscription;
import ir.vigoapp.user.repository.CoachPlanRepository;
import ir.vigoapp.user.repository.PlanPurchaseRepository;
import ir.vigoapp.user.repository.PlanSubscriptionRepository;
import ir.vigoapp.user.repository.UserRepository;
import ir.vigoapp.user.service.athlete.PurchaseRoster;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus.ACTIVE;
import static ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus.CANCELLED;
import static ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus.PENDING_PAYMENT;

@Service
@RequiredArgsConstructor
class PlanPurchaseStore {
    private final PlanPurchaseRepository purchases;
    private final PlanSubscriptionRepository subscriptions;
    private final CoachPlanRepository plans;
    private final UserRepository users;
    private final PurchaseRoster roster;
    private final NotificationCommands notifications;

    private boolean assessmentEnabled;

    @Value("${app.assessment.enabled:false}")
    void setAssessmentEnabled(String enabled) {
        assessmentEnabled = Boolean.parseBoolean(enabled);
    }

    @Transactional
    public PlanPurchase prepare(long athleteId, long planId, UUID purchaseKey, AthleteBasicInfo basicInfo) {
        // Serialize concurrent replays from the same athlete before calling Order.
        var athlete = users.lock(athleteId).orElseThrow(ApiException::forbidden);
        if (athlete.getRole() != Role.ATHLETE || athlete.getStatus() != AccountStatus.ACTIVE) {
            throw ApiException.forbidden();
        }
        var existing = purchases.findByAthleteIdAndPurchaseKey(athleteId, purchaseKey);
        if (existing.isPresent()) {
            var purchase = existing.get();
            if (purchase.getPlanId() != planId) throw ApiException.conflict("PURCHASE_KEY_REUSED");
            if (purchase.getBasicInfo() != null && (basicInfo == null
                    || !purchase.getBasicInfo().canonical().equals(basicInfo.canonical()))) {
                throw ApiException.conflict("PURCHASE_KEY_REUSED");
            }
            // Returning an existing Order ID is always safe. Retrying an unbound
            // reference can create a new payable order, so require a valid scope.
            if (purchase.getOrderId() == null) {
                requireAssessmentEnabled();
                if (!purchases.hasSupportedAssessmentScope(purchase.getId())) {
                    throw ApiException.conflict("ASSESSMENT_SCOPE_UNAVAILABLE");
                }
                // An old reference without a bound order is still a new payable
                // checkout. Capture the information before creating its Order.
                if (purchase.getBasicInfo() == null) {
                    SubscriptionBasicInfoService.requireProvided(basicInfo);
                    purchase.setBasicInfo(basicInfo);
                }
            }
            return purchase;
        }

        // The website requires an assessment. Do not start a payable order that
        // would create a subscription the athlete cannot complete or receive.
        requireAssessmentEnabled();
        SubscriptionBasicInfoService.requireProvided(basicInfo);
        var plan = plans.lockForPurchase(planId).orElseThrow(ApiException::notFound);
        var coach = plan.getCoach();
        if (plan.isPrivateOnly() || coach.getStatus() != CoachStatus.APPROVED || coach.getUser().getRole() != Role.COACH
                || coach.getUser().getStatus() != AccountStatus.ACTIVE) {
            throw ApiException.notFound();
        }
        if (plan.isArchived()) throw ApiException.conflict("PLAN_ARCHIVED");
        if (!plan.isActive()) throw ApiException.conflict("PLAN_INACTIVE");
        var now = Instant.now();
        if (subscriptions.hasActiveSubscription(planId, athleteId, ACTIVE, now)) {
            throw ApiException.conflict("PLAN_PURCHASE_ALREADY_OPEN");
        }
        var purchase = new PlanPurchase();
        purchase.setPlanId(planId);
        purchase.setCoachId(plan.getCoachId());
        purchase.setAthleteId(athleteId);
        purchase.setPurchaseKey(purchaseKey);
        purchase.setBasicInfo(basicInfo);
        purchase.setQuoteTitle(plan.getTitle());
        purchase.setQuoteAmount(plan.getPrice());
        purchase.setQuoteCurrency(plan.getCurrency());
        purchase.setQuoteDurationDays(plan.getDurationDays());
        var saved = purchases.save(purchase);
        if (purchases.saveAssessmentScope(saved.getId()) != 1) {
            throw ApiException.conflict("ASSESSMENT_SCOPE_UNAVAILABLE");
        }
        return saved;
    }

    private void requireAssessmentEnabled() {
        if (!assessmentEnabled) {
            throw new ApiException(409, "ASSESSMENT_DISABLED", "Assessment is disabled",
                    "امکان ثبت فرم ارزیابی در این محیط فعال نیست");
        }
    }

    @Transactional
    public void recordOrder(long purchaseReference, long orderId) {
        bindOrder(purchaseReference, orderId);
    }

    /**
     * The current Order callback is emitted exclusively by fake-payment.
     * Persist its evidence before attempting subscription activation; a retry
     * must never replace the first settlement or classify legacy UNKNOWN as REAL.
     * A future real-payment integration must explicitly convey its classification.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public Instant recordSettlement(long purchaseReference, long orderId, Instant settledAt) {
        var purchase = bindOrder(purchaseReference, orderId);
        if (purchase.getSettledAt() == null) {
            purchase.setSettledAt(settledAt.truncatedTo(ChronoUnit.MICROS));
            purchase.setSettlementKind("TEST");
        }
        return purchase.getSettledAt();
    }

    @Transactional
    public void activate(long purchaseReference, long orderId, Instant settledAt) {
        var athleteId = purchases.findAthleteId(purchaseReference).orElseThrow(ApiException::notFound);
        var account = users.lock(athleteId).orElseThrow(ApiException::notFound);

        var purchase = bindOrder(purchaseReference, orderId);
        var subscription = purchase.getSubscriptionId() == null
                ? new PlanSubscription()
                : subscriptions.findById(purchase.getSubscriptionId()).orElseThrow(ApiException::notFound);
        // A successful historical payment may be replayed after the coach
        // removes access. Acknowledge it, but never restore the subscription.
        if (subscription.getDeletedAt() != null) return;
        if (subscription.getStatus() == CANCELLED) throw ApiException.conflict("ORDER_SUBSCRIPTION_CANCELLED");
        if (subscription.getStatus() != PENDING_PAYMENT) return;
        // The plan PATCH checks for subscriptions under a write lock.
        // Serialize the first settlement against that check just like manual assignment.
        plans.lockForPurchase(purchase.getPlanId()).orElseThrow(ApiException::notFound);
        subscription.setPlanId(purchase.getPlanId());
        subscription.setCoachId(purchase.getCoachId());
        subscription.setAthleteId(purchase.getAthleteId());
        subscription.setOrderId(orderId);
        subscription.setBasicInfo(purchase.getBasicInfo());
        subscription.setBasicInfoRequired(purchase.getBasicInfo() != null);
        subscription.setQuoteTitle(purchase.getQuoteTitle());
        subscription.setQuoteAmount(purchase.getQuoteAmount());
        subscription.setQuoteCurrency(purchase.getQuoteCurrency());
        subscription.setQuoteDurationDays(purchase.getQuoteDurationDays());
        subscription.setStatus(ACTIVE);
        subscription.setStartsAt(settledAt);
        subscription.setEndsAt(settledAt.plus(purchase.getQuoteDurationDays(), ChronoUnit.DAYS));
        subscription.setUpdatedAt(Instant.now());
        purchase.setSubscriptionId(subscriptions.save(subscription).getId());
        roster.connect(purchase.getCoachId(), account);
        if (notifications.enabled()) {
            notifications.purchaseConfirmed(athleteId, purchase.getCoachId(), account.getDisplayName(),
                    purchase.getQuoteTitle(), assessmentEnabled && purchases.hasSupportedAssessmentScope(purchase.getId()));
        }
    }

    private PlanPurchase bindOrder(long purchaseReference, long orderId) {
        var purchase = purchases.lock(purchaseReference).orElseThrow(ApiException::notFound);
        if (purchase.getOrderId() != null && purchase.getOrderId() != orderId) {
            throw ApiException.conflict("ORDER_ID_MISMATCH");
        }
        purchase.setOrderId(orderId);
        return purchase;
    }
}
