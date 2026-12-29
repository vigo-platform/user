package ir.vigoapp.user;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import ir.vigoapp.user.repository.DashboardRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

class DashboardPostgresTest {
    @Test
    void upgradePreservesDeliveryHistoryAndBothLiveDashboards() throws Exception {
        try (var postgres = EmbeddedPostgres.builder().setPort(0).start()) {
            var source = postgres.getPostgresDatabase();
            Flyway.configure().dataSource(source).target("34").load().migrate();
            var db = new JdbcTemplate(source);
            db.execute("""
                    INSERT INTO users (id,email,password_hash,display_name,role,status,credentials_changed_at,created_at,updated_at)
                    VALUES (1,'coach@example.test','test','Coach','COACH','ACTIVE',now(),now(),now()),
                           (2,'athlete@example.test','test','Athlete','ATHLETE','ACTIVE',now(),now(),now());
                    INSERT INTO coach_profiles (user_id,display_name,bio,specialties,experience_years,certifications,
                                                result_image_urls,status,created_at,updated_at)
                    VALUES (1,'Coach','Bio','[]',1,'[]','[]','APPROVED',now(),now());
                    INSERT INTO coach_plans (id,coach_user_id,title,price,duration_days,created_at,updated_at)
                    VALUES (1,1,'Combined',10000,30,now(),now()), (2,1,'Legacy',10000,30,now(),now());
                    INSERT INTO coach_plan_includes (plan_id,include_id)
                    SELECT 1,id FROM plan_include_catalog WHERE code IN ('WORKOUT','NUTRITION');
                    INSERT INTO plan_subscriptions (id,plan_id,coach_id,athlete_id,status,starts_at,ends_at,created_at,updated_at)
                    SELECT n,CASE WHEN n=4 THEN 2 ELSE 1 END,1,2,'ACTIVE',now()-interval '1 day',
                           now()+interval '2 days',now(),now() FROM generate_series(1,5) AS t(n);
                    UPDATE plan_subscriptions SET order_id=100 WHERE id=5;
                    INSERT INTO plan_purchases (id,plan_id,coach_id,athlete_id,purchase_key,quote_title,quote_amount,
                                                quote_currency,quote_duration_days,order_id,subscription_id)
                    VALUES (1,1,1,2,gen_random_uuid(),'Single',10000,'IRR',30,100,5);
                    INSERT INTO plan_purchase_assessment_scopes (purchase_id,form_version,services,features)
                    VALUES (1,1,'["WORKOUT"]','[]');
                    INSERT INTO plan_file_assignments (file_id,subscription_id,revision,service_code,assigned_at)
                    VALUES (gen_random_uuid(),1,1,'PROGRAM',now()-interval '3 days'),
                           (gen_random_uuid(),1,2,'WORKOUT',now()-interval '2 days'),
                           (gen_random_uuid(),1,4,'NUTRITION',now()-interval '1 day'),
                           (gen_random_uuid(),4,1,'PROGRAM',now()-interval '1 day');
                    INSERT INTO subscription_program_revisions (subscription_id,revision,draft_version,coach_id,content)
                    VALUES (1,3,1,1,'{}'),(2,1,1,1,'{}');
                    INSERT INTO subscription_program_revision_services
                    VALUES (1,3,'WORKOUT'),(1,3,'NUTRITION'),(2,1,'WORKOUT');
                    """);
            String statuses = "SELECT * FROM subscription_program_status ORDER BY subscription_id";
            String current = "SELECT * FROM subscription_current_program_deliveries ORDER BY subscription_id, service_code";
            var before = db.queryForList(statuses);
            var deliveries = db.queryForList(current);
            Flyway.configure().dataSource(source).target("35").load().migrate();
            assertThat(db.queryForList(statuses)).isEqualTo(before);
            assertThat(db.queryForList(current)).isEqualTo(deliveries);
            Flyway.configure().dataSource(source).target("37").load().migrate();
            assertThat(db.queryForList(statuses)).isEqualTo(before);
            assertThat(db.queryForList(current)).isEqualTo(deliveries);
            Flyway.configure().dataSource(source).target("38").load().migrate();
            assertThat(db.queryForList(statuses)).isEqualTo(before);
            assertThat(db.queryForList(current)).isEqualTo(deliveries);
            assertThat(db.queryForObject("SELECT count(*) FROM plan_subscriptions WHERE basic_info_required", Long.class)).isZero();


            Flyway.configure().dataSource(source).target("39").load().migrate();
            assertThat(db.queryForList(statuses)).isEqualTo(before);
            assertThat(db.queryForList(current)).isEqualTo(deliveries);
            assertThat(db.queryForObject("SELECT count(*) FROM plan_subscriptions WHERE scheduled_ends_at IS NOT NULL", Long.class)).isZero();

            // Include substantial unrelated history, as on a shared deployment.
            db.execute("""
                    INSERT INTO plan_subscriptions (id,plan_id,coach_id,athlete_id,status,starts_at,ends_at,created_at,updated_at)
                    SELECT n,1,1,2,'EXPIRED',now()-interval '2 days',now()-interval '1 day',now(),now()
                    FROM generate_series(100,1099) AS t(n);
                    INSERT INTO subscription_program_revisions (subscription_id,revision,draft_version,coach_id,content)
                    SELECT s.id,v,v,1,'{}' FROM plan_subscriptions s CROSS JOIN generate_series(1,10) AS t(v)
                    WHERE s.status='EXPIRED';
                    INSERT INTO subscription_program_revision_services
                    SELECT subscription_id,revision,'WORKOUT' FROM subscription_program_revisions WHERE subscription_id>=100;
                    ANALYZE plan_subscriptions;
                    ANALYZE subscription_program_revisions;
                    ANALYZE subscription_program_revision_services;
                    """);
            db.setQueryTimeout(5);
            var dashboard = new DashboardRepository(db);
            Instant at = Instant.now(), soon = at.plus(7, ChronoUnit.DAYS);
            var coach = dashboard.coachStats(1, at, soon);
            assertThat(coach.activeSubscriptions()).isEqualTo(5);
            assertThat(coach.deliveredPrograms()).isEqualTo(2);
            assertThat(coach.pendingPrograms()).isEqualTo(2);
            var athlete = dashboard.athleteStats(2, at, soon);
            assertThat(athlete.stats().activeSubscriptions()).isEqualTo(5);
            assertThat(athlete.actions().pendingAssessments()).isOne();
            assertThat(athlete.actions().pendingPrograms()).isEqualTo(2);
            assertThat(dashboard.recentPrograms(2, at)).hasSize(3);
            db.update("""
                    UPDATE plan_subscriptions SET scheduled_ends_at=ends_at, ends_at=now(), status='EXPIRED'
                    WHERE id=1
                    """);
            assertThat(dashboard.coachStats(1, at, soon).activeSubscriptions()).isEqualTo(4);
            assertThat(dashboard.athleteStats(2, at, soon).stats().activeSubscriptions()).isEqualTo(4);
            assertThat(dashboard.recentPrograms(2, at)).hasSize(2);
            assertThat(db.queryForList(current)).containsAll(deliveries);
            db.update("UPDATE plan_subscriptions SET status='CANCELLED', deleted_at=now() WHERE id=5");
            assertThat(dashboard.coachStats(1, at, soon).activeSubscriptions()).isEqualTo(3);
            assertThat(dashboard.athleteStats(2, at, soon).stats().activeSubscriptions()).isEqualTo(3);
            assertThat(dashboard.athleteStats(2, at, soon).actions().pendingAssessments()).isZero();
            assertThat(dashboard.recentPrograms(2, at)).hasSize(2);
            assertThat(db.queryForList(current)).containsAll(deliveries);

            Flyway.configure().dataSource(source).target("40").load().migrate();
            // The deleted-but-previously-settled checkout survives migration, but
            // historical evidence cannot distinguish test from real payments.
            assertThat(db.queryForObject("SELECT settlement_kind FROM plan_purchases WHERE id=1", String.class))
                    .isEqualTo("UNKNOWN");
            assertThat(db.queryForObject("SELECT count(*) FROM coach_finance_payments WHERE coach_id=1 AND source='VIGO'", Long.class))
                    .isOne();
            assertThat(db.queryForObject("SELECT activation_status FROM coach_finance_payments WHERE id=100 AND source='VIGO'", String.class))
                    .isEqualTo("ACTIVATED");
        }
    }
}
