package ir.vigoapp.user;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;

import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FlywayMigrationTest {
    @Test
    void resolvesDashboardAndAssessmentMigrationsWithoutVersionConflicts() {
        // Resolve the entire classpath with Flyway without executing PostgreSQL SQL on H2.
        var flyway = Flyway.configure()
                .dataSource("jdbc:h2:mem:flywayDiscovery", "sa", "")
                .load();

        assertThat(flyway.info().pending()).extracting(MigrationInfo::getScript)
                .containsSubsequence("V22__coach_athletes.sql", "V23__athlete_invitations.sql",
                        "V24__athlete_invitation_signing_key.sql", "V25__subscription_assessment.sql",
                        "V26__athlete_invitation_acceptance.sql", "V27__athlete_invitation_code_lookup.sql",
                        "V28__subscription_program_files.sql", "V29__coach_assigned_programs.sql",
                        "V30__dashboard_live_subscriptions.sql", "V31__incremental_program_delivery.sql",
                        "V32__dynamic_program_builder.sql", "V33__dynamic_program_service_draft_versions.sql",
                        "V34__notification_command_outbox.sql", "V35__subscription_status_rollup.sql",
                        "V36__active_coach_catalog_names.sql", "V37__soft_delete_subscriptions.sql",
                        "V38__subscription_basic_info.sql", "V39__subscription_early_end.sql", "V40__coach_finance.sql");
    }

    @Test
    void earlyEndMigrationPreservesLegacyTermsAndEnforcesOriginalDeadline() {
        try (var source = new SingleConnectionDataSource("jdbc:h2:mem:earlyEnd;MODE=PostgreSQL", "sa", "", true)) {
            var db = new JdbcTemplate(source);
            db.execute("""
                    CREATE TABLE plan_subscriptions (id bigint PRIMARY KEY, status varchar NOT NULL,
                        starts_at timestamp with time zone, ends_at timestamp with time zone, deleted_at timestamp with time zone);
                    INSERT INTO plan_subscriptions VALUES (1,'ACTIVE',dateadd(day,-1,now()),dateadd(day,1,now()),null);
                    """);
            new ResourceDatabasePopulator(new ClassPathResource(
                    "db/migration/V39__subscription_early_end.sql")).execute(source);
            assertThat(db.queryForObject("SELECT count(*) FROM plan_subscriptions WHERE scheduled_ends_at IS NULL", Long.class)).isOne();
            assertThatThrownBy(() -> db.update("UPDATE plan_subscriptions SET scheduled_ends_at=ends_at WHERE id=1"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            db.update("UPDATE plan_subscriptions SET scheduled_ends_at=ends_at, ends_at=now(), status='EXPIRED' WHERE id=1");
            assertThatThrownBy(() -> db.update("UPDATE plan_subscriptions SET status='ACTIVE' WHERE id=1"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> db.update("UPDATE plan_subscriptions SET ends_at=scheduled_ends_at WHERE id=1"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            db.update("UPDATE plan_subscriptions SET status='CANCELLED', deleted_at=now() WHERE id=1");
            assertThat(db.queryForObject("SELECT count(*) FROM plan_subscriptions WHERE scheduled_ends_at IS NOT NULL", Long.class)).isOne();
        }
    }

    @Test
    void serviceDraftVersionMigrationBackfillsOnlyPublishableSections() {
        try (var source = new SingleConnectionDataSource("jdbc:h2:mem:serviceDraftVersions;MODE=PostgreSQL", "sa", "", true)) {
            var db = new JdbcTemplate(source);
            db.execute("""
                    CREATE TABLE subscription_program_drafts (subscription_id BIGINT PRIMARY KEY, draft_version INTEGER);
                    CREATE TABLE program_draft_days (id BIGINT PRIMARY KEY, subscription_id BIGINT, kind VARCHAR(12));
                    CREATE TABLE program_draft_exercises (day_id BIGINT);
                    CREATE TABLE program_draft_meals (id BIGINT PRIMARY KEY, day_id BIGINT);
                    CREATE TABLE program_draft_meal_items (meal_id BIGINT);
                    CREATE TABLE program_draft_supplements (subscription_id BIGINT);
                    INSERT INTO subscription_program_drafts VALUES (1, 3), (2, 4), (3, 5);
                    INSERT INTO program_draft_days VALUES (11,1,'WORKOUT'), (12,1,'NUTRITION'),
                        (21,2,'WORKOUT'), (22,2,'NUTRITION');
                    INSERT INTO program_draft_exercises VALUES (11);
                    INSERT INTO program_draft_meals VALUES (121,12), (221,22);
                    INSERT INTO program_draft_meal_items VALUES (121);
                    INSERT INTO program_draft_supplements VALUES (1), (2);
                    """);
            new ResourceDatabasePopulator(new ClassPathResource(
                    "db/migration/V33__dynamic_program_service_draft_versions.sql")).execute(source);
            assertThat(db.queryForList("SELECT workout_changed_version FROM subscription_program_drafts ORDER BY subscription_id",
                    Integer.class)).containsExactly(3, null, null);
            assertThat(db.queryForList("SELECT nutrition_changed_version FROM subscription_program_drafts ORDER BY subscription_id",
                    Integer.class)).containsExactly(3, null, null);
            assertThat(db.queryForList("SELECT supplement_changed_version FROM subscription_program_drafts ORDER BY subscription_id",
                    Integer.class)).containsExactly(3, 4, null);
            assertThatThrownBy(() -> db.update("UPDATE subscription_program_drafts SET workout_changed_version=6 WHERE subscription_id=1"))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
    }

    @Test
    void codeLookupMigrationKeepsLegacyRowsAndEnforcesGlobalUniqueness() {
        try (var source = new SingleConnectionDataSource("jdbc:h2:mem:codeLookup;MODE=PostgreSQL", "sa", "", true)) {
            var db = new JdbcTemplate(source);
            db.execute("""
                    CREATE TABLE athlete_invitations (id BIGINT PRIMARY KEY, code_hmac VARCHAR(64),
                        status VARCHAR(16), expires_at TIMESTAMP WITH TIME ZONE)
                    """);
            db.update("INSERT INTO athlete_invitations VALUES (1,'legacy1','PENDING',now()), (2,'legacy2','PENDING',now())");
            new ResourceDatabasePopulator(new ClassPathResource(
                    "db/migration/V27__athlete_invitation_code_lookup.sql")).execute(source);
            assertThat(db.queryForList("SELECT code_hmac FROM athlete_invitations WHERE code_lookup_hmac IS NULL ORDER BY id", String.class))
                    .containsExactly("legacy1", "legacy2");
            db.update("UPDATE athlete_invitations SET code_lookup_hmac='lookup' WHERE id=1");
            assertThatThrownBy(() -> db.update("UPDATE athlete_invitations SET code_lookup_hmac='lookup' WHERE id=2"))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
    }

    @Test
    void acceptanceMigrationPreservesPendingRowsAndEnforcesAtomicResults() {
        try (var source = new SingleConnectionDataSource("jdbc:h2:mem:acceptance;MODE=PostgreSQL", "sa", "", true)) {
            var db = new JdbcTemplate(source);
            db.execute("CREATE TABLE users (id BIGINT PRIMARY KEY)");
            db.execute("CREATE TABLE athlete_invitations (id BIGINT PRIMARY KEY, status VARCHAR(16) NOT NULL)");
            db.execute("""
                    CREATE TABLE coach_athletes (link_method VARCHAR(24),
                      CONSTRAINT coach_athletes_link_method_check CHECK (link_method IN ('EXISTING_ACCOUNT','PURCHASE')))
                    """);
            db.update("INSERT INTO users VALUES (42)");
            db.update("INSERT INTO athlete_invitations VALUES (1,'PENDING'), (2,'PENDING')");
            new ResourceDatabasePopulator(new ClassPathResource(
                    "db/migration/V26__athlete_invitation_acceptance.sql")).execute(source);
            db.update("INSERT INTO coach_athletes VALUES ('DIRECT_OTP'), ('PURCHASE'), ('EXISTING_ACCOUNT')");
            assertThatThrownBy(() -> db.update("UPDATE athlete_invitations SET status='ACCEPTED' WHERE id=1"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            String accept = """
                    UPDATE athlete_invitations SET status='ACCEPTED', accepted_user_id=42, accepted_at=now(),
                    acceptance_method='DIRECT_OTP', account_created=true, completion_hash='id', request_hash='digest'
                    WHERE id=? AND status='PENDING'
                    """;
            assertThat(db.update(accept, 1)).isOne();
            assertThatThrownBy(() -> db.update(accept, 2)).isInstanceOf(DataIntegrityViolationException.class);
        }
    }
}
