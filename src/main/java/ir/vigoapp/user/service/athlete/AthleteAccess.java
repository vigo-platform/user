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
import ir.vigoapp.user.logging.OperationLog;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
@Slf4j
@RequiredArgsConstructor
class AthleteAccess {
    private final CoachRepository coaches;
    private final UserRepository users;
    private final CoachAthleteRepository athletes;

    void requireCoach(long id) {
        var coach = coaches.findByUserId(id).orElseThrow(() -> coachDenied(id, "COACH_PROFILE_NOT_FOUND"));
        if (coach.getStatus() != CoachStatus.APPROVED) throw coachDenied(id, "COACH_NOT_APPROVED");
        if (coach.getUser().getRole() != Role.COACH) throw coachDenied(id, "COACH_ROLE_INVALID");
        if (coach.getUser().getStatus() != AccountStatus.ACTIVE) throw coachDenied(id, "COACH_INACTIVE");
    }

    private static ApiException coachDenied(long coach, String reason) {
        log.atWarn().addKeyValue("event", "coach_athlete_access_rejected").addKeyValue("result", "REJECTED")
                .addKeyValue("coach_id", coach).addKeyValue("reason", reason).addKeyValue("error_code", "FORBIDDEN")
                .log("Coach dashboard access rejected.");
        return ApiException.forbidden();
    }

    String eligibilityRejection(long coach, UserAccount user) {
        // Adding an existing athlete to a coach's roster does not require prior consent.
        if (user.getId() == coach) return "SELF_ACCOUNT";
        if (user.getRole() != Role.ATHLETE) return "ACCOUNT_ROLE_INVALID";
        if (user.getStatus() != AccountStatus.ACTIVE) return "ACCOUNT_INACTIVE";
        if (!user.isEmailVerified()) return "ACCOUNT_EMAIL_UNVERIFIED";
        return null;
    }

    void requireEligible(long coach, UserAccount user, OperationLog operation) {
        String reason = eligibilityRejection(coach, user);
        if (reason != null) {
            operation.put("reason", reason);
            throw ApiException.conflict("NOT_ELIGIBLE");
        }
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

    Optional<CoachAthlete> existingForAdd(long coach, String email, Optional<UserAccount> account) {
        var row = account.flatMap(u -> athletes.findForUpdateByCoachIdAndUserId(coach, u.getId()));
        return row.isPresent() || email == null ? row : athletes.findForUpdateByCoachIdAndEmail(coach, email);
    }

    CoachAthlete lock(long coach, long id) {
        return athletes.findByCoachIdAndId(coach, id).orElseThrow(ApiException::notFound);
    }

    void requireRoster(long coach, long id) {
        if (!athletes.existsByCoachIdAndId(coach, id)) throw ApiException.notFound();
    }

    static void requireActive(CoachAthlete row) {
        if (row.getArchivedAt() != null) throw ApiException.conflict("ARCHIVED");
    }
}
