package ir.vigoapp.user.entity.athlete;

import ir.vigoapp.user.domain.athlete.DeliveryStatus;
import ir.vigoapp.user.domain.athlete.InvitationStatus;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Entity
@Getter
@NoArgsConstructor
@Table(name = "athlete_invitations")
public class AthleteInvitation {
    private static final Duration LIFETIME = Duration.ofHours(72);

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(name = "athlete_id", updatable = false) private long athleteId;
    @Column(length = 254, updatable = false) private String email;
    @Column(name = "stream_id", updatable = false) private UUID streamId = UUID.randomUUID();
    @Column(name = "code_hmac", length = 64) private String codeHmac;
    @Column(name = "code_lookup_hmac", length = 64, unique = true) private String codeLookupHmac;
    private long generation;
    @Enumerated(EnumType.STRING) private InvitationStatus status = InvitationStatus.PENDING;
    @Column(name = "expires_at") private Instant expiresAt;
    @Enumerated(EnumType.STRING) @Column(name = "delivery_status") private DeliveryStatus deliveryStatus;
    @Column(name = "sent_at") private Instant sentAt;
    @Column(name = "accepted_user_id") private Long acceptedUserId;
    @Column(name = "accepted_at") private Instant acceptedAt;
    @Column(name = "acceptance_method", length = 24) private String acceptanceMethod;
    @Column(name = "account_created") private Boolean accountCreated;
    @Column(name = "completion_hash", length = 64, unique = true) private String completionHash;
    @Column(name = "request_hash", length = 64) private String requestHash;
    @Column(name = "revoke_reason") private String revokeReason;
    @Column(name = "created_at", updatable = false) private Instant createdAt;
    @Column(name = "updated_at") private Instant updatedAt;
    @Version private long version;

    public AthleteInvitation(CoachAthlete row, Instant now) {
        athleteId = row.getId();
        email = row.getEmail();
        createdAt = now;
    }

    public boolean pendingAt(Instant now) {
        return status == InvitationStatus.PENDING && now.isBefore(expiresAt);
    }

    public void issue(String hmac, String lookupHmac, Instant now) {
        if (generation > 0 && !pendingAt(now)) throw new IllegalStateException("Invitation closed");
        codeHmac = hmac;
        codeLookupHmac = lookupHmac;
        generation++;
        deliveryStatus = DeliveryStatus.QUEUED;
        sentAt = null;
        // Match PostgreSQL timestamp precision in both the API and Kafka payload.
        expiresAt = now.plus(LIFETIME).truncatedTo(ChronoUnit.MICROS);
        updatedAt = now;
    }

    public void accept(long userId, boolean created, String completionHash, String requestHash, Instant now) {
        if (!pendingAt(now)) throw new IllegalStateException("Invitation closed");
        status = InvitationStatus.ACCEPTED;
        acceptedUserId = userId;
        acceptedAt = now;
        acceptanceMethod = "DIRECT_OTP";
        accountCreated = created;
        this.completionHash = completionHash;
        this.requestHash = requestHash;
        updatedAt = now;
    }

    public void close(String reason, Instant now) {
        if (status != InvitationStatus.PENDING) return;
        if (pendingAt(now)) {
            status = InvitationStatus.REVOKED;
            revokeReason = reason;
        } else {
            status = InvitationStatus.EXPIRED;
        }
        updatedAt = now;
    }
}
