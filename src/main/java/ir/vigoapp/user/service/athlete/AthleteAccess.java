package ir.vigoapp.user.service.athlete;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.AccountStatus;
import ir.vigoapp.user.domain.CoachStatus;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.entity.UserAccount;
import ir.vigoapp.user.entity.athlete.CoachAthlete;
import ir.vigoapp.user.repository.CoachRepository;
import ir.vigoapp.user.repository.UserRepository;
import ir.vigoapp.user.repository.athlete.CoachAthleteRepository;
import ir.vigoapp.user.repository.athlete.CoachLinkGrantRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
@RequiredArgsConstructor
class AthleteAccess {
    private final CoachRepository coaches;
    private final UserRepository users;
    private final CoachAthleteRepository athletes;
    private final CoachLinkGrantRepository grants;

    void requireCoach(long id) {
        var coach = coaches.findByUserId(id).orElseThrow(ApiException::forbidden);
        if (coach.getStatus() != CoachStatus.APPROVED || coach.getUser().getRole() != Role.COACH
                || coach.getUser().getStatus() != AccountStatus.ACTIVE) throw ApiException.forbidden();
    }

    boolean eligible(long coach, UserAccount user) {
        return user.getId() != coach && user.getRole() == Role.ATHLETE
                && user.getStatus() == AccountStatus.ACTIVE && user.isEmailVerified()
                && grants.existsByCoachIdAndUserIdAndRevokedAtIsNull(coach, user.getId());
    }

    Optional<UserAccount> account(String email, boolean lock) {
        if (email == null) return Optional.empty();
        if (!lock) return users.findByEmail(email);
        users.serializeEmail(email);
        return users.findForUpdateByEmail(email);
    }

    Optional<CoachAthlete> existing(long coach, String email, Optional<UserAccount> account) {
        var row = account.flatMap(u -> athletes.findByCoachIdAndUserId(coach, u.getId()));
        return row.isPresent() || email == null ? row : athletes.findByCoachIdAndEmail(coach, email);
    }

    CoachAthlete lock(long coach, long id) {
        return athletes.findByCoachIdAndId(coach, id).orElseThrow(ApiException::notFound);
    }

    static void requireActive(CoachAthlete row) {
        if (row.getArchivedAt() != null) throw ApiException.conflict("ARCHIVED");
    }
}
