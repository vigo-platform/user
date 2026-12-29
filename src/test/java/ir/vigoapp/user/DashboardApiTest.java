package ir.vigoapp.user;

import ir.vigoapp.user.grpc.GrpcServerLifecycle;
import ir.vigoapp.user.repository.DashboardRepository;
import ir.vigoapp.user.service.storage.StorageClient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:dashboard;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=none",
        "spring.kafka.bootstrap-servers=localhost:9092", "app.outbox.enabled=false"})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DashboardApiTest {
    private static final String COACH = "/api/v1/coaches/me/dashboard";
    private static final String ATHLETE = "/api/v1/users/me/dashboard";
    private static final String ADMIN = "/api/v1/admin/dashboard";

    @MockitoBean GrpcServerLifecycle grpc;
    @MockitoBean JwtDecoder decoder;
    @MockitoBean StorageClient storage;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired DashboardRepository dashboard;

    @BeforeAll
    void schema() throws Exception {
        ProgramSchema.create(db);
        db.execute("""
                alter table users add column role varchar;
                alter table users add column status varchar;
                alter table users add column created_at timestamp with time zone;
                alter table coach_plans add column is_active boolean default true;
                create table coach_profiles (user_id bigint primary key, status varchar, display_name varchar);
                create table coach_applications (status varchar);
                insert into coach_profiles values (1,'APPROVED','One'),(3,'APPROVED','Three'),(4,'PENDING','Four');
                insert into coach_applications values ('PENDING'),('PENDING'),('APPROVED');
                insert into users values (1,'One','COACH','ACTIVE',now()),(2,'Two','ATHLETE','ACTIVE',now()),
                  (3,'Three','COACH','ACTIVE',dateadd(day,-8,now())),(4,'Four','ATHLETE','SUSPENDED',now());
                insert into coach_plans values (20,'A',false,random_uuid(),true),(30,'B',true,null,true);
                insert into coach_athletes(id,coach_id,user_id,source,created_at) values (1,1,2,'PURCHASE',now());
                insert into coach_athletes(id,coach_id,first_name,last_name,source,created_at)
                  select x,1,'Manual','Athlete','COACH_ADDED',now() from system_range(2,8) n(x);
                update coach_athletes set archived_at=now() where id=8;
                insert into plan_subscriptions(id,coach_id,plan_id,athlete_id,order_id,status,starts_at,ends_at,created_at)
                  select x,1,20,2,x,'ACTIVE',dateadd(day,-1,now()),dateadd(day,1,now()),now() from system_range(10,17) n(x);
                update plan_subscriptions set status='CANCELLED' where id=17;
                update plan_subscriptions set starts_at=dateadd(hour,2,now()) where id=16;
                update plan_subscriptions set ends_at=now() where id=15;
                update plan_subscriptions set order_id=null, roster_athlete_id=7, athlete_id=null where id=14;
                update plan_subscriptions set coach_id=3, plan_id=30 where id=13;
                insert into plan_purchases select id,coach_id,athlete_id,plan_id,id,order_id from plan_subscriptions where id<14;
                insert into plan_purchase_assessment_scopes(purchase_id,form_version,services)
                  select id,1,'["WORKOUT","NUTRITION"]' from plan_purchases;
                insert into subscription_assessments (subscription_id, submitted_at) values(10,now()),(11,null),(12,now()),(13,now());
                insert into plan_file_assignments(file_id,subscription_id,revision,assigned_at,service_code) values
                  (random_uuid(),10,1,dateadd(hour,-3,now()),'PROGRAM'),
                  (random_uuid(),10,2,dateadd(hour,-2,now()),'WORKOUT'),
                  (random_uuid(),10,2,dateadd(hour,-2,now()),'NUTRITION'),
                  (random_uuid(),13,1,dateadd(hour,-1,now()),'WORKOUT');
                """);
    }

    @Test
    void coachCountsTermsOnceAndSeparatesAssessmentFromActionableWork() throws Exception {
        mvc.perform(get(COACH).with(user("1").roles("COACH")))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.data.statistics.totalAthletes").value(7))
                .andExpect(jsonPath("$.data.statistics.connectedAthletes").value(1))
                .andExpect(jsonPath("$.data.statistics.activeSubscriptions").value(4))
                .andExpect(jsonPath("$.data.statistics.expiringSubscriptions").value(4))
                .andExpect(jsonPath("$.data.statistics.pendingPrograms").value(2))
                .andExpect(jsonPath("$.data.statistics.deliveredPrograms").value(1))
                .andExpect(jsonPath("$.data.actionRequired.lastFivePendingPrograms.length()").value(2))
                .andExpect(jsonPath("$.data.actionRequired.lastFivePendingPrograms[0].subscriptionId").value(14))
                .andExpect(jsonPath("$.data.actionRequired.lastFivePendingPrograms[0].accountLinked").value(false))
                .andExpect(jsonPath("$.data.actionRequired.lastFivePendingPrograms[1].subscriptionId").value(12))
                .andExpect(jsonPath("$.data.recentActivity.lastFiveAthletes.length()").value(5))
                .andExpect(jsonPath("$.data.recentActivity.lastFiveAthletes[0].athleteId").value(7))
                .andExpect(jsonPath("$.data.statistics.activePlans").doesNotExist());
        verifyNoInteractions(storage);
    }

    @Test
    void athleteSeesLatestDeliveriesFromBothCoachesWithoutPrivateData() throws Exception {
        mvc.perform(get(ATHLETE).with(user("2").roles("ATHLETE"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.statistics.activeSubscriptions").value(4))
                .andExpect(jsonPath("$.data.actionRequired.pendingAssessments").value(1))
                .andExpect(jsonPath("$.data.actionRequired.pendingPrograms").value(2))
                .andExpect(jsonPath("$.data.recentActivity.lastFivePrograms.length()").value(2))
                .andExpect(jsonPath("$.data.recentActivity.lastFivePrograms[0].coachId").value(3))
                .andExpect(jsonPath("$.data.recentActivity.lastFivePrograms[1].programRevision").value(2))
                .andExpect(jsonPath("$.data.recentActivity.lastFivePrograms[1].publishedServices.length()").value(2))
                .andExpect(jsonPath("$..fileId").isEmpty()).andExpect(jsonPath("$..description").isEmpty());
        mvc.perform(get(ATHLETE).with(user("9").roles("ATHLETE"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.statistics.activeSubscriptions").value(0))
                .andExpect(jsonPath("$.data.recentActivity.lastFivePrograms").isEmpty());
        verifyNoInteractions(storage);
    }

    @Test
    @Transactional
    void tombstonesAreExcludedFromBothDashboardsAndRecentPrograms() throws Exception {
        db.update("update plan_subscriptions set status='CANCELLED', deleted_at=now() where id in (10,11)");
        mvc.perform(get(COACH).with(user("1").roles("COACH")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.statistics.activeSubscriptions").value(2))
                .andExpect(jsonPath("$.data.statistics.deliveredPrograms").value(0));
        mvc.perform(get(ATHLETE).with(user("2").roles("ATHLETE")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.statistics.activeSubscriptions").value(2))
                .andExpect(jsonPath("$.data.recentActivity.lastFivePrograms.length()").value(1));
    }

    @Test
    @Transactional
    void partialDynamicDeliveryCombinesWithFilesAndSupersedesOnlyTheSameService() throws Exception {
        db.execute("""
                insert into plan_file_assignments(file_id,subscription_id,revision,assigned_at,service_code)
                  values (random_uuid(),12,1,dateadd(hour,-3,now()),'PROGRAM');
                insert into subscription_program_revisions(subscription_id,revision,draft_version,coach_id,content)
                  values (12,2,1,1,'{}');
                insert into subscription_program_revision_services values (12,2,'NUTRITION');
                """);
        mvc.perform(get(COACH).with(user("1").roles("COACH")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.statistics.pendingPrograms").value(2))
                .andExpect(jsonPath("$.data.actionRequired.lastFivePendingPrograms[1].missingServices.length()").value(1))
                .andExpect(jsonPath("$.data.actionRequired.lastFivePendingPrograms[1].missingServices[0]").value("WORKOUT"));
        mvc.perform(get(ATHLETE).with(user("2").roles("ATHLETE")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.recentActivity.lastFivePrograms[0].publishedServices.length()").value(1))
                .andExpect(jsonPath("$.data.recentActivity.lastFivePrograms[0].publishedServices[0]").value("NUTRITION"));
        db.execute("""
                insert into plan_file_assignments(file_id,subscription_id,revision,assigned_at,service_code)
                  values (random_uuid(),12,3,now(),'WORKOUT');
                insert into subscription_program_revisions(subscription_id,revision,draft_version,coach_id,content)
                  values (12,4,2,1,'{}');
                insert into subscription_program_revision_services values (12,4,'NUTRITION');
                """);
        mvc.perform(get(COACH).with(user("1").roles("COACH")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.statistics.deliveredPrograms").value(2))
                .andExpect(jsonPath("$.data.statistics.pendingPrograms").value(1));
        mvc.perform(get(ATHLETE).with(user("2").roles("ATHLETE")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.actionRequired.pendingPrograms").value(1))
                .andExpect(jsonPath("$.data.recentActivity.lastFivePrograms[0].programRevision").value(4))
                .andExpect(jsonPath("$.data.recentActivity.lastFivePrograms[0].publishedServices.length()").value(2))
                .andExpect(jsonPath("$.data.recentActivity.lastFivePrograms[0].publishedServices[1]").value("WORKOUT"));
    }

    @Test
    void adminGetsOnlyAggregates() throws Exception {
        mvc.perform(get(ADMIN).with(user("5").roles("ADMIN"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.statistics.totalUsers").value(4))
                .andExpect(jsonPath("$.data.statistics.totalCoaches").value(2))
                .andExpect(jsonPath("$.data.statistics.newUsersLast7Days").value(3))
                .andExpect(jsonPath("$.data.statistics.suspendedUsers").value(1))
                .andExpect(jsonPath("$.data.statistics.activePlans").value(1))
                .andExpect(jsonPath("$.data.statistics.activeSubscriptions").value(5))
                .andExpect(jsonPath("$.data.actionRequired.pendingCoachApplications").value(2))
                .andExpect(jsonPath("$.data.actionRequired.pendingCoachProfiles").value(1))
                .andExpect(jsonPath("$.data.recentActivity").doesNotExist());
    }

    @Test
    @Transactional
    void listsHaveHardLimitsWhileTotalsIncludeAllRows() throws Exception {
        db.execute("""
                insert into plan_subscriptions(id,coach_id,plan_id,athlete_id,status,starts_at,ends_at,created_at)
                  select x,1,20,2,'ACTIVE',dateadd(day,-1,now()),dateadd(day,10,now()),now()
                  from system_range(100,115) n(x);
                insert into plan_file_assignments(file_id,subscription_id,revision,assigned_at,service_code)
                  select random_uuid(),x,1,now(),'PROGRAM' from system_range(100,107) n(x);
                """);
        mvc.perform(get(COACH).with(user("1").roles("COACH")))
                .andExpect(jsonPath("$.data.statistics.pendingPrograms").value(10))
                .andExpect(jsonPath("$.data.statistics.deliveredPrograms").value(9))
                .andExpect(jsonPath("$.data.statistics.expiringSubscriptions").value(4))
                .andExpect(jsonPath("$.data.actionRequired.lastFivePendingPrograms.length()").value(5))
                .andExpect(jsonPath("$.data.actionRequired.lastFivePendingPrograms[0].subscriptionId").value(115));
        mvc.perform(get(ATHLETE).with(user("2").roles("ATHLETE")))
                .andExpect(jsonPath("$.data.recentActivity.lastFivePrograms.length()").value(5))
                .andExpect(jsonPath("$.data.recentActivity.lastFivePrograms[0].subscriptionId").value(107));
    }

    @Test
    void dashboardReadsHaveFixedStatementBudgets() throws Exception {
        assertSelectCount(COACH, "1", "COACH", 3);
        assertSelectCount(ATHLETE, "2", "ATHLETE", 2);
        assertSelectCount(ADMIN, "5", "ADMIN", 1);
    }

    private void assertSelectCount(String path, String id, String role, int expected) throws Exception {
        db.execute("SET QUERY_STATISTICS TRUE");
        try {
            mvc.perform(get(path).with(user(id).roles(role))).andExpect(status().isOk());
            var reads = db.queryForObject("""
                    select coalesce(sum(execution_count),0) from information_schema.query_statistics
                    where lower(trim(sql_statement)) like 'select %'
                    and lower(sql_statement) not like '%information_schema%'
                    """, Integer.class);
            assertThat(reads).as(path).isEqualTo(expected);
        } finally {
            db.execute("SET QUERY_STATISTICS FALSE");
        }
    }

    @Test
    void rolesCannotReadOtherDashboards() throws Exception {
        for (String route : new String[]{ADMIN,COACH,ATHLETE}) {
            mvc.perform(get(route)).andExpect(status().isUnauthorized());
            for (String role : new String[]{"ADMIN","COACH","ATHLETE"}) {
                if (route.equals(ADMIN) && role.equals("ADMIN") || route.equals(COACH) && role.equals("COACH")
                        || route.equals(ATHLETE) && role.equals("ATHLETE")) continue;
                mvc.perform(get(route).with(user("1").roles(role))).andExpect(status().isForbidden());
            }
        }
        mvc.perform(get(COACH).with(user("4").roles("COACH"))).andExpect(status().isForbidden());
    }

    @Test
    @Transactional
    void expiryWindowIsInclusiveAndStartIsInclusiveEndExclusive() {
        var at = Instant.parse("2035-01-01T00:00:00Z");
        db.update("update plan_subscriptions set starts_at=?, ends_at=? where id=12", at, at.plusSeconds(604800));
        assertThat(dashboard.coachStats(1,at,at.plusSeconds(604800)).expiringSubscriptions()).isOne();
        assertThat(dashboard.coachStats(1,at,at.plusSeconds(604799)).expiringSubscriptions()).isZero();
        assertThat(dashboard.athleteStats(2,at.plusSeconds(604800),at.plusSeconds(604801)).stats().activeSubscriptions()).isZero();
    }

    @Test
    @Transactional
    void earlyEndedTermsLeaveBothDashboardsAndAllActionCounters() throws Exception {
        db.update("""
                update plan_subscriptions set scheduled_ends_at=ends_at, ends_at=now(), status='EXPIRED'
                where id in (10,11,12)
                """);
        mvc.perform(get(COACH).with(user("1").roles("COACH")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.statistics.activeSubscriptions").value(1))
                .andExpect(jsonPath("$.data.statistics.deliveredPrograms").value(0))
                .andExpect(jsonPath("$.data.statistics.pendingPrograms").value(1))
                .andExpect(jsonPath("$.data.actionRequired.lastFivePendingPrograms[0].subscriptionId").value(14));
        mvc.perform(get(ATHLETE).with(user("2").roles("ATHLETE")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.statistics.activeSubscriptions").value(1))
                .andExpect(jsonPath("$.data.actionRequired.pendingAssessments").value(0))
                .andExpect(jsonPath("$.data.actionRequired.pendingPrograms").value(1))
                .andExpect(jsonPath("$.data.recentActivity.lastFivePrograms.length()").value(1))
                .andExpect(jsonPath("$.data.recentActivity.lastFivePrograms[0].subscriptionId").value(13));
        assertThat(db.queryForObject("select count(*) from plan_file_assignments where subscription_id=10", Long.class)).isEqualTo(3);
    }

    @Test
    @Transactional
    void pendingBasicInfoIsSeparateFromAssessmentAndActionablePrograms() throws Exception {
        db.update("update plan_subscriptions set basic_info_required=true where id=12");
        mvc.perform(get(COACH).with(user("1").roles("COACH")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.statistics.waitingForBasicInfo").value(1))
                .andExpect(jsonPath("$.data.statistics.pendingPrograms").value(1))
                .andExpect(jsonPath("$.data.actionRequired.lastFivePendingPrograms.length()").value(1));
        mvc.perform(get(ATHLETE).with(user("2").roles("ATHLETE")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.actionRequired.pendingBasicInfo").value(1))
                .andExpect(jsonPath("$.data.actionRequired.pendingAssessments").value(1))
                .andExpect(jsonPath("$.data.actionRequired.pendingPrograms").value(1));
        db.update("update plan_subscriptions set basic_age_years=28,basic_height_cm=178.5,basic_weight_kg=75.2 where id=12");
        mvc.perform(get(COACH).with(user("1").roles("COACH")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.statistics.waitingForBasicInfo").value(0))
                .andExpect(jsonPath("$.data.statistics.pendingPrograms").value(2));
    }
}
