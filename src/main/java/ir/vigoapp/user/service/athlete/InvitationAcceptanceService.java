package ir.vigoapp.user.service.athlete;

import com.google.protobuf.Timestamp;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import ir.vigoapp.contracts.user.v1.CompleteAthleteInvitationRequest;
import ir.vigoapp.contracts.user.v1.CompleteAthleteInvitationResponse;
import ir.vigoapp.contracts.user.v1.ValidateAthleteInvitationRequest;
import ir.vigoapp.contracts.user.v1.ValidateAthleteInvitationResponse;
import ir.vigoapp.user.domain.AccountStatus;
import ir.vigoapp.user.domain.CoachStatus;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.domain.athlete.InvitationStatus;
import ir.vigoapp.user.domain.athlete.LinkMethod;
import ir.vigoapp.user.entity.CoachProfile;
import ir.vigoapp.user.entity.UserAccount;
import ir.vigoapp.user.entity.athlete.AthleteInvitation;
import ir.vigoapp.user.entity.athlete.CoachAthlete;
import ir.vigoapp.user.entity.athlete.CoachLinkGrant;
import ir.vigoapp.user.logging.OperationLog;
import ir.vigoapp.user.logging.SafeFailureDiagnostics;
import ir.vigoapp.user.repository.CoachRepository;
import ir.vigoapp.user.repository.UserRepository;
import ir.vigoapp.user.repository.athlete.AthleteInvitationRepository;
import ir.vigoapp.user.repository.athlete.CoachAthleteRepository;
import ir.vigoapp.user.repository.athlete.CoachLinkGrantRepository;
import ir.vigoapp.user.service.CredentialService;
import ir.vigoapp.user.service.Identifiers;
import ir.vigoapp.user.service.OpaqueTokens;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.event.Level;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

import static io.grpc.Status.*;

@Service
@Slf4j
@RequiredArgsConstructor
public class InvitationAcceptanceService {
    private static final String VALIDATE = "VALIDATE";
    private static final String COMPLETE = "COMPLETE";
    private final InvitationMail mail;
    private final AthleteInvitationRepository invitations;
    private final CoachAthleteRepository athletes;
    private final CoachLinkGrantRepository grants;
    private final CoachRepository coaches;
    private final UserRepository users;
    private final CredentialService credentials;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ValidateAthleteInvitationResponse validate(ValidateAthleteInvitationRequest request) {
        var attempt = new OperationLog(log, "VALIDATE_INVITATION").put("stage", VALIDATE);
        try {
            var response = validate(request, attempt);
            attempt.event("athlete_invitation_validated", Level.INFO).addKeyValue("result", "SUCCESS")
                    .addKeyValue("grpc_status", Status.Code.OK).log("Athlete invitation validated.");
            return response;
        } catch (RuntimeException error) {
            logFailure(attempt, error);
            throw error;
        }
    }

