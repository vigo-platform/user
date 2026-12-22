package ir.vigoapp.user.entity.plan.subscription;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import org.hibernate.annotations.Immutable;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "plan_file_assignments")
@Immutable
@Getter
public class PlanFileAssignment {
    @Id
    @Column(name = "file_id")
    private UUID fileId;

    @Column(name = "subscription_id")
    private Long subscriptionId;

    @Column(name = "service_code", length = 64)
    private String serviceCode;

    private Integer revision;

    @Column(name = "assigned_at")
    private Instant assignedAt;
}
