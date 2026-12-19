package ir.vigoapp.user.service.athlete;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.athlete.AthleteSource;
import ir.vigoapp.user.domain.athlete.AthleteStatus;
import ir.vigoapp.user.domain.athlete.LinkMethod;
import ir.vigoapp.user.dto.Views.Paged;
import ir.vigoapp.user.dto.athlete.Athletes.*;
import ir.vigoapp.user.entity.athlete.CoachAthlete;
import ir.vigoapp.user.logging.OperationLog;
import ir.vigoapp.user.repository.athlete.AthleteInvitationRepository;
import ir.vigoapp.user.repository.athlete.CoachAthleteRepository;
import ir.vigoapp.user.repository.athlete.DashboardQueries;
import ir.vigoapp.user.repository.athlete.DashboardQueries.Page;
import ir.vigoapp.user.service.Identifiers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.event.Level;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Objects;
import java.util.function.Function;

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
        var operation = operation("LOOKUP", coach, null);
        try {
            access.requireCoach(coach);
            String email = Identifiers.email(rawEmail);
            var account = access.account(email, false);
            var existing = access.existing(coach, email, account);
            operation.put("account_exists", account.isPresent());
            String eligibility = account.map(user -> access.eligibilityRejection(coach, user)).orElse(null);
            Lookup lookup;
            String reason;
            if (existing.isPresent()) {
                var row = existing.get();
                if (row.getArchivedAt() == null && row.getUserId() == null && account.isPresent() && eligibility == null) {
                    lookup = new Lookup(FOUND, true, Account.of(account.get()), row.getId());
                    reason = "EXISTING_ROSTER_CAN_CONNECT";
                } else {
                    lookup = new Lookup(row.getArchivedAt() == null ? ALREADY_ADDED : ARCHIVED, false, null, row.getId());
                    reason = row.getArchivedAt() != null ? "ROSTER_ARCHIVED" :
                            row.getUserId() != null ? "ROSTER_ALREADY_CONNECTED" :
                                    eligibility != null ? eligibility : "ROSTER_ALREADY_ADDED";
                }
            } else if (account.isEmpty()) {
                lookup = new Lookup(NOT_FOUND, true, null, null);
                reason = "ACCOUNT_NOT_REGISTERED";
            } else if (eligibility != null) {
                lookup = new Lookup(NOT_ELIGIBLE, false, null, null);
                reason = eligibility;
            } else {
                lookup = new Lookup(FOUND, true, Account.of(account.get()), null);
                reason = "ELIGIBLE_ACCOUNT";
            }
            operation.put("athlete_id", lookup.athleteId());
            if (lookup.user() != null) operation.put("user_id", lookup.user().id());
            operation.event("coach_athlete_lookup", Level.INFO).addKeyValue("result", "SUCCESS")
                    .addKeyValue("lookup_status", lookup.status().name()).addKeyValue("can_be_added", lookup.canBeAdded())
                    .addKeyValue("reason", reason).log("Coach athlete lookup completed.");
            return lookup;
        } catch (RuntimeException error) {
            operation.apiFailure("coach_athlete_lookup", error);
            throw error;
        }
    }

    public Added add(long coach, Add request) {
        return write("ADD", coach, null, operation -> {
            operation.put("invitation_requested", request.sendInvitation());
            var added = add(coach, request, operation);
            describe(operation, added.athlete());
            if (added.invitation() != null) operation.put("invitation_id", added.invitation().id());
            return added;
        });
    }

    private Added add(long coach, Add request, OperationLog operation) {
        access.requireCoach(coach);
        String email = request.email() == null ? null : Identifiers.email(request.email());
        if (request.sendInvitation() && email == null) {
            operation.put("reason", "INVITATION_EMAIL_REQUIRED");
            throw new IllegalArgumentException();
        }
        operation.put("phase", "ACCOUNT_LOOKUP");
        var account = access.account(email, true);
        operation.put("account_exists", account.isPresent());
        var existing = access.existingForAdd(coach, email, account);
        if (existing.isPresent()) {
            var row = existing.get();
            operation.put("athlete_id", row.getId()).put("reused_roster", true);
            if (row.getArchivedAt() != null || row.getUserId() != null || account.isEmpty())
                throw new DuplicateAthlete(row);
            access.requireEligible(coach, account.get(), operation);
            invitations.closePending(row.getId(), "EXISTING_ACCOUNT");
            row.connect(account.get(), LinkMethod.EXISTING_ACCOUNT);
            athletes.flush();
            return new Added(queries.athlete(coach, row.getId()), null);
        }

        operation.put("phase", "ROSTER_CREATE").put("reused_roster", false);
        var row = new CoachAthlete(coach, AthleteSource.COACH_ADDED);
        row.setDescription(description(request.description()));
        if (account.isPresent()) {
            access.requireEligible(coach, account.get(), operation);
            row.connect(account.get(), LinkMethod.EXISTING_ACCOUNT);
        } else {
            row.setFirstName(Identifiers.name(request.firstName()));
            row.setLastName(Identifiers.name(request.lastName()));
            row.setEmail(email);
            row.setPhoneNumber(phone(request.phoneNumber()));
        }
        athletes.saveAndFlush(row);
        operation.put("athlete_id", row.getId()).put("phase", "INVITATION_ISSUE");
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
        return write("EDIT", coach, id, operation -> {
            var result = edit(coach, id, edit, operation);
            describe(operation, result);
            return result;
        });
    }

    private Athlete edit(long coach, long id, Edit edit, OperationLog operation) {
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
            account.ifPresent(user -> access.requireEligible(coach, user, operation));
            invitations.closePending(id, "EMAIL_CHANGED");
            row.setEmail(email);
            account.ifPresent(user -> row.connect(user, LinkMethod.EXISTING_ACCOUNT));
        }
        athletes.flush();
        return queries.athlete(coach, id);
    }

    public void archive(long coach, long id) {
        write("ARCHIVE", coach, id, operation -> {
            access.requireCoach(coach);
            var row = access.lock(coach, id);
            boolean changed = row.getArchivedAt() == null;
            if (changed) {
                row.setArchivedAt(Instant.now());
                invitations.closePending(id, "ARCHIVED");
            }
            operation.put("archived", true).put("changed", changed);
            return null;
        });
    }

    public Athlete restore(long coach, long id) {
        return write("RESTORE", coach, id, operation -> {
            access.requireCoach(coach);
            var row = access.lock(coach, id);
            if (row.getArchivedAt() == null) throw ApiException.conflict("NOT_ARCHIVED");
            row.setArchivedAt(null);
            athletes.flush();
            var result = queries.athlete(coach, id);
            describe(operation, result);
            return result;
        });
    }

    private static OperationLog operation(String name, long coach, Long athleteId) {
        return new OperationLog(log, name).put("coach_id", coach).put("actor_user_id", coach)
                .put("athlete_id", athleteId);
    }

    private static void describe(OperationLog operation, Athlete athlete) {
        operation.put("athlete_id", athlete.id()).put("user_id", athlete.userId())
                .put("athlete_status", athlete.status().name()).put("archived", athlete.archived())
                .put("source", athlete.source().name());
    }

    private static <T> T write(String name, long coach, Long athleteId, Function<OperationLog, T> action) {
        var operation = operation(name, coach, athleteId);
        try {
            T result = action.apply(operation);
            operation.put("phase", "TRANSACTION_COMMIT");
            operation.afterTransaction("coach_athlete_write_completed", "Coach athlete write completed.");
            return result;
        } catch (RuntimeException error) {
            if (error instanceof DuplicateAthlete duplicate) operation.put("athlete_id", duplicate.athleteId);
            operation.apiFailure("coach_athlete_write_completed", error);
            throw error;
        }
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