    private ValidateAthleteInvitationResponse validate(ValidateAthleteInvitationRequest request, OperationLog attempt) {
        attempt.put("phase", "INPUT_VALIDATION");
        if (!request.getCode().matches("[A-Z0-9]{5}"))
            throw reject(VALIDATE, 0, INVALID_ARGUMENT, "INVALID_CODE_FORMAT");
        attempt.put("phase", "CODE_LOOKUP");
        Instant now = Instant.now();
        var digests = mail.lookupDigests(request.getCode());
        if (digests == null) throw reject(VALIDATE, 0, NOT_FOUND, "INVITATION_NOT_FOUND");
        // The email field in the 3.2.0 request is intentionally ignored. Resolve the destination from the code.
        var indexed = invitations.findByCodeLookupHmac(digests.lookup());
        var legacy = invitations.findByCodeLookupHmacIsNullAndStatusAndExpiresAtAfter(InvitationStatus.PENDING, now)
                .stream().filter(digests::matchesLegacy).limit(2).toList();
        var liveIndexed = indexed.filter(i -> i.pendingAt(now));
        if (legacy.size() > 1 || (!legacy.isEmpty() && liveIndexed.isPresent()))
            throw reject(VALIDATE, 0, NOT_FOUND, "AMBIGUOUS_INVITATION_CODE");
        var invite = legacy.isEmpty()
                ? indexed.orElseThrow(() -> reject(VALIDATE, 0, NOT_FOUND, "INVITATION_NOT_FOUND"))
                : legacy.getFirst();
        String email = email(invite.getEmail(), VALIDATE, invite.getId());
        long id = invite.getId();
        describeInvitation(attempt, invite);
        attempt.put("phase", "INVITATION_STATE");
        checkPending(VALIDATE, invite, now);
        attempt.put("phase", "ROSTER_VALIDATION");
        var row = athletes.findById(invite.getAthleteId())
                .orElseThrow(() -> invalidSelection(VALIDATE, id, "ROSTER_NOT_FOUND"));
        attempt.put("coach_id", row.getCoachId());
        checkRoster(VALIDATE, invite, row, email);
        attempt.put("phase", "COACH_VALIDATION");
        var coach = coaches.findByUserId(row.getCoachId())
                .orElseThrow(() -> invalidSelection(VALIDATE, id, "COACH_NOT_FOUND"));
        checkCoach(VALIDATE, id, coach);

        // These checks used to happen only after OTP/password. Repeat them under lock at completion.
        attempt.put("phase", "ACCOUNT_ELIGIBILITY");
        var account = users.findByEmail(email);
        attempt.put("account_exists", account.isPresent()).put("account_path", account.isPresent() ? "EXISTING_ACCOUNT" : "NEW_ACCOUNT");
        if (account.isPresent()) {
            checkExistingAccount(VALIDATE, id, row, account.get());
        } else {
            checkNames(VALIDATE, id, row);
            if (credentials.hasActiveCoachInvitation(email, now))
                throw reject(VALIDATE, id, FAILED_PRECONDITION, "ACTIVE_COACH_APPROVAL_INVITATION");
        }
        var expiry = invite.getExpiresAt();
        return ValidateAthleteInvitationResponse.newBuilder()
                .setInvitationId(id).setAthleteId(invite.getAthleteId())
                .setEmail(email).setGeneration(invite.getGeneration())
                .setExpiresAt(Timestamp.newBuilder().setSeconds(expiry.getEpochSecond()).setNanos(expiry.getNano()))
                .build();
    }

    /** Auth attests OTP and the account proof. Never depend on an SMTP delivery receipt. */
    @Transactional
    public CompleteAthleteInvitationResponse complete(CompleteAthleteInvitationRequest request) {
        var attempt = new OperationLog(log, "COMPLETE_INVITATION").put("stage", COMPLETE)
                .put("requested_generation", request.getGeneration())
                .put("account_path", request.hasNewPasswordHash() ? "NEW_ACCOUNT" :
                        request.hasExistingAccount() ? "EXISTING_ACCOUNT" : "UNSPECIFIED")
                .put("proof_type", request.getAccountProofCase().name());
        if (request.getInvitationId() > 0) attempt.put("invitation_id", request.getInvitationId())
                .put("requested_invitation_id", request.getInvitationId());
        try {
            var result = complete(request, attempt);
            attempt.put("user_id", result.getUserId()).put("athlete_id", result.getAthleteId())
                    .put("account_created", result.getAccountCreated());
            attempt.afterTransaction("athlete_invitation_acceptance_completed", "Athlete invitation acceptance completed.");
            return result;
        } catch (RuntimeException error) {
            logFailure(attempt, error);
            throw error;
        }
    }

