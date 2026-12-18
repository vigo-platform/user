package ir.vigoapp.user.service.athlete;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.athlete.InvitationStatus;
import ir.vigoapp.user.domain.athlete.LinkMethod;
import ir.vigoapp.user.dto.Views.Paged;
import ir.vigoapp.user.dto.athlete.Athletes.Invitation;
import ir.vigoapp.user.entity.athlete.AthleteInvitation;
import ir.vigoapp.user.repository.athlete.AthleteInvitationRepository;
import ir.vigoapp.user.repository.athlete.CoachAthleteRepository;
import ir.vigoapp.user.repository.athlete.DashboardQueries;
import ir.vigoapp.user.repository.athlete.DashboardQueries.Page;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Transactional
public class InvitationService {
    private final AthleteAccess access;
    private final CoachAthleteRepository athletes;
    private final AthleteInvitationRepository invitations;
    private final InvitationIssuer issuer;
    private final DashboardQueries queries;

    public Optional<Invitation> create(long coach, long athleteId) {
        access.requireCoach(coach);
        return send(coach, athleteId, null);
    }

    public Optional<Invitation> resend(long coach, long id) {
        access.requireCoach(coach);
        return send(coach, ownedAthlete(coach, id), id);
    }

    private Optional<Invitation> send(long coach, long athleteId, Long resendId) {
        // Read a scalar first so we can take locks in email -> account -> athlete -> invitation order.
        String email = athletes.emailOf(coach, athleteId);
        var account = access.account(email, true);
        var row = access.lock(coach, athleteId);
        AthleteAccess.requireActive(row);
        if (!Objects.equals(row.getEmail(), email)) throw ApiException.conflict("EMAIL_CHANGED");
        if (row.getUserId() != null) throw ApiException.conflict("ALREADY_CONNECTED");
        if (email == null) throw new IllegalArgumentException("Email required");

        var pending = resendId == null ? null : requirePending(athleteId, resendId);
        if (account.isPresent()) {
            if (!access.eligible(coach, account.get())) throw ApiException.conflict("NOT_ELIGIBLE");
            invitations.closePending(athleteId, "EXISTING_ACCOUNT");
            row.connect(account.get(), LinkMethod.EXISTING_ACCOUNT);
            // The controller returns 409 after the link has committed.
            return Optional.empty();
        }
        return Optional.of(pending == null ? issuer.create(row) : issuer.issue(row, pending, Instant.now()));
    }

    public void revoke(long coach, long id) {
        access.requireCoach(coach);
        long athleteId = ownedAthlete(coach, id);
        access.lock(coach, athleteId);
        requirePending(athleteId, id).close("COACH_REVOKED", Instant.now());
    }

    private long ownedAthlete(long coach, long id) {
        return invitations.ownedAthleteId(coach, id).orElseThrow(ApiException::notFound);
    }

    private AthleteInvitation requirePending(long athleteId, long id) {
        return invitations.findByAthleteIdAndStatus(athleteId, InvitationStatus.PENDING)
                .filter(invite -> invite.getId() == id && invite.pendingAt(Instant.now()))
                .orElseThrow(() -> ApiException.conflict("INVITATION_NOT_PENDING"));
    }

    @Transactional(readOnly = true)
    public Invitation detail(long coach, long id) {
        access.requireCoach(coach);
        return queries.invitation(coach, id, null);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Paged<Invitation> list(long coach, Page page, Long athleteId, InvitationStatus status) {
        access.requireCoach(coach);
        if (athleteId != null && !athletes.existsByCoachIdAndId(coach, athleteId)) throw ApiException.notFound();
        return queries.invitations(coach, page, athleteId, status);
    }
}
