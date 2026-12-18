package ir.vigoapp.user.service.athlete;

import com.google.protobuf.Timestamp;
import ir.vigoapp.contracts.user.v1.CompleteAthleteInvitationRequest;
import ir.vigoapp.contracts.user.v1.CompleteAthleteInvitationResponse;
import ir.vigoapp.contracts.user.v1.ValidateAthleteInvitationRequest;
import ir.vigoapp.contracts.user.v1.ValidateAthleteInvitationResponse;
import ir.vigoapp.user.domain.AccountStatus;
import ir.vigoapp.user.domain.CoachStatus;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.domain.athlete.LinkMethod;
import ir.vigoapp.user.entity.UserAccount;
import ir.vigoapp.user.entity.athlete.AthleteInvitation;
import ir.vigoapp.user.entity.athlete.CoachAthlete;
import ir.vigoapp.user.entity.athlete.CoachLinkGrant;
import ir.vigoapp.user.repository.CoachRepository;
import ir.vigoapp.user.repository.UserRepository;
import ir.vigoapp.user.repository.athlete.AthleteInvitationRepository;
import ir.vigoapp.user.repository.athlete.CoachAthleteRepository;
import ir.vigoapp.user.repository.athlete.CoachLinkGrantRepository;
import ir.vigoapp.user.service.CredentialService;
import ir.vigoapp.user.service.Identifiers;
import ir.vigoapp.user.service.OpaqueTokens;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

import static io.grpc.Status.*;

@Service
@RequiredArgsConstructor
public class InvitationAcceptanceService {
    private final InvitationMail mail;
    private final AthleteInvitationRepository invitations;
    private final CoachAthleteRepository athletes;
    private final CoachLinkGrantRepository grants;
    private final CoachRepository coaches;
    private final UserRepository users;
    private final CredentialService credentials;

    @Transactional(readOnly = true)
    public ValidateAthleteInvitationResponse validate(ValidateAthleteInvitationRequest request) {
        String email = mail.requireDeliverable(request.getEmail());
        if (!request.getCode().matches("[A-Z0-9]{5}")) throw INVALID_ARGUMENT.asRuntimeException();
        String digest = mail.lookupDigest(email, request.getCode());
        if (digest == null) throw NOT_FOUND.asRuntimeException();
        var invitation = invitations.validInvitation(email, digest, Instant.now())
                .orElseThrow(NOT_FOUND::asRuntimeException);
        var expiry = invitation.getExpiresAt();
        return ValidateAthleteInvitationResponse.newBuilder()
                .setInvitationId(invitation.getId()).setAthleteId(invitation.getAthleteId())
                .setEmail(email).setGeneration(invitation.getGeneration())
                .setExpiresAt(Timestamp.newBuilder().setSeconds(expiry.getEpochSecond()).setNanos(expiry.getNano()))
                .build();
    }