    private CompleteAthleteInvitationResponse complete(CompleteAthleteInvitationRequest request, OperationLog attempt) {
        attempt.put("phase", "INPUT_VALIDATION");
        long id = request.getInvitationId();
        String email = email(request.getEmail(), COMPLETE, id);
        checkProof(request);
        String completion = OpaqueTokens.digest(request.getCompletionId());
        String fingerprint = OpaqueTokens.digest(request.toBuilder().setEmail(email).build().toByteArray());
        attempt.put("phase", "COMPLETION_LOCK");
        invitations.serializeCompletion(completion);
        var prior = invitations.findByCompletionHash(completion);
        if (prior.isPresent()) return replay(prior.get(), fingerprint, attempt);

        // All signup/issuance operations serialize by normalized email, even without an existing account.
        // Lock order: completion -> email -> account -> selected roster -> selected invitation -> coach.
        attempt.put("phase", "EMAIL_ACCOUNT_LOCK");
        users.serializeEmail(email);
        var account = users.findForUpdateByEmail(email);
        attempt.put("account_exists", account.isPresent()).put("phase", "ROSTER_LOCK");
        long athleteId = invitations.athleteIdOf(id)
                .orElseThrow(() -> reject(COMPLETE, id, NOT_FOUND, "INVITATION_NOT_FOUND"));
        attempt.put("athlete_id", athleteId);
        var row = athletes.findForUpdateById(athleteId)
                .orElseThrow(() -> invalidSelection(COMPLETE, id, "ROSTER_NOT_FOUND"));
        attempt.put("coach_id", row.getCoachId()).put("phase", "INVITATION_LOCK");
        var invite = invitations.findForUpdateById(id)
                .orElseThrow(() -> reject(COMPLETE, id, NOT_FOUND, "INVITATION_NOT_FOUND"));
        describeInvitation(attempt, invite);
        attempt.put("phase", "INVITATION_STATE");
        if (completion.equals(invite.getCompletionHash())) return replay(invite, fingerprint, attempt);
        if (!email.equals(invite.getEmail())) throw invalidSelection(COMPLETE, id, "INVITATION_EMAIL_MISMATCH");
        if (invite.getGeneration() != request.getGeneration())
            throw invalidSelection(COMPLETE, id, "INVITATION_GENERATION_MISMATCH");
        checkPending(COMPLETE, invite, Instant.now());
        attempt.put("phase", "ROSTER_VALIDATION");
        checkRoster(COMPLETE, invite, row, email);
        attempt.put("phase", "COACH_VALIDATION");
        var coach = coaches.lockForInvitation(row.getCoachId())
                .orElseThrow(() -> invalidSelection(COMPLETE, id, "COACH_NOT_FOUND"));
        checkCoach(COMPLETE, id, coach);

        attempt.put("phase", "ACCOUNT_RESOLUTION");
        UserAccount user = resolveAccount(request, row, account.orElse(null));
        attempt.put("user_id", user.getId()).put("phase", "ROSTER_LINK");
        // Record explicit consent only for the selected coach; it is not required for direct roster addition.
        if (!grants.existsByCoachIdAndUserIdAndRevokedAtIsNull(row.getCoachId(), user.getId())) {
            grants.save(new CoachLinkGrant(row.getCoachId(), user.getId()));
        }
        Instant now = Instant.now();
        checkPending(COMPLETE, invite, now);
        row.connect(user, LinkMethod.DIRECT_OTP);
        invite.accept(user.getId(), request.hasNewPasswordHash(), completion, fingerprint, now);

        // Flush the selected acceptance first, then revoke only other PENDING rows in the same transaction.
        // Do not touch their roster entries or any historical invitation.
        attempt.put("phase", "REVOKE_COMPETING_INVITATIONS");
        int revoked = invitations.revokePendingForRegistration(email, id, now);
        attempt.put("phase", "TRANSACTION_COMMIT").put("invitation_status", invite.getStatus().name())
                .put("link_method", LinkMethod.DIRECT_OTP.name()).put("revoked_invitation_count", revoked)
                .put("idempotent_replay", false);
        return result(invite);
    }

    private String email(String raw, String stage, long id) {
        try {
            return mail.requireDeliverable(raw);
        } catch (IllegalArgumentException ex) {
            throw reject(stage, id, INVALID_ARGUMENT, "INVALID_EMAIL");
        }
    }

    private static void checkPending(String stage, AthleteInvitation invite, Instant now) {
        long id = invite.getId();
        if (invite.getStatus() == InvitationStatus.REVOKED && "ACCOUNT_REGISTERED".equals(invite.getRevokeReason()))
            throw invalidSelection(stage, id, "INVITATION_REVOKED_ACCOUNT_REGISTERED");
        if (invite.getStatus() != InvitationStatus.PENDING)
            throw invalidSelection(stage, id, "INVITATION_" + invite.getStatus().name());
        if (!invite.pendingAt(now)) throw invalidSelection(stage, id, "INVITATION_EXPIRED");
    }

