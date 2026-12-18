package ir.vigoapp.user.service.athlete;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.athlete.AthleteSource;
import ir.vigoapp.user.domain.athlete.AthleteStatus;
import ir.vigoapp.user.domain.athlete.LinkMethod;
import ir.vigoapp.user.dto.Views.Paged;
import ir.vigoapp.user.dto.athlete.Athletes.*;
import ir.vigoapp.user.entity.athlete.CoachAthlete;
import ir.vigoapp.user.repository.athlete.AthleteInvitationRepository;
import ir.vigoapp.user.repository.athlete.CoachAthleteRepository;
import ir.vigoapp.user.repository.athlete.DashboardQueries;
import ir.vigoapp.user.repository.athlete.DashboardQueries.Page;
import ir.vigoapp.user.service.Identifiers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Objects;

import static ir.vigoapp.user.domain.athlete.LookupStatus.*;

@Service
@Slf4j
@RequiredArgsConstructor
@Transactional
public class AthleteService {
    private final AthleteAccess access;
    private final CoachAthleteRepository athletes;
    private final AthleteInvitationRepository invitations;
    private final InvitationIssuer issuer;
    private final DashboardQueries queries;

    @Transactional(readOnly = true)
    public Lookup lookup(long coach, String rawEmail) {
        access.requireCoach(coach);
        String email = Identifiers.email(rawEmail);
        log.atInfo().addKeyValue("event", "coach_athlete_lookup").addKeyValue("coach_id", coach)
                .log("Coach requested athlete lookup.");
        var account = access.account(email, false);
        var existing = access.existing(coach, email, account);
        if (existing.isPresent()) {
            var row = existing.get();
            return new Lookup(row.getArchivedAt() == null ? ALREADY_ADDED : ARCHIVED, false, null, row.getId());
        }
        if (account.isEmpty()) return new Lookup(NOT_FOUND, true, null, null);
        if (!access.eligible(coach, account.get())) return new Lookup(NOT_ELIGIBLE, false, null, null);
        return new Lookup(FOUND, true, Account.of(account.get()), null);
    }

    public Added add(long coach, Add request) {
        access.requireCoach(coach);
        String email = request.email() == null ? null : Identifiers.email(request.email());
        if (request.sendInvitation() && email == null) throw new IllegalArgumentException();
        var account = access.account(email, true);
        access.existing(coach, email, account).ifPresent(row -> { throw new DuplicateAthlete(row); });

        var row = new CoachAthlete(coach, AthleteSource.COACH_ADDED);
        row.setDescription(description(request.description()));
        if (account.isPresent()) {
            if (!access.eligible(coach, account.get())) throw ApiException.conflict("NOT_ELIGIBLE");
            row.connect(account.get(), LinkMethod.EXISTING_ACCOUNT);
        } else {
            row.setFirstName(Identifiers.name(request.firstName()));
            row.setLastName(Identifiers.name(request.lastName()));
            row.setEmail(email);
            row.setPhoneNumber(phone(request.phoneNumber()));
        }
        athletes.saveAndFlush(row);
        Invitation invitation = account.isEmpty() && request.sendInvitation() ? issuer.create(row) : null;
        return new Added(queries.athlete(coach, row.getId()), invitation);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Paged<Athlete> list(long coach, Page page, AthleteSource source, AthleteStatus status, boolean archived) {
        access.requireCoach(coach);
        return queries.athletes(coach, page, source, status, archived);
    }

    @Transactional(readOnly = true)
    public Athlete detail(long coach, long id) {
        access.requireCoach(coach);
        return queries.athlete(coach, id);
    }

    public Athlete edit(long coach, long id, Edit edit) {
        access.requireCoach(coach);
        String email = edit.has("email") && edit.value("email") != null ? Identifiers.email(edit.value("email")) : null;
        var account = access.account(email, true);
        var row = access.lock(coach, id);
        AthleteAccess.requireActive(row);
        if (row.getUserId() != null && edit.changesIdentity()) throw ApiException.conflict("CONNECTED_IDENTITY");
        if (edit.has("description")) row.setDescription(description(edit.value("description")));
        if (edit.has("firstName")) row.setFirstName(Identifiers.name(edit.value("firstName")));
        if (edit.has("lastName")) row.setLastName(Identifiers.name(edit.value("lastName")));
        if (edit.has("phoneNumber")) row.setPhoneNumber(phone(edit.value("phoneNumber")));
        if (edit.has("email") && !Objects.equals(row.getEmail(), email)) {
            access.existing(coach, email, account).ifPresent(other -> { throw new DuplicateAthlete(other); });
            if (account.isPresent() && !access.eligible(coach, account.get())) throw ApiException.conflict("NOT_ELIGIBLE");
            invitations.closePending(id, "EMAIL_CHANGED");
            row.setEmail(email);
            account.ifPresent(user -> row.connect(user, LinkMethod.EXISTING_ACCOUNT));
        }
        athletes.flush();
        return queries.athlete(coach, id);
    }

    public void archive(long coach, long id) {
        access.requireCoach(coach);
        var row = access.lock(coach, id);
        if (row.getArchivedAt() == null) {
            row.setArchivedAt(Instant.now());
            invitations.closePending(id, "ARCHIVED");
        }
    }

    public Athlete restore(long coach, long id) {
        access.requireCoach(coach);
        var row = access.lock(coach, id);
        if (row.getArchivedAt() == null) throw ApiException.conflict("NOT_ARCHIVED");
        row.setArchivedAt(null);
        athletes.flush();
        return queries.athlete(coach, id);
    }

    private static String phone(String value) {
        return value == null ? null : Identifiers.phone(value);
    }

    private static String description(String value) {
        if (value == null || value.isBlank()) return null;
        String text = value.strip();
        if (text.codePointCount(0, text.length()) > 2000) throw new IllegalArgumentException();
        return text;
    }
}
