package ir.vigoapp.user.service.athlete;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.athlete.InvitationStatus;
import ir.vigoapp.user.dto.athlete.Athletes.Invitation;
import ir.vigoapp.user.entity.athlete.AthleteInvitation;
import ir.vigoapp.user.entity.athlete.CoachAthlete;
import ir.vigoapp.user.repository.athlete.AthleteInvitationRepository;
import ir.vigoapp.user.repository.athlete.DashboardQueries;
import ir.vigoapp.user.security.PublicSubmissionRateLimiter;
import ir.vigoapp.user.service.OpaqueTokens;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

@Component
@RequiredArgsConstructor
class InvitationIssuer {
    private final AthleteInvitationRepository invitations;
    private final DashboardQueries queries;
    private final InvitationMail mail;
    private final PublicSubmissionRateLimiter destinations = new PublicSubmissionRateLimiter(5, Duration.ofMinutes(15));

    // Caller owns the email and roster locks. Release the partial unique index before reissuing.
    Invitation create(CoachAthlete row) {
        var current = invitations.findByAthleteIdAndStatus(row.getId(), InvitationStatus.PENDING);
        var now = Instant.now();
        current.ifPresent(invite -> {
            if (invite.pendingAt(now)) throw ApiException.conflict("INVITATION_PENDING");
            invite.close("EXPIRED", now);
            invitations.flush();
        });
        return issue(row, new AthleteInvitation(row, now), now);
    }

    Invitation issue(CoachAthlete row, AthleteInvitation invite, Instant now) {
        mail.requireDeliverable(invite.getEmail());
        destinations.requireAllowed(OpaqueTokens.digest(invite.getEmail()));
        String code;
        String digest;
        do {
            code = mail.newCode();
            digest = mail.digest(invite.getEmail(), code);
        } while (invitations.existsByEmailAndCodeHmac(invite.getEmail(), digest));
        invite.issue(digest, now);
        invitations.saveAndFlush(invite);
        mail.queue(invite, code);
        return queries.invitation(row.getCoachId(), invite.getId(), code);
    }
}