    private static void checkRoster(String stage, AthleteInvitation invite, CoachAthlete row, String email) {
        long id = invite.getId();
        if (row.getArchivedAt() != null) throw invalidSelection(stage, id, "ROSTER_ARCHIVED");
        if (row.getUserId() != null) throw invalidSelection(stage, id, "ROSTER_ALREADY_CONNECTED");
        if (!email.equals(row.getEmail())) throw invalidSelection(stage, id, "ROSTER_EMAIL_MISMATCH");
    }

    private static void checkCoach(String stage, long id, CoachProfile coach) {
        if (coach.getStatus() != CoachStatus.APPROVED) throw invalidSelection(stage, id, "COACH_NOT_APPROVED");
        if (coach.getUser().getRole() != Role.COACH) throw invalidSelection(stage, id, "COACH_ROLE_INVALID");
        if (coach.getUser().getStatus() != AccountStatus.ACTIVE) throw invalidSelection(stage, id, "COACH_INACTIVE");
    }

    private static void checkNames(String stage, long id, CoachAthlete row) {
        try {
            Identifiers.name(row.getFirstName());
            Identifiers.name(row.getLastName());
        } catch (IllegalArgumentException ex) {
            throw reject(stage, id, FAILED_PRECONDITION, "ROSTER_NAMES_INVALID");
        }
    }

    private static void checkProof(CompleteAthleteInvitationRequest request) {
        long id = request.getInvitationId();
        if (id <= 0) throw reject(COMPLETE, id, INVALID_ARGUMENT, "INVALID_INVITATION_ID");
        if (request.getGeneration() <= 0) throw reject(COMPLETE, id, INVALID_ARGUMENT, "INVALID_GENERATION");
        if (request.getCompletionId().isBlank()) throw reject(COMPLETE, id, INVALID_ARGUMENT, "MISSING_COMPLETION_ID");
        switch (request.getAccountProofCase()) {
            case NEW_PASSWORD_HASH -> {
                try {
                    Identifiers.hash(request.getNewPasswordHash());
                } catch (IllegalArgumentException ex) {
                    throw reject(COMPLETE, id, INVALID_ARGUMENT, "INVALID_NEW_ACCOUNT_PROOF");
                }
            }
            case EXISTING_ACCOUNT -> {
                if (request.getExistingAccount().getUserId() <= 0)
                    throw reject(COMPLETE, id, INVALID_ARGUMENT, "INVALID_PROOF_USER_ID");
                if (request.getExistingAccount().getCredentialVersion() <= 0)
                    throw reject(COMPLETE, id, INVALID_ARGUMENT, "INVALID_PROOF_CREDENTIAL_VERSION");
            }
            default -> throw reject(COMPLETE, id, INVALID_ARGUMENT, "MISSING_ACCOUNT_PROOF");
        }
    }

    private void checkExistingAccount(String stage, long id, CoachAthlete row, UserAccount user) {
        if (user.getRole() != Role.ATHLETE) throw reject(stage, id, FAILED_PRECONDITION, "ACCOUNT_ROLE_INVALID");
        if (user.getStatus() != AccountStatus.ACTIVE) throw reject(stage, id, FAILED_PRECONDITION, "ACCOUNT_INACTIVE");
        if (!user.isEmailVerified()) throw reject(stage, id, FAILED_PRECONDITION, "ACCOUNT_EMAIL_UNVERIFIED");
        if (credentials.info(user).getCredentialsExpired())
            throw reject(stage, id, FAILED_PRECONDITION, "ACCOUNT_CREDENTIALS_EXPIRED");
        if (athletes.findByCoachIdAndUserId(row.getCoachId(), user.getId()).isPresent())
            throw reject(stage, id, FAILED_PRECONDITION, "ACCOUNT_ALREADY_ON_ROSTER");
    }