    /** Auth attests OTP and the account proof. Never depend on an SMTP delivery receipt. */
    @Transactional
    public CompleteAthleteInvitationResponse complete(CompleteAthleteInvitationRequest request) {
        String email = mail.requireDeliverable(request.getEmail());
        checkProof(request);
        String completion = OpaqueTokens.digest(request.getCompletionId());
        String fingerprint = OpaqueTokens.digest(request.toBuilder().setEmail(email).build().toByteArray());
        invitations.serializeCompletion(completion);
        var prior = invitations.findByCompletionHash(completion);
        if (prior.isPresent()) return replay(prior.get(), fingerprint);

        // Same order as issuance and purchase settlement. Read only the roster ID before locking.
        users.serializeEmail(email);
        var account = users.findForUpdateByEmail(email);
        long id = request.getInvitationId();
        long athleteId = invitations.athleteIdOf(id).orElseThrow(NOT_FOUND::asRuntimeException);
        var row = athletes.findForUpdateById(athleteId).orElseThrow(FAILED_PRECONDITION::asRuntimeException);
        var invite = invitations.findForUpdateById(id).orElseThrow(NOT_FOUND::asRuntimeException);
        if (completion.equals(invite.getCompletionHash())) return replay(invite, fingerprint);
        if (!email.equals(invite.getEmail()) || invite.getGeneration() != request.getGeneration()
                || !invite.pendingAt(Instant.now()) || row.getArchivedAt() != null
                || row.getUserId() != null || !email.equals(row.getEmail())) {
            throw FAILED_PRECONDITION.asRuntimeException();
        }
        var coach = coaches.lockForInvitation(row.getCoachId()).orElseThrow(FAILED_PRECONDITION::asRuntimeException);
        if (coach.getStatus() != CoachStatus.APPROVED || coach.getUser().getRole() != Role.COACH
                || coach.getUser().getStatus() != AccountStatus.ACTIVE) {
            throw FAILED_PRECONDITION.asRuntimeException();
        }

        UserAccount user = resolveAccount(request, row, account.orElse(null));
        // Direct acceptance grants consent only to the selected coach.
        if (!grants.existsByCoachIdAndUserIdAndRevokedAtIsNull(row.getCoachId(), user.getId())) {
            grants.save(new CoachLinkGrant(row.getCoachId(), user.getId()));
        }
        Instant now = Instant.now();
        if (!invite.pendingAt(now)) throw FAILED_PRECONDITION.asRuntimeException();
        row.connect(user, LinkMethod.DIRECT_OTP);
        invite.accept(user.getId(), request.hasNewPasswordHash(), completion, fingerprint, now);
        return result(invite);
    }

    private static void checkProof(CompleteAthleteInvitationRequest request) {
        Identifiers.id(request.getInvitationId());
        Identifiers.id(request.getGeneration());
        if (request.getCompletionId().isBlank()) throw INVALID_ARGUMENT.asRuntimeException();
        switch (request.getAccountProofCase()) {
            case NEW_PASSWORD_HASH -> Identifiers.hash(request.getNewPasswordHash());
            case EXISTING_ACCOUNT -> {
                Identifiers.id(request.getExistingAccount().getUserId());
                Identifiers.id(request.getExistingAccount().getCredentialVersion());
            }
            default -> throw INVALID_ARGUMENT.asRuntimeException();
        }
    }

    private UserAccount resolveAccount(CompleteAthleteInvitationRequest request, CoachAthlete row, UserAccount user) {
        if (request.hasNewPasswordHash()) {
            if (user != null) throw ALREADY_EXISTS.asRuntimeException();
            return credentials.createInvitedAthlete(row.getEmail(), row.getFirstName(), row.getLastName(),
                    request.getNewPasswordHash());
        }

        var proof = request.getExistingAccount();
        if (user == null || user.getId() != proof.getUserId()) {
            if (!users.existsById(proof.getUserId())) throw NOT_FOUND.asRuntimeException();
            throw FAILED_PRECONDITION.asRuntimeException();
        }
        if (user.getRole() != Role.ATHLETE || user.getStatus() != AccountStatus.ACTIVE || !user.isEmailVerified()
                || athletes.findByCoachIdAndUserId(row.getCoachId(), user.getId()).isPresent()) {
            throw FAILED_PRECONDITION.asRuntimeException();
        }
        if (user.getCredentialVersion() != proof.getCredentialVersion()) throw ABORTED.asRuntimeException();
        return user;
    }

    private static CompleteAthleteInvitationResponse replay(AthleteInvitation invite, String fingerprint) {
        if (!fingerprint.equals(invite.getRequestHash())) throw ALREADY_EXISTS.asRuntimeException();
        return result(invite);
    }

    private static CompleteAthleteInvitationResponse result(AthleteInvitation invite) {
        return CompleteAthleteInvitationResponse.newBuilder().setUserId(invite.getAcceptedUserId())
                .setAthleteId(invite.getAthleteId()).setAccountCreated(invite.getAccountCreated()).build();
    }
}
