package ir.vigoapp.user.service.plan;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.AccountStatus;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.entity.UserAccount;
import ir.vigoapp.user.entity.plan.subscription.PlanPurchase;
import ir.vigoapp.user.entity.plan.subscription.PlanSubscription;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import java.time.Instant;
import ir.vigoapp.user.repository.CoachPlanRepository;
import ir.vigoapp.user.repository.PlanPurchaseRepository;
import ir.vigoapp.user.repository.PlanSubscriptionRepository;
import ir.vigoapp.user.repository.UserRepository;
import ir.vigoapp.user.service.athlete.PurchaseRoster;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PlanPurchaseGuardTest {
    @Test
    void replayOfSettledThenDeletedSubscriptionDoesNotReactivateOrNotify() {
        var purchases = mock(PlanPurchaseRepository.class);
        var subscriptions = mock(PlanSubscriptionRepository.class);
        var plans = mock(CoachPlanRepository.class);
        var users = mock(UserRepository.class);
        var roster = mock(PurchaseRoster.class);
        var notifications = mock(ir.vigoapp.user.notification.NotificationCommands.class);
        var store = new PlanPurchaseStore(purchases, subscriptions, plans, users, roster, notifications);
        var purchase = new PlanPurchase();
        purchase.setOrderId(55L);
        purchase.setSubscriptionId(8L);
        var term = new PlanSubscription();
        term.setId(8L);
        term.setStatus(SubscriptionStatus.CANCELLED);
        term.setDeletedAt(Instant.now());
        when(purchases.findAthleteId(7L)).thenReturn(Optional.of(1L));
        when(users.lock(1L)).thenReturn(Optional.of(new UserAccount()));
        when(purchases.lock(7L)).thenReturn(Optional.of(purchase));
        when(subscriptions.findById(8L)).thenReturn(Optional.of(term));
        store.activate(7L, 55L, Instant.now().minusSeconds(60));
        assertThat(term.getStatus()).isEqualTo(SubscriptionStatus.CANCELLED);
        assertThat(term.getDeletedAt()).isNotNull();
        verify(subscriptions, never()).save(any());
        verifyNoInteractions(plans, roster, notifications);
        // The tombstone does not bypass order identity validation.
        assertThatThrownBy(() -> store.activate(7L, 56L, Instant.now().minusSeconds(60)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("ORDER_ID_MISMATCH"));
    }

    @Test
    void replayOfAnEarlyEndedPurchaseCannotRestoreItsOriginalDeadline() {
        var purchases = mock(PlanPurchaseRepository.class);
        var subscriptions = mock(PlanSubscriptionRepository.class);
        var plans = mock(CoachPlanRepository.class);
        var users = mock(UserRepository.class);
        var roster = mock(PurchaseRoster.class);
        var notifications = mock(ir.vigoapp.user.notification.NotificationCommands.class);
        var store = new PlanPurchaseStore(purchases, subscriptions, plans, users, roster, notifications);
        var purchase = new PlanPurchase();
        purchase.setOrderId(55L);
        purchase.setSubscriptionId(8L);
        var term = new PlanSubscription();
        term.setId(8L);
        term.setStatus(SubscriptionStatus.EXPIRED);
        Instant ended = Instant.now().minusSeconds(1);
        Instant scheduled = ended.plusSeconds(86400);
        term.setStartsAt(ended.minusSeconds(60));
        term.setEndsAt(ended);
        term.setScheduledEndsAt(scheduled);
        when(purchases.findAthleteId(7L)).thenReturn(Optional.of(1L));
        when(users.lock(1L)).thenReturn(Optional.of(new UserAccount()));
        when(purchases.lock(7L)).thenReturn(Optional.of(purchase));
        when(subscriptions.findById(8L)).thenReturn(Optional.of(term));
        store.activate(7L, 55L, term.getStartsAt());
        assertThat(term.getStatus()).isEqualTo(SubscriptionStatus.EXPIRED);
        assertThat(term.getEndsAt()).isEqualTo(ended);
        assertThat(term.getScheduledEndsAt()).isEqualTo(scheduled);
        verify(subscriptions, never()).save(any());
        verifyNoInteractions(plans, roster, notifications);
    }

    @Test
    void disabledAssessmentBlocksNewOrdersButPreservesExistingPurchaseReplays() {
        var purchases = mock(PlanPurchaseRepository.class);
        var subscriptions = mock(PlanSubscriptionRepository.class);
        var plans = mock(CoachPlanRepository.class);
        var users = mock(UserRepository.class);
        var roster = mock(PurchaseRoster.class);
        var orders = mock(OrderClient.class);
        var store = new PlanPurchaseStore(purchases, subscriptions, plans, users, roster, mock(ir.vigoapp.user.notification.NotificationCommands.class));
        store.setAssessmentEnabled("false");
        var service = new PlanPurchaseService(store, orders, subscriptions);
        var account = new UserAccount();
        account.setRole(Role.ATHLETE);
        account.setStatus(AccountStatus.ACTIVE);
        when(users.lock(1L)).thenReturn(Optional.of(account));
        var key = UUID.randomUUID();
        when(purchases.findByAthleteIdAndPurchaseKey(1L, key)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.purchase(1L, 10L, key, null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("ASSESSMENT_DISABLED"));
        verifyNoInteractions(plans, orders, roster, subscriptions);
        verify(purchases, never()).save(any());

        var existing = new PlanPurchase();
        existing.setPlanId(10L);
        existing.setOrderId(55L);
        when(purchases.findByAthleteIdAndPurchaseKey(1L, key)).thenReturn(Optional.of(existing));
        assertThat(service.purchase(1L, 10L, key, null).orderId()).isEqualTo(55L);
        verifyNoInteractions(orders);

        existing.setId(8L);
        existing.setOrderId(null);
        assertThatThrownBy(() -> service.purchase(1L, 10L, key, null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("ASSESSMENT_DISABLED"));
        store.setAssessmentEnabled("true");
        when(purchases.hasSupportedAssessmentScope(8L)).thenReturn(false);
        assertThatThrownBy(() -> service.purchase(1L, 10L, key, null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("ASSESSMENT_SCOPE_UNAVAILABLE"));
        verifyNoInteractions(orders);
        when(purchases.hasSupportedAssessmentScope(8L)).thenReturn(true);
        assertThatThrownBy(() -> service.purchase(1L, 10L, key, null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("BASIC_INFO_REQUIRED"));

        when(purchases.findByAthleteIdAndPurchaseKey(1L, key)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.purchase(1L, 10L, key, null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("BASIC_INFO_REQUIRED"));
        verifyNoInteractions(orders);
        verify(purchases, never()).save(any());
    }
}
