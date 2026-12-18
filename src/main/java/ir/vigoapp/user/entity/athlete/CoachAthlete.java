package ir.vigoapp.user.entity.athlete;

import ir.vigoapp.user.domain.athlete.AthleteSource;
import ir.vigoapp.user.domain.athlete.LinkMethod;
import ir.vigoapp.user.entity.UserAccount;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Getter
@NoArgsConstructor
@Table(name = "coach_athletes", uniqueConstraints = {
        @UniqueConstraint(columnNames = {"coach_id", "email"}),
        @UniqueConstraint(columnNames = {"coach_id", "user_id"})})
public class CoachAthlete {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(name = "coach_id", updatable = false) private long coachId;
    @Column(name = "user_id") private Long userId;
    @Setter @Column(name = "first_name", length = 60) private String firstName;
    @Setter @Column(name = "last_name", length = 60) private String lastName;
    @Setter @Column(length = 254) private String email;
    @Setter @Column(name = "phone_number", length = 16) private String phoneNumber;
    @Setter @Column(columnDefinition = "text") private String description;
    @Enumerated(EnumType.STRING) @Column(updatable = false) private AthleteSource source;
    @Enumerated(EnumType.STRING) @Column(name = "link_method") private LinkMethod linkMethod;
    @Column(name = "linked_at") private Instant linkedAt;
    @Setter @Column(name = "archived_at") private Instant archivedAt;
    @Column(name = "created_at", updatable = false) private Instant createdAt = Instant.now();
    @Column(name = "updated_at") private Instant updatedAt = createdAt;
    @Version private long version;

    public CoachAthlete(long coachId, AthleteSource source) {
        this.coachId = coachId;
        this.source = source;
    }

    public void connect(UserAccount user, LinkMethod method) {
        if (userId != null) throw new IllegalStateException("Roster entry already connected");
        userId = user.getId();
        email = user.isEmailVerified() ? user.getEmail() : null;
        linkMethod = method;
        linkedAt = Instant.now();
    }

    @PreUpdate void touch() {
        updatedAt = Instant.now();
    }
}
