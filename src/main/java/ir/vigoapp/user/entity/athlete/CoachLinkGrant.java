package ir.vigoapp.user.entity.athlete;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Entity
@Getter
@NoArgsConstructor
@Table(name = "coach_link_grants")
public class CoachLinkGrant {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(name = "coach_id") private long coachId;
    @Column(name = "user_id") private long userId;
    @Column(name = "evidence_ref") private UUID evidenceRef = UUID.randomUUID();
    @Column(name = "granted_at") private Instant grantedAt = Instant.now();
    @Column(name = "revoked_at") private Instant revokedAt;
    @Version private long version;

    public CoachLinkGrant(long coachId, long userId) {
        this.coachId = coachId;
        this.userId = userId;
    }
}