    private UserAccount resolveAccount(CompleteAthleteInvitationRequest request, CoachAthlete row, UserAccount user) {
        long id = request.getInvitationId();
        if (request.hasNewPasswordHash()) {
            if (user != null) throw reject(COMPLETE, id, ALREADY_EXISTS, "ACCOUNT_ALREADY_REGISTERED");
            checkNames(COMPLETE, id, row);
            try {
                return credentials.createInvitedAthlete(row.getEmail(), row.getFirstName(), row.getLastName(),
                        request.getNewPasswordHash());
            } catch (StatusRuntimeException ex) {
                // CredentialService preserves the separate coach-approval signup path under its database lock.
                if (ex.getStatus().getCode() == Status.Code.FAILED_PRECONDITION)
                    throw reject(COMPLETE, id, FAILED_PRECONDITION, "ACTIVE_COACH_APPROVAL_INVITATION");
                if (ex.getStatus().getCode() == Status.Code.ALREADY_EXISTS)
                    throw reject(COMPLETE, id, ALREADY_EXISTS, "ACCOUNT_ALREADY_REGISTERED");
                throw ex;
            }
        }

        var proof = request.getExistingAccount();
        if (user == null || user.getId() != proof.getUserId()) {
            if (!users.existsById(proof.getUserId()))
                throw reject(COMPLETE, id, NOT_FOUND, "PROOF_ACCOUNT_NOT_FOUND");
            throw reject(COMPLETE, id, FAILED_PRECONDITION, "PROOF_ACCOUNT_EMAIL_MISMATCH");
        }
        checkExistingAccount(COMPLETE, id, row, user);
        if (user.getCredentialVersion() != proof.getCredentialVersion())
            throw reject(COMPLETE, id, ABORTED, "CREDENTIAL_VERSION_CHANGED");
        return user;
    }

    private static CompleteAthleteInvitationResponse replay(AthleteInvitation invite, String fingerprint, OperationLog attempt) {
        describeInvitation(attempt, invite);
        attempt.put("phase", "IDEMPOTENCY_CHECK");
        if (!fingerprint.equals(invite.getRequestHash()))
            throw reject(COMPLETE, invite.getId(), ALREADY_EXISTS, "COMPLETION_PROOF_MISMATCH");
        attempt.put("idempotent_replay", true);
        return result(invite);
    }

    private static StatusRuntimeException invalidSelection(String stage, long id, String reason) {
        // Preserve the existing contract for invalid invitations found during code validation.
        return reject(stage, id, VALIDATE.equals(stage) ? NOT_FOUND : FAILED_PRECONDITION, reason);
    }

    private static StatusRuntimeException reject(String stage, long id, Status status, String reason) {
        return new InvitationRejection(status, reason, id);
    }

    private static void describeInvitation(OperationLog attempt, AthleteInvitation invite) {
        attempt.put("invitation_id", invite.getId()).put("athlete_id", invite.getAthleteId())
                .put("generation", invite.getGeneration()).put("invitation_status", invite.getStatus().name())
                .put("stream_id", invite.getStreamId().toString()).put("expires_at", invite.getExpiresAt().toString());
        if (invite.getRevokeReason() != null) attempt.put("revoke_reason", invite.getRevokeReason());
    }

    private static void logFailure(OperationLog attempt, RuntimeException error) {
        if (error instanceof InvitationRejection rejection) {
            if (rejection.invitationId() > 0) attempt.put("invitation_id", rejection.invitationId());
            attempt.event("athlete_invitation_rejected", Level.WARN).addKeyValue("result", "REJECTED")
                    .addKeyValue("reason", rejection.reason()).addKeyValue("grpc_status", rejection.getStatus().getCode())
                    .log("Athlete invitation rejected.");
        } else {
            var event = attempt.event("athlete_invitation_failed", Level.ERROR).addKeyValue("result", "FAILURE")
                    .addKeyValue("reason", error instanceof StatusRuntimeException status
                            ? status.getStatus().getCode().name() : error.getClass().getSimpleName());
            SafeFailureDiagnostics.add(event, error);
            event.log("Athlete invitation operation failed.");
        }
    }

    private static CompleteAthleteInvitationResponse result(AthleteInvitation invite) {
        return CompleteAthleteInvitationResponse.newBuilder().setUserId(invite.getAcceptedUserId())
                .setAthleteId(invite.getAthleteId()).setAccountCreated(invite.getAccountCreated()).build();
    }
}
