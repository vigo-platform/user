package ir.vigoapp.user;

import ir.vigoapp.contracts.storage.v1.FileMetadata;
import ir.vigoapp.contracts.storage.v1.FilePurpose;
import ir.vigoapp.contracts.storage.v1.FileStatus;
import ir.vigoapp.contracts.storage.v1.FileVisibility;
import ir.vigoapp.user.grpc.GrpcServerLifecycle;
import ir.vigoapp.user.repository.CoachPlanIncludeRepository;
import ir.vigoapp.user.repository.CoachPlanRepository;
import ir.vigoapp.user.repository.CoachRepository;
import ir.vigoapp.user.repository.PlanPurchaseRepository;
import ir.vigoapp.user.repository.UserRepository;
import ir.vigoapp.user.repository.plan.CoachPlanSelectionRepository;
import ir.vigoapp.user.service.storage.ProgramFileStorageEvidence;
import ir.vigoapp.user.service.storage.StorageClient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:dynamicprogram;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=none",
        "spring.kafka.bootstrap-servers=localhost:9092", "app.outbox.enabled=false",
        "app.assessment.enabled=true", "app.subscription-program-upload.enabled=true",
        "app.notification.in-app.enabled=true", "app.notification.signing-key=01020304",
        "app.dynamic-program.enabled=true"})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DynamicProgramTest {
    private static final String COACH = "/api/v1/coaches/me/subscriptions";
    private static final String CATALOG = "/api/v1/program-catalog";
    private static final String MINE = "/api/v1/users/me/subscriptions";

    private static final String DRAFT = """
            {
              "workout": { "days": [
                { "day_number": 1, "title": "Chest & back", "is_rest_day": false, "notes": "Warm up 10 minutes.",
                  "exercises": [
                    { "position": 1, "exercise_id": 1001, "sets": 4, "reps_min": 8, "reps_max": 12,
                      "rest_seconds": 90, "tempo": "2-0-1", "rpe": 7.5 },
                    { "position": 2, "exercise_id": null, "name": "Cable pull-through", "sets": 3,
                      "duration_seconds": 45, "rest_seconds": 60 } ] },
                { "day_number": 2, "title": "Rest", "is_rest_day": true, "exercises": [] }
              ] },
              "nutrition": { "days": [
                { "day_number": 1, "title": "Day 1", "meals": [
                  { "position": 1, "meal_type": "BREAKFAST", "title": "Breakfast", "time_hint": "07:30",
                    "items": [
                      { "position": 1, "food_id": 2001, "amount": 2, "unit": "SERVING" },
                      { "position": 2, "food_id": 2002, "amount": 100, "unit": "GRAM" },
                      { "position": 3, "food_id": null, "name": "Home-made bread", "amount": 80, "unit": "GRAM" } ] } ] }
              ] }
            }
            """;
    private static final String WORKOUT_ONLY = """
            { "workout": { "days": [
              { "day_number": 1, "title": "Full body", "exercises": [
                { "exercise_id": 1001, "sets": 3, "reps_min": 10 } ] } ] } }
            """;
    private static final String ALL_KINDS = DRAFT.stripTrailing().substring(0, DRAFT.stripTrailing().length() - 1) + """
            , "supplement": { "items": [
              { "supplement_id": 3001, "dose": 5, "unit": "GRAM",
                "timing": "POST_WORKOUT", "frequency": "DAILY" } ] } }
            """;

    @MockitoBean GrpcServerLifecycle grpc;
    @MockitoBean JwtDecoder decoder;
    @MockitoBean StorageClient storage;
    @MockitoBean UserRepository users;
    @MockitoBean CoachPlanSelectionRepository selections;
    @MockitoBean CoachRepository coaches;
    @MockitoBean CoachPlanIncludeRepository includes;
    @MockitoBean PlanPurchaseRepository scopes;
    @MockitoBean CoachPlanRepository plans;
    @MockitoBean ProgramFileStorageEvidence evidence;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired tools.jackson.databind.ObjectMapper catalogJson;

    @BeforeAll
    void schema() throws Exception {
        ProgramSchema.create(db);
        db.execute("""
                insert into users values (1,'Coach'),(2,'Athlete'),(3,'Other');
                insert into coach_athletes (id,coach_id,user_id,first_name,last_name) values (55,1,2,'Test','Athlete');
                insert into coach_plans values (3,'Workout plan',false,null);
                insert into coach_plan_includes values (3,1),(3,2),(3,3),(3,4);
                insert into plan_subscriptions (id,coach_id,plan_id,athlete_id,order_id,status,starts_at,ends_at,created_at) values
                  (10,1,3,2,100,'ACTIVE',dateadd('HOUR',-1,now()),dateadd('DAY',1,now()),now()),
                  (20,1,3,2,200,'ACTIVE',dateadd('HOUR',-1,now()),dateadd('DAY',1,now()),now()),
                  (22,1,3,2,202,'ACTIVE',dateadd('HOUR',-1,now()),dateadd('DAY',1,now()),now()),
                  (23,1,3,2,203,'ACTIVE',dateadd('HOUR',-1,now()),dateadd('DAY',1,now()),now()),
                  (24,1,3,2,204,'CANCELLED',dateadd('HOUR',-1,now()),dateadd('DAY',1,now()),now()),
                  (25,1,3,2,205,'ACTIVE',dateadd('HOUR',-1,now()),dateadd('DAY',1,now()),now()),
                  (26,1,3,2,206,'ACTIVE',dateadd('HOUR',-1,now()),dateadd('DAY',1,now()),now()),
                  (27,1,3,2,207,'ACTIVE',dateadd('HOUR',-1,now()),dateadd('DAY',1,now()),now()),
                  (28,1,3,2,208,'ACTIVE',dateadd('HOUR',-1,now()),dateadd('DAY',1,now()),now()),
                  (29,1,3,2,209,'ACTIVE',dateadd('HOUR',-1,now()),dateadd('DAY',1,now()),now()),
                  (30,1,3,2,210,'ACTIVE',dateadd('HOUR',-1,now()),dateadd('DAY',1,now()),now());
                insert into plan_subscriptions (id,coach_id,plan_id,athlete_id,order_id,status,starts_at,ends_at,created_at,
                    roster_athlete_id,assignment_key,assignment_fingerprint,assessment_required) values
                  (21,1,3,2,null,'ACTIVE',dateadd('HOUR',-1,now()),dateadd('DAY',1,now()),now(),
                    55,random_uuid(),'fingerprint',true);
                insert into plan_purchases values
                  (1000,1,2,3,10,100),(2000,1,2,3,20,200),(2020,1,2,3,22,202),(2030,1,2,3,23,203),
                  (2040,1,2,3,24,204),(2050,1,2,3,25,205),(2060,1,2,3,26,206),(2070,1,2,3,27,207),
                  (2080,1,2,3,28,208),(2090,1,2,3,29,209),(2100,1,2,3,30,210);
                insert into plan_purchase_assessment_scopes (purchase_id,form_version,services,subscription_id) values
                  (1000,1,'["WORKOUT","NUTRITION"]',null),
                  (2000,1,'["WORKOUT","NUTRITION"]',null),
                  (2020,1,'["WORKOUT","NUTRITION"]',null),
                  (2040,1,'["WORKOUT"]',null),
                  (2050,1,'["WORKOUT"]',null),
                  (2060,1,'["WORKOUT"]',null),
                  (2070,1,'["WORKOUT","NUTRITION"]',null),
                  (2080,1,'["WORKOUT","NUTRITION","SUPPLEMENT"]',null),
                  (2090,1,'["WORKOUT","NUTRITION"]',null),
                  (2100,1,'["WORKOUT","NUTRITION"]',null),
                  (null,1,'["SUPPLEMENT"]',21);
                insert into subscription_assessments (subscription_id, submitted_at, revision) values
                  (10, now(), 2),(20, now(), 1),(22, now(), 1),(23, now(), 1),(24, now(), 1),(25, now(), 1),(26, now(), 1),(27, now(), 2),
                  (28, now(), 1),(29, now(), 1),(30, now(), 1);
                insert into exercise_catalog (id,scope,coach_id,name,name_fa,category,muscle_group,equipment_level,description,is_active) values
                  (1001,'GLOBAL',null,'Barbell Squat','اسکوات هالتر','STRENGTH','Quadriceps','GYM','desc',true),
                  (1002,'GLOBAL',null,'Retired Move','حرکت حذف‌شده','CARDIO','Full body','NONE','desc',false),
                  (1003,'COACH',1,'Coach Move','حرکت مربی','CORE','Core','NONE','desc',true),
                  (1004,'COACH',3,'Other Coach Move','حرکت مربی دیگر','STRENGTH','Back','BASIC','desc',true);
                insert into food_catalog (id,scope,coach_id,name_fa,name_en,category,serving_label,serving_grams,kcal,protein_g,carb_g,fat_g,fiber_g,is_active) values
                  (2001,'GLOBAL',null,'تخم‌مرغ','Egg','PROTEIN','1 egg (50 g)',50,77.5,6.5,0.6,5.5,0,true),
                  (2002,'GLOBAL',null,'برنج سفید پخته','Cooked white rice','GRAIN','1 cup (158 g)',158,205,4.3,44.5,0.4,0.6,true),
                  (2003,'COACH',1,'پنیر محلی',null,'DAIRY','30 g',30,78,5.2,0.9,6.0,0,true),
                  (2004,'COACH',3,'غذای مربی دیگر',null,'PROTEIN','100 g',100,100,10,10,10,0,true);
                insert into supplement_catalog (id,scope,coach_id,name_fa,name_en,category,default_unit,default_note,is_active) values
                  (3001,'GLOBAL',null,'کراتین مونوهیدرات','Creatine monohydrate','CREATINE','GRAM','5 g daily',true),
                  (3002,'GLOBAL',null,'ویتامین قدیمی','Old vitamin','VITAMIN','TABLET',null,false);
                """);
    }

    @Test
    void brunoRequestsMatchEnabledMvcRoutes(
            @Autowired @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping")
            org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping mappings) throws Exception {
        BrunoCoverage.verify(mappings, Set.of("Dynamic Program"));
    }

    private static String body(int draftVersion, Integer assessmentRevision, String content) {
        return "{\"draft_version\":" + draftVersion
                + (assessmentRevision == null ? "" : ",\"assessment_revision\":" + assessmentRevision)
                + ",\"content\":" + content + "}";
    }

    private static String publishBody(int expectedRevision, int draftVersion) {
        return "{\"expected_revision\":" + expectedRevision + ",\"draft_version\":" + draftVersion + "}";
    }

    private static String publishBody(int expectedRevision, int draftVersion, String kindsJson) {
        return "{\"expected_revision\":" + expectedRevision + ",\"draft_version\":" + draftVersion
                + ",\"kinds\":" + kindsJson + "}";
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void deletedSubscriptionHidesDynamicProgramButPreservesSnapshot() throws Exception {
        var account = new ir.vigoapp.user.entity.UserAccount();
        account.setId(1L);
        account.setRole(ir.vigoapp.user.domain.Role.COACH);
        var profile = new ir.vigoapp.user.entity.CoachProfile();
        profile.setUser(account);
        profile.setUserId(1L);
        profile.setStatus(ir.vigoapp.user.domain.CoachStatus.APPROVED);
        when(coaches.findByUserId(1L)).thenReturn(java.util.Optional.of(profile));
        db.update("""
                insert into plan_subscriptions(id,coach_id,plan_id,athlete_id,status,starts_at,ends_at,created_at)
                values (190,1,3,2,'ACTIVE',dateadd(day,-1,now()),dateadd(day,1,now()),now())
                """);
        var coach = user("1").roles("COACH");
        var athlete = user("2").roles("ATHLETE");
        String term = COACH + "/190";
        String program = term + "/program";
        mvc.perform(put(program + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(0, null, WORKOUT_ONLY))).andExpect(status().isOk());
        mvc.perform(post(program + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 1))).andExpect(status().isCreated());
        mvc.perform(get(MINE + "/190/program").with(athlete)).andExpect(status().isOk());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(term).with(coach))
                .andExpect(status().isNoContent());
        for (String path : List.of(program, program + "/draft", program + "/revisions", program + "/revisions/1")) {
            mvc.perform(get(path).with(coach)).andExpect(status().isNotFound());
        }
        mvc.perform(get(MINE + "/190/program").with(athlete)).andExpect(status().isNotFound());
        mvc.perform(put(program + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(1, null, WORKOUT_ONLY))).andExpect(status().isNotFound());
        mvc.perform(post(program + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(1, 1))).andExpect(status().isNotFound());
        org.assertj.core.api.Assertions.assertThat(db.queryForObject(
                "select count(*) from subscription_program_revisions where subscription_id=190", Long.class)).isOne();
        org.assertj.core.api.Assertions.assertThat(db.queryForObject(
                "select count(*) from subscription_program_drafts where subscription_id=190", Long.class)).isOne();
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void earlyEndPreservesDynamicRevisionButStopsAthleteAccessAndFurtherPublications() throws Exception {
        var account = new ir.vigoapp.user.entity.UserAccount();
        account.setId(1L);
        account.setRole(ir.vigoapp.user.domain.Role.COACH);
        var profile = new ir.vigoapp.user.entity.CoachProfile();
        profile.setUser(account);
        profile.setUserId(1L);
        profile.setStatus(ir.vigoapp.user.domain.CoachStatus.APPROVED);
        when(coaches.findByUserId(1L)).thenReturn(java.util.Optional.of(profile));
        db.update("""
                insert into plan_subscriptions(id,coach_id,plan_id,athlete_id,status,starts_at,ends_at,created_at)
                values (190,1,3,2,'ACTIVE',dateadd(day,-1,now()),dateadd(day,1,now()),now())
                """);
        var coach = user("1").roles("COACH");
        var athlete = user("2").roles("ATHLETE");
        String term = COACH + "/190";
        String program = term + "/program";
        mvc.perform(put(program + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(0, null, WORKOUT_ONLY))).andExpect(status().isOk());
        mvc.perform(post(program + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 1))).andExpect(status().isCreated());
        mvc.perform(get(MINE + "/190/program").with(athlete)).andExpect(status().isOk());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch(term + "/end").with(coach))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.end_reason").value("COACH_ENDED"));
        mvc.perform(get(program).with(coach)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.subscription_status").value("EXPIRED"))
                .andExpect(jsonPath("$.data.end_reason").value("COACH_ENDED"))
                .andExpect(jsonPath("$.data.can_end").value(false))
                .andExpect(jsonPath("$.data.ended_at").isNotEmpty())
                .andExpect(jsonPath("$.data.scheduled_ends_at").isNotEmpty());
        for (String path : List.of(program + "/draft", program + "/revisions", program + "/revisions/1")) {
            mvc.perform(get(path).with(coach)).andExpect(status().isOk());
        }
        mvc.perform(get(MINE + "/190/program").with(athlete)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SUBSCRIPTION_NOT_ACTIVE"));
        mvc.perform(put(program + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(1, null, WORKOUT_ONLY))).andExpect(status().isForbidden());
        mvc.perform(post(program + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(1, 1))).andExpect(status().isForbidden());
        org.assertj.core.api.Assertions.assertThat(db.queryForObject(
                "select count(*) from subscription_program_revisions where subscription_id=190", Long.class)).isOne();
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void requiredAssessmentBlocksAllDynamicPublicationsUntilFinalSubmission() throws Exception {
        // Cover website purchases and manual terms using the same assessment status view.
        db.execute("""
                insert into plan_subscriptions (id,coach_id,plan_id,athlete_id,order_id,status,starts_at,ends_at,created_at)
                values (191,1,3,2,2191,'ACTIVE',dateadd(day,-1,now()),dateadd(day,1,now()),now());
                insert into plan_purchases values (3191,1,2,3,191,2191);
                insert into plan_purchase_assessment_scopes values (3191,1,'["WORKOUT","NUTRITION"]',null);
                insert into plan_subscriptions (id,coach_id,plan_id,athlete_id,status,starts_at,ends_at,created_at,
                    roster_athlete_id,assignment_key,assignment_fingerprint,assessment_required)
                values (192,1,3,2,'ACTIVE',dateadd(day,-1,now()),dateadd(day,1,now()),now(),55,random_uuid(),'fingerprint',true);
                insert into plan_purchase_assessment_scopes values (null,1,'["WORKOUT","NUTRITION"]',192);
                """);
        var coach = user("1").roles("COACH");
        var athlete = user("2").roles("ATHLETE");
        for (long id : List.of(191L, 192L)) {
            String base = COACH + "/" + id + "/program";
            String athleteUrl = MINE + "/" + id + "/program";
            long before = db.queryForObject("select count(*) from outbox", Long.class);
            // Drafts can be prepared privately even before any assessment answers exist.
            mvc.perform(put(base + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                            .content(body(0, null, DRAFT)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.draft_version").value(1));
            // Neither the default publication nor a selected subset bypasses assessment.
            for (String request : List.of(publishBody(0, 1), publishBody(0, 1, "[\"WORKOUT\"]"))) {
                mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON).content(request))
                        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ASSESSMENT_REQUIRED"));
            }
            // Saved assessment answers without final consent still do not unlock delivery.
            db.update("insert into subscription_assessments(subscription_id,revision) values (?,1)", id);
            mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                            .content(publishBody(0, 1, "[\"NUTRITION\"]")))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ASSESSMENT_REQUIRED"));
            mvc.perform(get(base + "/revisions").with(coach))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.current_revision").value(0))
                    .andExpect(jsonPath("$.data.items", hasSize(0)));
            mvc.perform(get(base + "/draft").with(coach))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.draft_version").value(1));
            mvc.perform(get(athleteUrl).with(athlete)).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("PROGRAM_NOT_ASSIGNED"));
            assertThat(db.queryForObject("select count(*) from outbox", Long.class)).isEqualTo(before);

            // The final-submission timestamp on this exact term is the authoritative gate.
            db.update("update subscription_assessments set submitted_at=now(), revision=2 where subscription_id=?", id);
            mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                            .content(publishBody(0, 1, "[\"WORKOUT\"]")))
                    .andExpect(status().isCreated()).andExpect(jsonPath("$.data.program_revision").value(1))
                    .andExpect(jsonPath("$.data.kinds", contains("WORKOUT")));
            mvc.perform(get(athleteUrl).with(athlete)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.deliveries[*].service", contains("WORKOUT")));
            assertThat(db.queryForObject("select count(*) from outbox", Long.class)).isEqualTo(before + 1);
        }
        verifyNoInteractions(storage);
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void invalidAssessmentScopeBlocksDynamicPublicationButWaivedAssessmentDoesNot() throws Exception {
        db.execute("""
                insert into plan_subscriptions (id,coach_id,plan_id,athlete_id,order_id,status,starts_at,ends_at,created_at)
                values (193,1,3,2,2193,'ACTIVE',dateadd(day,-1,now()),dateadd(day,1,now()),now());
                insert into plan_purchases values (3193,1,2,3,193,2193);
                insert into plan_subscriptions (id,coach_id,plan_id,athlete_id,status,starts_at,ends_at,created_at,
                    roster_athlete_id,assignment_key,assignment_fingerprint,assessment_required) values
                    (194,1,3,2,'ACTIVE',dateadd(day,-1,now()),dateadd(day,1,now()),now(),55,random_uuid(),'fingerprint',true),
                    (195,1,3,2,'ACTIVE',dateadd(day,-1,now()),dateadd(day,1,now()),now(),55,random_uuid(),'fingerprint',false);
                insert into plan_purchase_assessment_scopes values (null,2,'["WORKOUT"]',194);
                insert into subscription_assessments (subscription_id,submitted_at,revision) values (193,now(),1),(194,now(),1);
                """);
        var coach = user("1").roles("COACH");
        long before = db.queryForObject("select count(*) from outbox", Long.class);
        for (long id : List.of(193L, 194L, 195L)) {
            String base = COACH + "/" + id + "/program";
            mvc.perform(put(base + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                            .content(body(0, null, WORKOUT_ONLY))).andExpect(status().isOk());
            var publication = mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                            .content(publishBody(0, 1)));
            if (id == 195L) {
                publication.andExpect(status().isCreated()).andExpect(jsonPath("$.data.program_revision").value(1));
            } else {
                publication.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ASSESSMENT_SCOPE_UNAVAILABLE"));
                mvc.perform(get(base + "/revisions").with(coach))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.data.current_revision").value(0));
                assertThat(db.queryForObject("select count(*) from outbox", Long.class)).isEqualTo(before);
            }
        }
        assertThat(db.queryForObject("select count(*) from outbox", Long.class)).isEqualTo(before + 1);
        verifyNoInteractions(storage);
    }

    @Test
    void selectedKindsPublishIndependentlyAndKeepOtherDraftsAndDeliveries() throws Exception {
        var coach = user("1").roles("COACH");
        var athlete = user("2").roles("ATHLETE");
        String base = COACH + "/28/program";
        String athleteUrl = MINE + "/28/program";
        long before = db.queryForObject("select count(*) from outbox", Long.class);
        mvc.perform(put(base + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(0, 1, ALL_KINDS))).andExpect(status().isOk());
        mvc.perform(get(base).with(coach))
                .andExpect(jsonPath("$.data.draft.unpublished_kinds", contains("WORKOUT", "NUTRITION", "SUPPLEMENT")));
        org.assertj.core.api.Assertions.assertThat(db.queryForObject("select count(*) from outbox", Long.class)).isEqualTo(before);
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 1, "[\"WORKOUT\"]")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.kinds", contains("WORKOUT")))
                .andExpect(jsonPath("$.data.program_revision").value(1));
        mvc.perform(get(base).with(coach))
                .andExpect(jsonPath("$.data.delivery.status").value("WAITING_FOR_PROGRAM"))
                .andExpect(jsonPath("$.data.draft.has_unpublished_changes").value(true))
                .andExpect(jsonPath("$.data.draft.unpublished_kinds", contains("NUTRITION", "SUPPLEMENT")));
        mvc.perform(get(base + "/draft").with(coach))
                .andExpect(jsonPath("$.data.draft_version").value(1))
                .andExpect(jsonPath("$.data.content.workout.days[0].title").value("Chest & back"))
                .andExpect(jsonPath("$.data.content.nutrition.days[0].title").value("Day 1"))
                .andExpect(jsonPath("$.data.content.supplement.items[0].dose").value(5));
        mvc.perform(get(athleteUrl).with(athlete))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deliveries", hasSize(1)))
                .andExpect(jsonPath("$.data.deliveries[0].service").value("WORKOUT"))
                .andExpect(jsonPath("$.data.content.nutrition").doesNotExist())
                .andExpect(jsonPath("$.data.content.supplement").doesNotExist());
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(1, 1, "[\"NUTRITION\"]")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.kinds", contains("NUTRITION")))
                .andExpect(jsonPath("$.data.program_revision").value(2));
        mvc.perform(get(base).with(coach))
                .andExpect(jsonPath("$.data.draft.unpublished_kinds", contains("SUPPLEMENT")));
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(2, 1, "[\"SUPPLEMENT\"]")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.kinds", contains("SUPPLEMENT")))
                .andExpect(jsonPath("$.data.program_revision").value(3));
        mvc.perform(get(base).with(coach))
                .andExpect(jsonPath("$.data.delivery.status").value("DELIVERED"))
                .andExpect(jsonPath("$.data.draft.has_unpublished_changes").value(false))
                .andExpect(jsonPath("$.data.draft.unpublished_kinds", hasSize(0)));
        mvc.perform(get(athleteUrl).with(athlete))
                .andExpect(jsonPath("$.data.deliveries", hasSize(3)))
                .andExpect(jsonPath("$.data.deliveries[*].program_revision", contains(1, 2, 3)));

        // Editing nutrition alone must not make the unchanged workout or supplements pending.
        String edited = ALL_KINDS.replace("Day 1", "Updated nutrition");
        mvc.perform(put(base + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(1, 1, edited))).andExpect(status().isOk());
        mvc.perform(get(base).with(coach))
                .andExpect(jsonPath("$.data.draft.unpublished_kinds", contains("NUTRITION")));
        mvc.perform(get(athleteUrl).with(athlete))
                .andExpect(jsonPath("$.data.deliveries[1].content.days[0].title").value("Day 1"));
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(3, 2, "[\"NUTRITION\"]")))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.program_revision").value(4));
        mvc.perform(get(base).with(coach))
                .andExpect(jsonPath("$.data.draft.has_unpublished_changes").value(false));
        mvc.perform(get(athleteUrl).with(athlete))
                .andExpect(jsonPath("$.data.deliveries[*].program_revision", contains(1, 4, 3)))
                .andExpect(jsonPath("$.data.deliveries[1].content.days[0].title").value("Updated nutrition"));

        // Multiple selected kinds share the same new revision, in canonical order.
        String editedAgain = edited.replace("Chest & back", "Updated workout").replace("\"dose\": 5", "\"dose\": 6");
        mvc.perform(put(base + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(2, 1, editedAgain))).andExpect(status().isOk());
        mvc.perform(get(base).with(coach))
                .andExpect(jsonPath("$.data.draft.unpublished_kinds", contains("WORKOUT", "SUPPLEMENT")));
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(4, 3, "[\"SUPPLEMENT\",\"WORKOUT\"]")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.kinds", contains("WORKOUT", "SUPPLEMENT")))
                .andExpect(jsonPath("$.data.program_revision").value(5));
        mvc.perform(get(athleteUrl).with(athlete))
                .andExpect(jsonPath("$.data.deliveries[*].program_revision", contains(5, 4, 5)));
        mvc.perform(get(base + "/revisions/1").with(coach))
                .andExpect(jsonPath("$.data.content.workout.days[0].title").value("Chest & back"))
                .andExpect(jsonPath("$.data.content.nutrition").doesNotExist());
        mvc.perform(get(base + "/revisions/5").with(coach))
                .andExpect(jsonPath("$.data.content.kinds", contains("WORKOUT", "SUPPLEMENT")))
                .andExpect(jsonPath("$.data.content.nutrition").doesNotExist());
        mvc.perform(get(base).with(coach))
                .andExpect(jsonPath("$.data.draft.has_unpublished_changes").value(false));
        var events = db.queryForList("select payload from outbox order by id", String.class);
        org.assertj.core.api.Assertions.assertThat(events).hasSize((int) before + 5);
        var json = tools.jackson.databind.json.JsonMapper.builder().build();
        var first = json.readTree(events.get((int) before));
        var last = json.readTree(events.getLast());
        org.assertj.core.api.Assertions.assertThat(first.at("/data/template_parameters/title").asString()).isEqualTo("انتشار برنامه جدید");
        org.assertj.core.api.Assertions.assertThat(last.at("/data/template_parameters/title").asString()).isEqualTo("به‌روزرسانی برنامه");
        org.assertj.core.api.Assertions.assertThat(last.at("/data/template_parameters/body").asString()).contains("تمرینی و مکمل").doesNotContain("غذایی");
        org.assertj.core.api.Assertions.assertThat(last.at("/data/deliveries/0/recipient/user_id").asString()).isEqualTo("2");
    }

    @Test
    void selectedKindsValidationAndConflictsNeverPartiallyPublish() throws Exception {
        var coach = user("1").roles("COACH");
        String base = COACH + "/29/program";
        mvc.perform(put(base + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(0, 1, WORKOUT_ONLY))).andExpect(status().isOk());
        for (String invalid : List.of("null", "\"WORKOUT\"", "[]", "[null]", "[1]", "[\"OTHER\"]",
                "[\"WORKOUT\",\"WORKOUT\"]")) {
            mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                            .content(publishBody(0, 1, invalid)))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 1, "[\"WORKOUT\",\"NUTRITION\"]")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROGRAM_EMPTY"))
                .andExpect(jsonPath("$.data.kind").value("NUTRITION"));
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 1, "[\"SUPPLEMENT\"]")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROGRAM_KIND_NOT_IN_PLAN"));
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 2, "[\"WORKOUT\"]")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROGRAM_DRAFT_CHANGED"));
        mvc.perform(post(base + "/publish").with(user("3").roles("COACH")).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 1, "[\"WORKOUT\"]"))).andExpect(status().isNotFound());
        mvc.perform(get(base + "/revisions").with(coach))
                .andExpect(jsonPath("$.data.current_revision").value(0))
                .andExpect(jsonPath("$.data.items", hasSize(0)));
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 1, "[\"WORKOUT\"]"))).andExpect(status().isCreated());
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 1, "[\"WORKOUT\"]")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROGRAM_REVISION_CONFLICT"));
    }

    @Test
    void obsoleteCatalogueReferenceInAnUnselectedSectionDoesNotBlockPublication() throws Exception {
        var coach = user("1").roles("COACH");
        String base = COACH + "/30/program";
        mvc.perform(put(base + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(0, 1, DRAFT))).andExpect(status().isOk());
        db.update("UPDATE food_catalog SET is_active=false WHERE id=2001");
        try {
            mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                            .content(publishBody(0, 1, "[\"WORKOUT\",\"NUTRITION\"]")))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
            mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                            .content(publishBody(0, 1, "[\"WORKOUT\"]")))
                    .andExpect(status().isCreated()).andExpect(jsonPath("$.data.kinds", contains("WORKOUT")));
            mvc.perform(get(base).with(coach))
                    .andExpect(jsonPath("$.data.draft.unpublished_kinds", contains("NUTRITION")));
        } finally {
            db.update("UPDATE food_catalog SET is_active=true WHERE id=2001");
        }
        // A later FILE delivery of workout must remain current when nutrition is selected.
        db.update("""
                INSERT INTO plan_file_assignments (file_id, subscription_id, revision, assigned_at, service_code)
                VALUES (?, 30, 2, now(), 'WORKOUT')
                """, UUID.randomUUID());
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(2, 1, "[\"NUTRITION\"]")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.program_revision").value(3));
        mvc.perform(get(MINE + "/30/program").with(user("2").roles("ATHLETE")))
                .andExpect(jsonPath("$.data.deliveries[*].program_revision", contains(2, 3)))
                .andExpect(jsonPath("$.data.deliveries[*].source", contains("FILE", "DYNAMIC")));
    }

    @Test
    void overviewShowsEntitlementsAssessmentAndDraftState() throws Exception {
        var coach = user("1").roles("COACH");
        mvc.perform(get(COACH + "/27/program").with(coach))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.subscription_id").value(27))
                .andExpect(jsonPath("$.data.plan_id").value(3))
                .andExpect(jsonPath("$.data.athlete_id").value(2))
                .andExpect(jsonPath("$.data.allowed_kinds", contains("WORKOUT", "NUTRITION")))
                .andExpect(jsonPath("$.data.assessment.available").value(true))
                .andExpect(jsonPath("$.data.assessment.revision").value(2))
                .andExpect(jsonPath("$.data.delivery.status").value("WAITING_FOR_PROGRAM"))
                .andExpect(jsonPath("$.data.delivery.source").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.delivery.program_revision").value(0))
                .andExpect(jsonPath("$.data.draft.exists").value(false))
                .andExpect(jsonPath("$.data.draft.draft_version").value(0));
        // Legacy purchase without a services snapshot falls back to the plan's current includes.
        mvc.perform(get(COACH + "/23/program").with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allowed_kinds", contains("WORKOUT", "NUTRITION", "SUPPLEMENT")));
        // Roster assignment uses its subscription-scoped snapshot (SUPPLEMENT only).
        mvc.perform(get(COACH + "/21/program").with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allowed_kinds", contains("SUPPLEMENT")))
                .andExpect(jsonPath("$.data.assessment.available").value(false))
                .andExpect(jsonPath("$.data.assessment.revision").value(org.hamcrest.Matchers.nullValue()));
        // Ownership and role gates.
        mvc.perform(get(COACH + "/27/program").with(user("3").roles("COACH"))).andExpect(status().isNotFound());
        mvc.perform(get(COACH + "/27/program").with(user("2").roles("ATHLETE"))).andExpect(status().isForbidden());
        mvc.perform(get(COACH + "/27/program")).andExpect(status().isUnauthorized());
    }

    @Test
    void draftSaveReloadAndOptimisticConcurrency() throws Exception {
        var coach = user("1").roles("COACH");
        String draftUrl = COACH + "/20/program/draft";
        mvc.perform(get(draftUrl).with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draft_version").value(0))
                .andExpect(jsonPath("$.data.content").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.allowed_kinds", contains("WORKOUT", "NUTRITION")));
        mvc.perform(put(draftUrl).with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(0, 1, DRAFT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.subscription_id").value(20))
                .andExpect(jsonPath("$.data.draft_version").value(1))
                .andExpect(jsonPath("$.data.assessment_revision").value(1))
                .andExpect(jsonPath("$.data.content.workout.days[0].exercises[0].name").value("Barbell Squat"))
                .andExpect(jsonPath("$.data.content.workout.days[0].exercises[1].name").value("Cable pull-through"))
                .andExpect(jsonPath("$.data.content.nutrition.days[0].meals[0].items[0].name").value("تخم‌مرغ"))
                .andExpect(jsonPath("$.data.content.supplement").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.summary.workout.training_days").value(1))
                .andExpect(jsonPath("$.data.summary.workout.rest_days").value(1))
                .andExpect(jsonPath("$.data.summary.workout.total_exercises").value(2))
                .andExpect(jsonPath("$.data.summary.workout.total_sets").value(7))
                .andExpect(jsonPath("$.data.summary.nutrition.days").value(1))
                .andExpect(jsonPath("$.data.summary.nutrition.meals").value(1))
                .andExpect(jsonPath("$.data.summary.nutrition.unknown_items").value(1))
                .andExpect(jsonPath("$.data.summary.nutrition.daily_average.kcal").value(org.hamcrest.Matchers.closeTo(284.7, 0.001)))
                .andExpect(jsonPath("$.data.summary.nutrition.daily_average.protein_g").value(org.hamcrest.Matchers.closeTo(15.7, 0.001)))
                .andExpect(jsonPath("$.data.summary.nutrition.daily_average.carb_g").value(org.hamcrest.Matchers.closeTo(29.4, 0.001)))
                .andExpect(jsonPath("$.data.summary.nutrition.daily_average.fat_g").value(org.hamcrest.Matchers.closeTo(11.3, 0.001)));
        mvc.perform(get(draftUrl).with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draft_version").value(1))
                .andExpect(jsonPath("$.data.assessment_revision").value(1))
                .andExpect(jsonPath("$.data.content.workout.days[0].exercises[0].exercise_id").value(1001))
                .andExpect(jsonPath("$.data.content.workout.days[1].is_rest_day").value(true))
                .andExpect(jsonPath("$.data.content.nutrition.days[0].meals[0].items[1].amount").value(100));
        // A stale draft_version never overwrites the stored draft.
        mvc.perform(put(draftUrl).with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(0, 1, WORKOUT_ONLY)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROGRAM_DRAFT_CONFLICT"))
                .andExpect(jsonPath("$.data.draft_version").value(1));
        mvc.perform(get(draftUrl).with(coach))
                .andExpect(jsonPath("$.data.draft_version").value(1))
                .andExpect(jsonPath("$.data.content.workout.days[0].title").value("Chest & back"));
        // A stale assessment pointer is rejected without touching the draft.
        mvc.perform(put(draftUrl).with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(1, 5, WORKOUT_ONLY)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ASSESSMENT_REVISION_MISMATCH"));
        // Unknown request fields are rejected.
        mvc.perform(put(draftUrl).with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"draft_version\":1,\"content\":{},\"extra\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.data.issues[0].path").value("extra"))
                .andExpect(jsonPath("$.data.issues[0].code").value("UNKNOWN_FIELD"));
        // Structural issues are path-addressed and no partial draft is written.
        String invalid = """
                { "workout": { "days": [ { "day_number": 1, "title": "D1", "exercises": [
                    { "position": 1, "exercise_id": 1001, "sets": 0, "reps_min": 10, "rpe": 10.5 } ] } ] } }
                """;
        mvc.perform(put(draftUrl).with(coach).contentType(MediaType.APPLICATION_JSON).content(body(1, 1, invalid)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.data.issues[?(@.path == 'workout.days[0].exercises[0].sets')].code", contains("OUT_OF_RANGE")))
                .andExpect(jsonPath("$.data.issues[?(@.path == 'workout.days[0].exercises[0].rpe')].code", contains("OUT_OF_RANGE")));
        // Inactive, foreign-coach and unknown catalogue references are rejected on their path.
        for (String kindJson : new String[]{
                "{\"exercise_id\":1002,\"sets\":3,\"reps_min\":10}",
                "{\"exercise_id\":1004,\"sets\":3,\"reps_min\":10}",
                "{\"exercise_id\":999999,\"sets\":3,\"reps_min\":10}"}) {
            String badRef = "{ \"workout\": { \"days\": [ { \"day_number\": 1, \"title\": \"D1\", \"exercises\": [ "
                    + kindJson + " ] } ] } }";
            mvc.perform(put(draftUrl).with(coach).contentType(MediaType.APPLICATION_JSON).content(body(1, 1, badRef)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.data.issues[?(@.path == 'workout.days[0].exercises[0].exercise_id')].code",
                            contains("CATALOG_ITEM_NOT_FOUND")));
        }
        // Request bodies above 256 KiB are refused before parsing.
        String huge = body(1, 1, "{}") + " ".repeat(262145);
        mvc.perform(put(draftUrl).with(coach).contentType(MediaType.APPLICATION_JSON).content(huge))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.code").value("PROGRAM_TOO_LARGE"));
        mvc.perform(get(draftUrl).with(coach))
                .andExpect(jsonPath("$.data.draft_version").value(1))
                .andExpect(jsonPath("$.data.content.workout.days[0].title").value("Chest & back"));
    }

    @Test
    void draftKindsMustBelongToThePurchasedSnapshot() throws Exception {
        var coach = user("1").roles("COACH");
        String draftUrl = COACH + "/21/program/draft";
        mvc.perform(get(draftUrl).with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allowed_kinds", contains("SUPPLEMENT")));
        mvc.perform(put(draftUrl).with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(0, null, WORKOUT_ONLY)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROGRAM_KIND_NOT_IN_PLAN"))
                .andExpect(jsonPath("$.data.kind").value("WORKOUT"));
        mvc.perform(get(draftUrl).with(coach)).andExpect(jsonPath("$.data.draft_version").value(0));
        String supplement = """
                { "supplement": { "items": [
                  { "position": 1, "supplement_id": 3001, "dose": 5, "unit": "GRAM",
                    "timing": "POST_WORKOUT", "frequency": "TRAINING_DAYS", "notes": "With water." } ] } }
                """;
        mvc.perform(put(draftUrl).with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(0, null, supplement)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draft_version").value(1))
                .andExpect(jsonPath("$.data.content.supplement.items[0].name").value("کراتین مونوهیدرات"))
                .andExpect(jsonPath("$.data.summary.supplement.count").value(1));
        // Another coach cannot read or write this subscription's draft.
        mvc.perform(get(draftUrl).with(user("3").roles("COACH"))).andExpect(status().isNotFound());
        mvc.perform(put(draftUrl).with(user("3").roles("COACH")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(1, null, supplement))).andExpect(status().isNotFound());
    }

    @Test
    void publishIsImmutableAndAdvancesTheUnifiedRevision() throws Exception {
        var coach = user("1").roles("COACH");
        String base = COACH + "/22/program";
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 1)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PROGRAM_DRAFT_NOT_FOUND"));
        // An empty draft is saved but cannot be published.
        mvc.perform(put(base + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(0, 1, "{}")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.draft_version").value(1));
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 1)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROGRAM_EMPTY"));
        // Rest days and meals without items are not publishable content either.
        String emptyContent = """
                { "workout": { "days": [ { "day_number": 1, "title": "Rest", "is_rest_day": true, "exercises": [] } ] },
                  "nutrition": { "days": [ { "day_number": 1, "title": "Day", "meals": [
                      { "meal_type": "LUNCH", "title": "Lunch", "items": [] } ] } ] } }
                """;
        mvc.perform(put(base + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(1, 1, emptyContent)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.draft_version").value(2));
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 2)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROGRAM_EMPTY"));
        mvc.perform(put(base + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(2, 1, WORKOUT_ONLY)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.draft_version").value(3));
        // A stale draft_version is refused.
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 2)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROGRAM_DRAFT_CHANGED"))
                .andExpect(jsonPath("$.data.draft_version").value(3));
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 3)))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.subscription_id").value(22))
                .andExpect(jsonPath("$.data.program_revision").value(1))
                .andExpect(jsonPath("$.data.source").value("DYNAMIC"))
                .andExpect(jsonPath("$.data.kinds", contains("WORKOUT")))
                .andExpect(jsonPath("$.data.assessment_revision").value(1));
        // The published revision is immutable even when the draft changes afterwards.
        mvc.perform(put(base + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(3, 1, DRAFT)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.draft_version").value(4));
        mvc.perform(get(base + "/revisions/1").with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.source").value("DYNAMIC"))
                .andExpect(jsonPath("$.data.draft_version").value(3))
                .andExpect(jsonPath("$.data.kinds", contains("WORKOUT")))
                .andExpect(jsonPath("$.data.content.kinds", contains("WORKOUT")))
                .andExpect(jsonPath("$.data.content.workout.days[0].exercises[0].exercise.name").value("Barbell Squat"))
                .andExpect(jsonPath("$.data.content.nutrition").doesNotExist());
        // A stale expected_revision is refused with the current revision.
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 4)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROGRAM_REVISION_CONFLICT"))
                .andExpect(jsonPath("$.data.program_revision").value(1))
                .andExpect(jsonPath("$.data.source").value("DYNAMIC"));
        // Publishing the newer draft creates revision 2 containing both kinds.
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(1, 4)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.program_revision").value(2))
                .andExpect(jsonPath("$.data.kinds", contains("WORKOUT", "NUTRITION")));
        mvc.perform(get(base + "/revisions").with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.current_revision").value(2))
                .andExpect(jsonPath("$.data.items", hasSize(2)))
                .andExpect(jsonPath("$.data.items[0].revision").value(2))
                .andExpect(jsonPath("$.data.items[0].kinds", contains("WORKOUT", "NUTRITION")))
                .andExpect(jsonPath("$.data.items[1].revision").value(1))
                .andExpect(jsonPath("$.data.items[1].kinds", contains("WORKOUT")));
        mvc.perform(get(base + "/revisions/99").with(coach)).andExpect(status().isNotFound());
        mvc.perform(get(base).with(coach))
                .andExpect(jsonPath("$.data.delivery.status").value("DELIVERED"))
                .andExpect(jsonPath("$.data.delivery.source").value("DYNAMIC"))
                .andExpect(jsonPath("$.data.delivery.program_revision").value(2))
                .andExpect(jsonPath("$.data.draft.has_unpublished_changes").value(false));
    }

    @Test
    void dynamicPublishAthleteReadAndFileCoexistenceShareOneRevisionCounter() throws Exception {
        var coach = user("1").roles("COACH");
        var athlete = user("2").roles("ATHLETE");
        String base = COACH + "/10/program";
        mvc.perform(put(base + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(0, 2, DRAFT)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.draft_version").value(1));
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 1)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.program_revision").value(1))
                .andExpect(jsonPath("$.data.kinds", contains("WORKOUT", "NUTRITION")))
                .andExpect(jsonPath("$.data.assessment_revision").value(2));
        mvc.perform(get(base).with(coach))
                .andExpect(jsonPath("$.data.delivery.status").value("DELIVERED"))
                .andExpect(jsonPath("$.data.delivery.source").value("DYNAMIC"))
                .andExpect(jsonPath("$.data.delivery.program_revision").value(1))
                .andExpect(jsonPath("$.data.delivery.services", hasSize(2)))
                .andExpect(jsonPath("$.data.delivery.services[0].service").value("NUTRITION"))
                .andExpect(jsonPath("$.data.delivery.services[0].source").value("DYNAMIC"))
                .andExpect(jsonPath("$.data.delivery.services[1].service").value("WORKOUT"))
                .andExpect(jsonPath("$.data.draft.has_unpublished_changes").value(false));
        mvc.perform(get(COACH).param("size", "100").with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[?(@.subscription_id == 10)].program_source", contains("DYNAMIC")))
                .andExpect(jsonPath("$.data.content[?(@.subscription_id == 10)].program_revision", contains(1)))
                .andExpect(jsonPath("$.data.content[?(@.subscription_id == 10)].delivery_status", contains("DELIVERED")))
                .andExpect(jsonPath("$.data.content[?(@.subscription_id == 10)].published_services",
                        contains(containsInAnyOrder("WORKOUT", "NUTRITION"))));
        // Athlete reads the latest structured snapshot, never a draft, with no-store.
        mvc.perform(get(MINE + "/10/program").with(athlete))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.data.subscription_id").value(10))
                .andExpect(jsonPath("$.data.program_revision").value(1))
                .andExpect(jsonPath("$.data.source").value("DYNAMIC"))
                .andExpect(jsonPath("$.data.kinds", contains("WORKOUT", "NUTRITION")))
                .andExpect(jsonPath("$.data.content.schema").value(1))
                .andExpect(jsonPath("$.data.content.workout.days[0].exercises[0].exercise.name").value("Barbell Squat"))
                .andExpect(jsonPath("$.data.content.nutrition.days[0].meals[0].items[0].kcal").value(155.0))
                .andExpect(jsonPath("$.data.content.nutrition.days[0].meals[0].totals.unknown_items").value(1))
                .andExpect(jsonPath("$.data.deliveries", hasSize(2)))
                .andExpect(jsonPath("$.data.deliveries[0].service").value("WORKOUT"))
                .andExpect(jsonPath("$.data.deliveries[0].source").value("DYNAMIC"))
                .andExpect(jsonPath("$.data.deliveries[0].content.days[0].title").value("Chest & back"))
                .andExpect(jsonPath("$.data.deliveries[1].service").value("NUTRITION"))
                .andExpect(jsonPath("$.data.deliveries[1].content.days[0].meals[0].items[0].food.name_fa").value("تخم‌مرغ"))
                .andExpect(jsonPath("$.data.draft").doesNotExist())
                .andExpect(jsonPath("$.data.draft_version").doesNotExist());
        // Another athlete, a coach calling the athlete route and an athlete calling coach routes.
        mvc.perform(get(MINE + "/10/program").with(user("3").roles("ATHLETE"))).andExpect(status().isNotFound());
        mvc.perform(get(MINE + "/10/program").with(coach)).andExpect(status().isForbidden());
        mvc.perform(get(base).with(athlete)).andExpect(status().isForbidden());
        mvc.perform(get(MINE + "/10/program")).andExpect(status().isUnauthorized());
        // The file download endpoint refuses a dynamic delivery instead of calling Storage.
        mvc.perform(get(MINE + "/10/program/download-url").with(athlete))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROGRAM_SOURCE_NOT_FILE"));
        mvc.perform(get(MINE + "/10/program/download-url").param("service", "WORKOUT").with(athlete))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROGRAM_SOURCE_NOT_FILE"));
        verifyNoInteractions(storage);

        // Saving another draft marks unpublished changes.
        mvc.perform(put(base + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(1, 2, WORKOUT_ONLY)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.draft_version").value(2));
        mvc.perform(get(base).with(coach)).andExpect(jsonPath("$.data.draft.has_unpublished_changes").value(true));

        // A file published afterwards continues the same revision counter (revision 2).
        UUID file = UUID.randomUUID();
        db.update("""
                insert into plan_file_assignments (file_id, subscription_id, upload_subscription_id, revision, assigned_at, service_code)
                values (?, 10, null, 2, now(), 'SUPPLEMENT')
                """, file);
        mvc.perform(get(base).with(coach))
                .andExpect(jsonPath("$.data.delivery.source").value("FILE"))
                .andExpect(jsonPath("$.data.delivery.program_revision").value(2))
                .andExpect(jsonPath("$.data.delivery.status").value("DELIVERED"));
        mvc.perform(get(MINE + "/10/program").with(athlete))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.program_revision").value(2))
                .andExpect(jsonPath("$.data.source").value("FILE"))
                .andExpect(jsonPath("$.data.content").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.kinds", hasSize(0)))
                .andExpect(jsonPath("$.data.deliveries", hasSize(3)))
                .andExpect(jsonPath("$.data.deliveries[0].service").value("WORKOUT"))
                .andExpect(jsonPath("$.data.deliveries[0].source").value("DYNAMIC"))
                .andExpect(jsonPath("$.data.deliveries[0].program_revision").value(1))
                .andExpect(jsonPath("$.data.deliveries[1].service").value("NUTRITION"))
                .andExpect(jsonPath("$.data.deliveries[1].source").value("DYNAMIC"))
                .andExpect(jsonPath("$.data.deliveries[2].service").value("SUPPLEMENT"))
                .andExpect(jsonPath("$.data.deliveries[2].source").value("FILE"))
                .andExpect(jsonPath("$.data.deliveries[2].content").value(org.hamcrest.Matchers.nullValue()));
        // Revision history is the union of both sources, newest first.
        mvc.perform(get(base + "/revisions").with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.current_revision").value(2))
                .andExpect(jsonPath("$.data.items[0].revision").value(2))
                .andExpect(jsonPath("$.data.items[0].source").value("FILE"))
                .andExpect(jsonPath("$.data.items[0].kinds", contains("SUPPLEMENT")))
                .andExpect(jsonPath("$.data.items[0].file_id").value(file.toString()))
                .andExpect(jsonPath("$.data.items[0].files[0].file_id").value(file.toString()))
                .andExpect(jsonPath("$.data.items[1].revision").value(1))
                .andExpect(jsonPath("$.data.items[1].source").value("DYNAMIC"));
        mvc.perform(get(base + "/revisions/2").with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.source").value("FILE"))
                .andExpect(jsonPath("$.data.files[0].service").value("SUPPLEMENT"))
                .andExpect(jsonPath("$.data.files[0].file_id").value(file.toString()))
                .andExpect(jsonPath("$.data.content").value(org.hamcrest.Matchers.nullValue()));
        // The earlier dynamic revision stays readable unchanged.
        mvc.perform(get(base + "/revisions/1").with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.source").value("DYNAMIC"))
                .andExpect(jsonPath("$.data.content.workout.days[0].title").value("Chest & back"));
        // File download works for the file service and refuses the dynamic one.
        when(storage.metadata(file)).thenReturn(FileMetadata.newBuilder()
                .setFileId(file.toString()).setOwnerUserId(1).setPurpose(FilePurpose.ATHLETE_PROGRAM)
                .setStatus(FileStatus.FILE_STATUS_ACTIVE).setVisibility(FileVisibility.FILE_VISIBILITY_PRIVATE)
                .setCreatedAt(Instant.now().toString()).setSizeBytes(10)
                .setOriginalFilename("supplement.txt").setContentType("text/plain").build());
        when(storage.privateDownloadUrl(eq(file), any())).thenReturn(
                new StorageClient.TemporaryLink("https://example.test/supplement", Instant.now().plusSeconds(300).toString()));
        mvc.perform(get(MINE + "/10/program/download-url").param("service", "SUPPLEMENT").with(athlete))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.service").value("SUPPLEMENT"))
                .andExpect(jsonPath("$.data.program_revision").value(2))
                .andExpect(jsonPath("$.data.url").value("https://example.test/supplement"));
        mvc.perform(get(MINE + "/10/program/download-url").with(athlete))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.service").value("SUPPLEMENT"));
        mvc.perform(get(MINE + "/10/program/download-url").param("service", "WORKOUT").with(athlete))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROGRAM_SOURCE_NOT_FILE"));
    }

    @Test
    void cancelledSubscriptionRejectsWritesAndReads() throws Exception {
        mvc.perform(put(COACH + "/24/program/draft").with(user("1").roles("COACH"))
                        .contentType(MediaType.APPLICATION_JSON).content(body(0, 1, WORKOUT_ONLY)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SUBSCRIPTION_NOT_ACTIVE"));
        mvc.perform(post(COACH + "/24/program/publish").with(user("1").roles("COACH"))
                        .contentType(MediaType.APPLICATION_JSON).content(publishBody(0, 1)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SUBSCRIPTION_NOT_ACTIVE"));
        mvc.perform(get(MINE + "/24/program").with(user("2").roles("ATHLETE")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SUBSCRIPTION_NOT_ACTIVE"));
        mvc.perform(get(MINE + "/25/program").with(user("2").roles("ATHLETE")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PROGRAM_NOT_ASSIGNED"));
    }

    @Test
    void athleteCannotReadAnotherAthletesProgram() throws Exception {
        var coach = user("1").roles("COACH");
        mvc.perform(put(COACH + "/26/program/draft").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(0, 1, WORKOUT_ONLY)))
                .andExpect(status().isOk());
        mvc.perform(post(COACH + "/26/program/publish").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(publishBody(0, 1)))
                .andExpect(status().isCreated());
        mvc.perform(get(MINE + "/26/program").with(user("2").roles("ATHLETE")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.source").value("DYNAMIC"));
        mvc.perform(get(MINE + "/26/program").with(user("3").roles("ATHLETE")))
                .andExpect(status().isNotFound());
        mvc.perform(get(COACH + "/26/program/draft").with(user("3").roles("COACH")))
                .andExpect(status().isNotFound());
        mvc.perform(get(COACH + "/26/program/revisions").with(user("3").roles("COACH")))
                .andExpect(status().isNotFound());
        mvc.perform(get(COACH + "/26/program/revisions/1").with(user("3").roles("COACH")))
                .andExpect(status().isNotFound());
    }

    @Test
    void catalogueIsGlobalPlusOwnActiveRowsWithFiltersAndPagination() throws Exception {
        var coach = user("1").roles("COACH");
        mvc.perform(get(CATALOG + "/exercises").param("size", "100").with(coach))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.data.totalElements").value(2))
                .andExpect(jsonPath("$.data.content[*].id", containsInAnyOrder(1001, 1003)))
                .andExpect(jsonPath("$.data.content[?(@.id == 1001)].owner").value("GLOBAL"))
                .andExpect(jsonPath("$.data.content[?(@.id == 1003)].owner").value("OWN"));
        mvc.perform(get(CATALOG + "/exercises").param("q", "squat").with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[*].id", contains(1001)));
        mvc.perform(get(CATALOG + "/exercises").param("category", "STRENGTH").param("equipment_level", "GYM").with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[*].id", contains(1001)));
        mvc.perform(get(CATALOG + "/exercises").param("category", "CARDIO").with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(0));
        mvc.perform(get(CATALOG + "/exercises").param("page", "0").param("size", "1").with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content", hasSize(1)))
                .andExpect(jsonPath("$.data.totalElements").value(2))
                .andExpect(jsonPath("$.data.totalPages").value(2));
        mvc.perform(get(CATALOG + "/foods").param("category", "PROTEIN").with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[*].id", containsInAnyOrder(2001)))
                .andExpect(jsonPath("$.data.content[0].serving_grams").value(50))
                .andExpect(jsonPath("$.data.content[0].kcal").value(77.5));
        mvc.perform(get(CATALOG + "/foods").param("q", "پنیر").with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[*].id", contains(2003)));
        mvc.perform(get(CATALOG + "/supplements").with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[*].id", contains(3001)))
                .andExpect(jsonPath("$.data.content[0].default_unit").value("GRAM"));
        mvc.perform(get(CATALOG + "/foods").param("category", "PIZZA").with(coach))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.data.issues[0].path").value("category"))
                .andExpect(jsonPath("$.data.issues[0].code").value("UNKNOWN_VALUE"));
        mvc.perform(get(CATALOG + "/exercises").param("equipment_level", "SPACESHIP").with(coach))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.issues[0].path").value("equipment_level"));
        mvc.perform(get(CATALOG + "/exercises").param("page", "-1").param("size", "500").with(coach))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.data.issues", hasSize(2)))
                .andExpect(jsonPath("$.data.issues[0].path").value("page"))
                .andExpect(jsonPath("$.data.issues[0].code").value("OUT_OF_RANGE"))
                .andExpect(jsonPath("$.data.issues[1].path").value("size"))
                .andExpect(jsonPath("$.data.issues[1].code").value("OUT_OF_RANGE"));
        mvc.perform(get(CATALOG + "/foods").param("q", "x".repeat(121)).with(coach))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.issues[0].path").value("q"))
                .andExpect(jsonPath("$.data.issues[0].code").value("TOO_LONG"));
        mvc.perform(get(CATALOG + "/exercises").with(user("2").roles("ATHLETE"))).andExpect(status().isForbidden());
        mvc.perform(get(CATALOG + "/exercises")).andExpect(status().isUnauthorized());
        // A coach-owned row is visible to its owner only.
        mvc.perform(get(CATALOG + "/supplements").with(user("3").roles("COACH")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].id").value(3001));
    }

    private static final String PERSONAL_EXERCISE = """
            {"name":"Personal move","name_fa":"حرکت اختصاصی","category":"CORE","description":"Original"}
            """;
    private static final String PERSONAL_FOOD = """
            {"name_fa":"Personal food","category":"OTHER","serving_label":"100 g","serving_grams":100,
             "kcal":120.5,"protein_g":4,"carb_g":20,"fat_g":2.7,"fiber_g":1}
            """;
    private static final String PERSONAL_SUPPLEMENT = """
            {"name_fa":"Personal supplement","category":"OTHER","default_unit":"CAPSULE","default_note":"Original"}
            """;

    private long createPersonal(String type, String request, String coachId) throws Exception {
        var result = mvc.perform(post(CATALOG + "/" + type).with(user(coachId).roles("COACH"))
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.data.owner").value("OWN"))
                .andExpect(jsonPath("$.data.scope").value("COACH"))
                .andReturn();
        return catalogJson.readTree(result.getResponse().getContentAsString()).path("data").path("id").longValue();
    }

    @Test
    void personalCatalogueLifecycleIsOwnerScopedAndSoftDeletedForAllKinds() throws Exception {
        record Example(String path, String table, String request, String nameField, String name,
                       String patchBody, String changedField, Object changedValue, long globalId) {}
        var examples = List.of(
                new Example("exercises", "exercise_catalog", PERSONAL_EXERCISE, "name", "Personal move",
                        "{\"description\":null}", "description", null, 1001),
                new Example("foods", "food_catalog", PERSONAL_FOOD, "name_fa", "Personal food",
                        "{\"kcal\":130.5,\"fiber_g\":null}", "kcal", 130.5, 2001),
                new Example("supplements", "supplement_catalog", PERSONAL_SUPPLEMENT, "name_fa", "Personal supplement",
                        "{\"default_note\":null}", "default_note", null, 3001));
        var coach = user("1").roles("COACH");
        var foreign = user("3").roles("COACH");

        for (var ex : examples) {
            String url = CATALOG + "/" + ex.path();
            long id = createPersonal(ex.path(), ex.request(), "1");
            long otherId = createPersonal(ex.path(), ex.request(), "3"); // same name, different coach
            String own = url + "/" + id;
            assertThat(db.queryForObject("select coach_id from " + ex.table() + " where id=?", Long.class, id)).isEqualTo(1L);
            mvc.perform(get(url).param("q", ex.name()).with(coach))
                    .andExpect(jsonPath("$.data.content[*].id", contains((int) id)));
            mvc.perform(get(url).param("q", ex.name()).with(foreign))
                    .andExpect(jsonPath("$.data.content[*].id", contains((int) otherId)));
            // Duplicate active name, including case variants, is a conflict rather than a server error.
            mvc.perform(post(url).with(coach).contentType(MediaType.APPLICATION_JSON)
                            .content(ex.request().replace(ex.name(), ex.name().toUpperCase(java.util.Locale.ROOT))))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CATALOG_NAME_CONFLICT"));
            long another = createPersonal(ex.path(), ex.request().replace(ex.name(), ex.name() + " second"), "1");
            mvc.perform(patch(url + "/" + another).with(coach).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"" + ex.nameField() + "\":\"" + ex.name() + "\"}"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CATALOG_NAME_CONFLICT"));
            mvc.perform(delete(url + "/" + another).with(coach)).andExpect(status().isOk());

            for (long inaccessible : List.of(ex.globalId(), otherId, 999999L)) {
                mvc.perform(patch(url + "/" + inaccessible).with(coach).contentType(MediaType.APPLICATION_JSON).content(ex.patchBody()))
                        .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
                mvc.perform(delete(url + "/" + inaccessible).with(coach)).andExpect(status().isNotFound());
            }
            var changed = mvc.perform(patch(own).with(coach).contentType(MediaType.APPLICATION_JSON).content(ex.patchBody()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data." + ex.nameField()).value(ex.name()))
                    .andExpect(jsonPath("$.data.id").value(id))
                    .andExpect(jsonPath("$.data.owner").value("OWN"));
            if (ex.changedValue() == null) changed.andExpect(jsonPath("$.data." + ex.changedField()).value(org.hamcrest.Matchers.nullValue()));
            else changed.andExpect(jsonPath("$.data." + ex.changedField()).value(ex.changedValue()));
            mvc.perform(delete(own).with(coach)).andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", containsString("no-store")))
                    .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
            assertThat(db.queryForObject("select is_active from " + ex.table() + " where id=?", Boolean.class, id)).isFalse();
            mvc.perform(get(url).param("q", ex.name()).with(coach))
                    .andExpect(jsonPath("$.data.totalElements").value(0));
            mvc.perform(patch(own).with(coach).contentType(MediaType.APPLICATION_JSON).content(ex.patchBody()))
                    .andExpect(status().isNotFound());
            mvc.perform(delete(own).with(coach)).andExpect(status().isNotFound());
            long recreated = createPersonal(ex.path(), ex.request(), "1");
            assertThat(recreated).isNotEqualTo(id);
            assertThat(db.queryForObject("select is_active from " + ex.table() + " where id=?", Boolean.class, id)).isFalse();
            assertThat(db.queryForObject("select is_active from " + ex.table() + " where id=?", Boolean.class, otherId)).isTrue();
            assertThat(db.queryForObject("select is_active from " + ex.table() + " where id=?", Boolean.class, ex.globalId())).isTrue();
            mvc.perform(delete(url + "/" + recreated).with(coach)).andExpect(status().isOk());
            mvc.perform(delete(url + "/" + otherId).with(foreign)).andExpect(status().isOk());
        }
    }

    @Test
    void personalCatalogueRejectsUnauthorizedAndInvalidWrites() throws Exception {
        var coach = user("1").roles("COACH");
        for (String type : List.of("exercises", "foods", "supplements")) {
            String url = CATALOG + "/" + type;
            mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isUnauthorized());
            mvc.perform(patch(url + "/1").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isUnauthorized());
            mvc.perform(delete(url + "/1")).andExpect(status().isUnauthorized());
            for (String role : List.of("ATHLETE", "ADMIN")) {
                var denied = user("2").roles(role);
                mvc.perform(post(url).with(denied).contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
                mvc.perform(patch(url + "/1").with(denied).contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
                mvc.perform(delete(url + "/1").with(denied)).andExpect(status().isForbidden());
            }
            for (String body : List.of("{}", "[]", "null", "{", "{} {}", "{\"scope\":\"GLOBAL\"}", "{\"coach_id\":3}",
                    "{\"is_active\":true}", "{\"owner\":\"OWN\"}", "{\"id\":1}", "{\"name_fa\":\"a\",\"name_fa\":\"b\"}")) {
                mvc.perform(post(url).with(coach).contentType(MediaType.APPLICATION_JSON).content(body))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
                mvc.perform(patch(url + "/1").with(coach).contentType(MediaType.APPLICATION_JSON).content(body))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
            }
            mvc.perform(delete(url + "/0").with(coach)).andExpect(status().isBadRequest());
        }
        for (String body : List.of(
                "{\"name\":\" \",\"category\":\"CORE\"}",
                "{\"name\":12,\"category\":\"CORE\"}",
                "{\"name\":\"abc\",\"category\":\"INVALID\"}",
                "{\"name\":\"abc\",\"category\":\"CORE\",\"equipment_level\":null}",
                "{\"name\":\"" + "x".repeat(121) + "\",\"category\":\"CORE\"}",
                "{\"name\":\"" + "x".repeat(8200) + "\",\"category\":\"CORE\"}")) {
            mvc.perform(post(CATALOG + "/exercises").with(coach).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
        for (String body : List.of(
                PERSONAL_FOOD.replace("120.5", "-1"),
                PERSONAL_FOOD.replace("120.5", "120.51"),
                PERSONAL_FOOD.replace("120.5", "1000000"),
                PERSONAL_FOOD.replace("120.5", "\"120.5\""),
                PERSONAL_FOOD.replace("\"serving_grams\":100", "\"serving_grams\":0"),
                PERSONAL_FOOD.replace("\"protein_g\":4", "\"protein_g\":null"))) {
            mvc.perform(post(CATALOG + "/foods").with(coach).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post(CATALOG + "/supplements").with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(PERSONAL_SUPPLEMENT.replace("CAPSULE", "INVALID")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void publishedProgramKeepsAllPersonalItemsAndMacrosAfterCatalogueChanges() throws Exception {
        var coach = user("1").roles("COACH");
        var athlete = user("2").roles("ATHLETE");
        db.execute("""
                insert into plan_subscriptions (id,coach_id,plan_id,athlete_id,order_id,status,starts_at,ends_at,created_at)
                values (31,1,3,2,211,'ACTIVE',dateadd('HOUR',-1,now()),dateadd('DAY',1,now()),now());
                insert into plan_purchases values (2110,1,2,3,31,211);
                insert into plan_purchase_assessment_scopes values (2110,1,'["WORKOUT","NUTRITION","SUPPLEMENT"]',null);
                insert into subscription_assessments (subscription_id, submitted_at, revision) values (31,now(),1);
                """);
        long exercise = createPersonal("exercises", PERSONAL_EXERCISE, "1");
        long food = createPersonal("foods", PERSONAL_FOOD, "1");
        long supplement = createPersonal("supplements", PERSONAL_SUPPLEMENT, "1");
        String draft = ALL_KINDS.replace("\"exercise_id\": 1001", "\"exercise_id\": " + exercise)
                .replace("\"food_id\": 2001", "\"food_id\": " + food)
                .replace("\"supplement_id\": 3001", "\"supplement_id\": " + supplement);
        String base = COACH + "/31/program";
        String athleteUrl = MINE + "/31/program";
        mvc.perform(put(base + "/draft").with(coach).contentType(MediaType.APPLICATION_JSON).content(body(0, 1, draft)))
                .andExpect(status().isOk());
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON).content(publishBody(0, 1)))
                .andExpect(status().isCreated());
        var before = mvc.perform(get(athleteUrl).with(athlete))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content.workout.days[0].exercises[0].exercise.id").value(exercise))
                .andExpect(jsonPath("$.data.content.workout.days[0].exercises[0].exercise.name").value("Personal move"))
                .andExpect(jsonPath("$.data.content.nutrition.days[0].meals[0].items[0].food.id").value(food))
                .andExpect(jsonPath("$.data.content.nutrition.days[0].meals[0].items[0].kcal").value(241.0))
                .andExpect(jsonPath("$.data.content.supplement.items[0].supplement.id").value(supplement))
                .andReturn();

        for (var entry : java.util.Map.of("exercises", exercise, "foods", food, "supplements", supplement).entrySet()) {
            String item = CATALOG + "/" + entry.getKey() + "/" + entry.getValue();
            String change = switch (entry.getKey()) {
                case "exercises" -> "{\"name\":\"Renamed move\"}";
                case "foods" -> "{\"name_fa\":\"Renamed food\",\"kcal\":999}";
                default -> "{\"name_fa\":\"Renamed supplement\"}";
            };
            mvc.perform(patch(item).with(coach).contentType(MediaType.APPLICATION_JSON).content(change)).andExpect(status().isOk());
            mvc.perform(delete(item).with(coach)).andExpect(status().isOk());
        }
        var after = mvc.perform(get(athleteUrl).with(athlete)).andExpect(status().isOk()).andReturn();
        assertThat(catalogJson.readTree(after.getResponse().getContentAsString()).get("data"))
                .isEqualTo(catalogJson.readTree(before.getResponse().getContentAsString()).get("data"));
        mvc.perform(get(base + "/draft").with(coach)).andExpect(status().isOk()); // draft references remain stored
        mvc.perform(post(base + "/publish").with(coach).contentType(MediaType.APPLICATION_JSON).content(publishBody(1, 1)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.issues[*].code", org.hamcrest.Matchers.hasItem("CATALOG_ITEM_NOT_FOUND")));
    }

    @Test
    void validationIssuesDoNotEchoSubmittedValues() throws Exception {
        var coach = user("1").roles("COACH");
        String url = COACH + "/20/program/draft";
        MvcResult result = mvc.perform(put(url).with(coach).contentType(MediaType.APPLICATION_JSON)
                        .content(body(0, 1, """
                                { "supplement": { "items": [] } }
                                """)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROGRAM_KIND_NOT_IN_PLAN"))
                .andReturn();
        org.assertj.core.api.Assertions.assertThat(result.getResponse().getContentAsString()).doesNotContain("WORKOUT");
    }
}
