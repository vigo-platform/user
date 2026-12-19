package ir.vigoapp.user.service.athlete;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.athlete.InvitationStatus;
import ir.vigoapp.user.dto.athlete.Athletes.Invitation;
import ir.vigoapp.user.entity.athlete.AthleteInvitation;
import ir.vigoapp.user.entity.athlete.CoachAthlete;
import ir.vigoapp.user.logging.OperationLog;
import ir.vigoapp.user.repository.athlete.AthleteInvitationRepository;
import ir.vigoapp.user.repository.athlete.DashboardQueries;
import ir.vigoapp.user.security.PublicSubmissionRateLimiter;
import ir.vigoapp.user.service.OpaqueTokens;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

@Component
@Slf4j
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
            if (invite.pendingAt(now)) {
                log.atWarn().addKeyValue("event", "athlete_invitation_issue_rejected").addKeyValue("result", "REJECTED")
                        .addKeyValue("reason", "INVITATION_PENDING").addKeyValue("coach_id", row.getCoachId())
                        .addKeyValue("athlete_id", row.getId()).addKeyValue("invitation_id", invite.getId())
                        .addKeyValue("generation", invite.getGeneration()).log("Athlete already has a pending invitation.");
                throw ApiException.conflict("INVITATION_PENDING");
            }
            invite.close("EXPIRED", now);
            invitations.flush();
        });
        return issue(row, new AthleteInvitation(row, now), now);
    }

    Invitation issue(CoachAthlete row, AthleteInvitation invite, Instant now) {
        var operation = new OperationLog(log, invite.getGeneration() == 0 ? "CREATE" : "RESEND");
        mail.requireDeliverable(invite.getEmail());
        destinations.requireAllowed(OpaqueTokens.digest(invite.getEmail()));
        invitations.serializeCodeIssuance();
        var legacy = invitations.findByCodeLookupHmacIsNullAndStatusAndExpiresAtAfter(InvitationStatus.PENDING, Instant.now());
        String code;
        String digest;
        String lookupDigest;
        boolean legacyCollision;
        do {
            code = mail.newCode();
            var digests = mail.issueDigests(code);
            digest = digests.forEmail(invite.getEmail());
            lookupDigest = digests.lookup();
            legacyCollision = legacy.stream().anyMatch(digests::matchesLegacy);
        } while (legacyCollision || invitations.existsByCodeLookupHmac(lookupDigest)
                || invitations.existsByEmailAndCodeHmac(invite.getEmail(), digest));
        invite.issue(digest, lookupDigest, now);
        invitations.saveAndFlush(invite);
        mail.queue(invite, code);
        var issued = queries.invitation(row.getCoachId(), invite.getId(), code);
        operation.put("coach_id", row.getCoachId()).put("athlete_id", row.getId())
                .put("invitation_id", invite.getId()).put("generation", invite.getGeneration())
                .put("stream_id", invite.getStreamId().toString()).put("invitation_status", invite.getStatus().name())
                .put("delivery_status", invite.getDeliveryStatus().name()).put("expires_at", invite.getExpiresAt().toString())
                .afterTransaction("athlete_invitation_issued", "Athlete invitation queued in outbox.");
        return issued;
    }
}
