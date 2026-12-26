package ir.vigoapp.user.entity.plan.subscription;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

import java.time.Instant;

/** Read-only projection shared by coach and athlete subscription queries. */
@Entity
@Immutable
@Table(name = "subscription_program_status")
public class ProgramStatus {
    @Id @Column(name = "subscription_id") private Long subscriptionId;
    @Column(name = "assessment_status") private String assessmentStatus;
    @Column(name = "required_services") private String requiredServices;
    @Column(name = "draft_services") private String draftServices;
    @Column(name = "published_services") private String publishedServices;
    private String source;
    private Integer revision;
    private boolean delivered;
    @Column(name = "assigned_at") private Instant assignedAt;
    /** Source of the latest delivery across file and dynamic revisions (FILE / DYNAMIC / null). */
    @Column(name = "program_source") private String programSource;
}
