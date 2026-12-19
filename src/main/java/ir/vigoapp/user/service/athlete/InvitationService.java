package ir.vigoapp.user.service.athlete;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.athlete.InvitationStatus;
import ir.vigoapp.user.domain.athlete.LinkMethod;
import ir.vigoapp.user.dto.Views.Paged;
import ir.vigoapp.user.dto.athlete.Athletes.Invitation;
import ir.vigoapp.user.entity.athlete.AthleteInvitation;
import ir.vigoapp.user.logging.OperationLog;
import ir.vigoapp.user.repository.athlete.AthleteInvitationRepository;
import ir.vigoapp.user.repository.athlete.CoachAthleteRepository;
import ir.vigoapp.user.repository.athlete.DashboardQueries;
import ir.vigoapp.user.repository.athlete.DashboardQueries.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

@Service
@Slf4j
@RequiredArgsConstructor
@Transactional
public class InvitationService {
    private final AthleteAccess access;
    private final CoachAthleteRepository athletes;
    private final AthleteInvitationRepository invitations;
    private final InvitationIssuer issuer;
    private final DashboardQueries queries;

    public Optional<Invitation> create(long coach, long athleteId) {
        return perform("CREATE", coach, athleteId, null, operation -> {
            access.requireCoach(coach);
            return send(coach, athleteId, null, operation);
        });
    }

    public Optional<Invitation> resend(long coach, long id) {
        return perform("RESEND", coach, null, id, operation -> {
            access.requireCoach(coach);
            return send(coach, ownedAthlete(coach, id), id, operation);
        });
    }

    private Optional<Invitation> send(long coach, long athleteId, Long resendId, OperationLog operation) {
        operation.put("athlete_id", athleteId).put("phase", "ACCOUNT_ROSTER_LOCK");
        // Read a scalar first so we can take locks in email -> account -> athlete -> invitation order.
        String email = athletes.emailOf(coach, athleteId);
        var account = access.account(email, true);
        var row = access.lock(coach, athleteId);
        AthleteAccess.requireActive(row);
        if (!Objects.equals(row.getEmail(), email)) throw ApiException.conflict("EMAIL_CHANGED");
        if (row.getUserId() != null) throw ApiException.conflict("ALREADY_CONNECTED");
        if (email == null) {
            operation.put("reason", "INVITATION_EMAIL_REQUIRED");
            throw new IllegalArgumentException("Email required");
        }

        operation.put("account_exists", account.isPresent()).put("phase", "INVITATION_VALIDATION");
        var pending = resendId == null ? null : requirePending(athleteId, resendId, operation);
        if (account.isPresent()) {
            access.requireEligible(coach, account.get(), operation);
            invitations.closePending(athleteId, "EXISTING_ACCOUNT");
            row.connect(account.get(), LinkMethod.EXISTING_ACCOUNT);
            // The controller returns 409 after the link has committed.
            operation.put("outcome", "CONNECTED_EXISTING_ACCOUNT").put("user_id", account.get().getId())
                    .put("link_method", LinkMethod.EXISTING_ACCOUNT.name()).put("response_error_code", "ACCOUNT_ALREADY_EXISTS")
                    .afterTransaction("coach_invitation_write_completed", "Existing athlete connected instead of sending invitation.");
            return Optional.empty();
        }
        operation.put("phase", "INVITATION_ISSUE");
        return Optional.of(pending == null ? issuer.create(row) : issuer.issue(row, pending, Instant.now()));
    }

    public void revoke(long coach, long id) {
        perform("REVOKE", coach, null, id, operation -> {
            access.requireCoach(coach);
            long athleteId = ownedAthlete(coach, id);
            operation.put("athlete_id", athleteId);
            access.lock(coach, athleteId);
            var invite = requirePending(athleteId, id, operation);
            invite.close("COACH_REVOKED", Instant.now());
            operation.put("invitation_status", invite.getStatus().name()).put("outcome", invite.getStatus().name())
                    .put("revoke_reason", invite.getRevokeReason())
                    .afterTransaction("coach_invitation_write_completed", "Athlete invitation revoked.");
            return null;
        });
    }

    private long ownedAthlete(long coach, long id) {
        return invitations.ownedAthleteId(coach, id).orElseThrow(ApiException::notFound);
    }

    private AthleteInvitation requirePending(long athleteId, long id, OperationLog operation) {
        var pending = invitations.findByAthleteIdAndStatus(athleteId, InvitationStatus.PENDING);
        if (pending.isEmpty() || pending.get().getId() != id) {
            invitations.findById(id).ifPresent(invite -> operation.put("invitation_status", invite.getStatus().name())
                    .put("generation", invite.getGeneration()));
            operation.put("reason", pending.isPresent() ? "INVITATION_SUPERSEDED" : "INVITATION_NOT_PENDING");
            throw ApiException.conflict("INVITATION_NOT_PENDING");
        }
        var invite = pending.get();
        operation.put("invitation_status", invite.getStatus().name()).put("generation", invite.getGeneration());
        if (!invite.pendingAt(Instant.now())) {
            operation.put("reason", "INVITATION_EXPIRED");
            throw ApiException.conflict("INVITATION_NOT_PENDING");
        }
        return invite;
    }

    private static <T> T perform(String name, long coach, Long athleteId, Long invitationId,
                                 Function<OperationLog, T> action) {
        var operation = new OperationLog(log, name).put("coach_id", coach).put("actor_user_id", coach)
                .put("athlete_id", athleteId).put("invitation_id", invitationId);
        try {
            return action.apply(operation);
        } catch (RuntimeException error) {
            operation.apiFailure("coach_invitation_write_completed", error);
            throw error;
        }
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
