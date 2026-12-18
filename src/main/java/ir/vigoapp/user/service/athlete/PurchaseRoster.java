package ir.vigoapp.user.service.athlete;

import ir.vigoapp.user.domain.athlete.AthleteSource;
import ir.vigoapp.user.domain.athlete.LinkMethod;
import ir.vigoapp.user.entity.UserAccount;
import ir.vigoapp.user.entity.athlete.CoachAthlete;
import ir.vigoapp.user.repository.athlete.AthleteInvitationRepository;
import ir.vigoapp.user.repository.athlete.CoachAthleteRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class PurchaseRoster {
    private final CoachAthleteRepository athletes;
    private final AthleteInvitationRepository invitations;

    /** Called once per newly settled term with the athlete account locked by the caller. */
    public void connect(long coach, UserAccount account) {
        var existing = athletes.findForUpdateByCoachIdAndUserId(coach, account.getId());
        if (existing.isEmpty() && account.isEmailVerified() && account.getEmail() != null) {
            existing = athletes.findByCoachIdAndEmailAndUserIdIsNull(coach, account.getEmail());
        }
        var row = existing.orElseGet(() -> new CoachAthlete(coach, AthleteSource.PURCHASE));
        if (row.getId() != null) invitations.closePending(row.getId(), "PURCHASE_LINKED");
        if (row.getUserId() == null) row.connect(account, LinkMethod.PURCHASE);
        row.setArchivedAt(null);
        athletes.save(row);
    }
}
