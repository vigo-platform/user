package ir.vigoapp.user.api.athlete;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.athlete.*;
import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.dto.Views.Paged;
import ir.vigoapp.user.dto.athlete.Athletes.*;
import ir.vigoapp.user.repository.athlete.DashboardQueries.Page;
import ir.vigoapp.user.security.PublicSubmissionRateLimiter;
import ir.vigoapp.user.service.athlete.AthleteService;
import ir.vigoapp.user.service.athlete.InvitationService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.Optional;

@RestController
@RequestMapping("/api/v1/coaches/me")
@PreAuthorize("hasRole('COACH')")
@RequiredArgsConstructor
public class CoachDashboardController {
    private final AthleteService athletes;
    private final InvitationService invitations;
    private final PublicSubmissionRateLimiter attempts = new PublicSubmissionRateLimiter(60, Duration.ofMinutes(1));

    private long coach(Authentication auth) {
        return Long.parseLong(auth.getName());
    }

    private long limitedCoach(Authentication auth, HttpServletRequest request) {
        attempts.requireAllowed("coach:" + auth.getName());
        attempts.requireAllowed("ip:" + request.getRemoteAddr());
        return coach(auth);
    }

    @PostMapping("/athletes/lookup")
    public Envelope<Lookup> lookup(Authentication auth, HttpServletRequest request,
                                   @Valid @RequestBody LookupRequest body) {
        return Envelope.ok(athletes.lookup(limitedCoach(auth, request), body.email()));
    }

    @PostMapping("/athletes")
    @ResponseStatus(HttpStatus.CREATED)
    public Envelope<Added> add(Authentication auth, HttpServletRequest request, @RequestBody ObjectNode body) {
        return Envelope.ok(athletes.add(limitedCoach(auth, request), Add.from(body)));
    }

    @GetMapping("/athletes")
    public Envelope<Paged<Athlete>> list(Authentication auth,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "createdAt,desc") String sort, @RequestParam(required = false) String q,
            @RequestParam(required = false) AthleteSource source, @RequestParam(required = false) AthleteStatus status,
            @RequestParam(defaultValue = "false") boolean archived) {
        return Envelope.ok(athletes.list(coach(auth), new Page(page, size, sort, q), source, status, archived));
    }

    @GetMapping("/athletes/{athleteId}")
    public Envelope<Athlete> detail(Authentication auth, @PathVariable @Positive long athleteId) {
        return Envelope.ok(athletes.detail(coach(auth), athleteId));
    }

    @PatchMapping("/athletes/{athleteId}")
    public Envelope<Athlete> edit(Authentication auth, HttpServletRequest request,
                                  @PathVariable @Positive long athleteId, @RequestBody ObjectNode body) {
        return Envelope.ok(athletes.edit(limitedCoach(auth, request), athleteId, new Edit(body)));
    }

    @DeleteMapping("/athletes/{athleteId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void archive(Authentication auth, @PathVariable @Positive long athleteId) {
        athletes.archive(coach(auth), athleteId);
    }

    @PostMapping("/athletes/{athleteId}/restore")
    public Envelope<Athlete> restore(Authentication auth, @PathVariable @Positive long athleteId) {
        return Envelope.ok(athletes.restore(coach(auth), athleteId));
    }

    @PostMapping("/athletes/{athleteId}/invitations")
    @ResponseStatus(HttpStatus.CREATED)
    public Envelope<Invitation> invite(Authentication auth, HttpServletRequest request,
                                       @PathVariable @Positive long athleteId) {
        return issued(invitations.create(limitedCoach(auth, request), athleteId));
    }

    @GetMapping("/athletes/{athleteId}/invitations")
    public Envelope<Paged<Invitation>> history(Authentication auth, @PathVariable @Positive long athleteId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "createdAt,desc") String sort,
            @RequestParam(required = false) InvitationStatus status) {
        return Envelope.ok(invitations.list(coach(auth), new Page(page, size, sort, null), athleteId, status));
    }

    @GetMapping("/athlete-invitations")
    public Envelope<Paged<Invitation>> invitations(Authentication auth,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "createdAt,desc") String sort, @RequestParam(required = false) String q,
            @RequestParam(required = false) @Positive Long athleteId,
            @RequestParam(required = false) InvitationStatus status) {
        return Envelope.ok(invitations.list(coach(auth), new Page(page, size, sort, q), athleteId, status));
    }

    @GetMapping("/athlete-invitations/{invitationId}")
    public Envelope<Invitation> invitation(Authentication auth, @PathVariable @Positive long invitationId) {
        return Envelope.ok(invitations.detail(coach(auth), invitationId));
    }

    @PostMapping("/athlete-invitations/{invitationId}/resend")
    public Envelope<Invitation> resend(Authentication auth, HttpServletRequest request,
                                       @PathVariable @Positive long invitationId) {
        return issued(invitations.resend(limitedCoach(auth, request), invitationId));
    }

    @PostMapping("/athlete-invitations/{invitationId}/revoke")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(Authentication auth, @PathVariable @Positive long invitationId) {
        invitations.revoke(coach(auth), invitationId);
    }

    private Envelope<Invitation> issued(Optional<Invitation> result) {
        return Envelope.ok(result.orElseThrow(() -> ApiException.conflict("ACCOUNT_ALREADY_EXISTS")));
    }
}
