package ir.vigoapp.user;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FlywayMigrationTest {
    @Test
    void resolvesDashboardAndAssessmentMigrationsWithoutVersionConflicts() {
        // Resolve the entire classpath with Flyway without executing PostgreSQL SQL on H2.
        var flyway = Flyway.configure()
                .dataSource("jdbc:h2:mem:flywayDiscovery", "sa", "")
                .load();

        assertThat(flyway.info().pending()).extracting(MigrationInfo::getScript)
                .containsSubsequence("V22__coach_athletes.sql", "V23__athlete_invitations.sql",
                        "V24__athlete_invitation_signing_key.sql", "V25__subscription_assessment.sql");
    }
}
