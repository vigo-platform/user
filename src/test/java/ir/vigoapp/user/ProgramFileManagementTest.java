package ir.vigoapp.user;

import ir.vigoapp.contracts.storage.v1.FileMetadata;
import ir.vigoapp.contracts.storage.v1.FilePurpose;
import ir.vigoapp.contracts.storage.v1.FileStatus;
import ir.vigoapp.contracts.storage.v1.FileVisibility;
import ir.vigoapp.contracts.storage.v1.UploadMetadata;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.entity.UserAccount;
import ir.vigoapp.user.entity.plan.CoachPlan;
import ir.vigoapp.user.repository.CoachPlanRepository;
import ir.vigoapp.user.service.storage.ProgramFileStorageEvidence;
import ir.vigoapp.user.grpc.GrpcServerLifecycle;
import ir.vigoapp.user.repository.UserRepository;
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

import java.time.Instant;
import java.util.Optional;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:programs;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=none",
        "spring.kafka.bootstrap-servers=localhost:9092", "app.outbox.enabled=false",
        "app.assessment.enabled=true", "app.subscription-program-upload.enabled=true",
        "app.notification.in-app.enabled=true", "app.notification.signing-key=01020304"})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class ProgramFileManagementTest {
    private static final String ROOT = "/api/v1/coaches/me/subscriptions";
    private static final String FILES = ROOT + "/10/program-files";
    private static final String MINE = "/api/v1/users/me/subscriptions";
    private static final UUID CURRENT = UUID.randomUUID();
    private static final UUID OLD = UUID.randomUUID();

    @MockitoBean GrpcServerLifecycle grpc;
    @MockitoBean JwtDecoder decoder;
    @MockitoBean StorageClient storage;
    @MockitoBean UserRepository users;
    @MockitoBean ir.vigoapp.user.repository.plan.CoachPlanSelectionRepository selections;
    @MockitoBean ir.vigoapp.user.repository.CoachRepository coaches;
    @MockitoBean ir.vigoapp.user.repository.CoachPlanIncludeRepository includes;
    @MockitoBean ir.vigoapp.user.repository.PlanPurchaseRepository scopes;
    @MockitoBean CoachPlanRepository plans;
    @MockitoBean ProgramFileStorageEvidence evidence;
    @jakarta.persistence.PersistenceContext jakarta.persistence.EntityManager entityManager;
    @Autowired MockMvc mvc;
    @Autowired ir.vigoapp.user.service.plan.dynamic.DynamicProgramService dynamicPrograms;
    @Autowired ir.vigoapp.user.repository.PlanSubscriptionRepository subscriptions;
    @Autowired JdbcTemplate db;

    @Test
    void brunoRequestsMatchEnabledMvcRoutes(
            @Autowired @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping")
            org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping mappings) throws Exception {
        BrunoCoverage.verify(mappings);
    }

    @BeforeAll
    void schema() throws Exception {
        // Exercise the real read views without a network listener. PostgreSQL triggers and
        // ON CONFLICT writes are covered separately by SubscriptionProgramIT.
        ProgramSchema.create(db);
        db.execute("""
                insert into users values (2,'Athlete');
                insert into coach_athletes (id,coach_id,user_id) values (55,1,2);
                insert into coach_plans values (3,'Workout',false,random_uuid());
                insert into plan_subscriptions (id,coach_id,plan_id,athlete_id,order_id,status,starts_at,ends_at,created_at)
                  values (10,1,3,2,100,'ACTIVE',now(),dateadd(day,1,now()),now()),
                         (11,1,3,2,101,'ACTIVE',now(),dateadd(day,1,now()),now()),
                         (12,1,3,2,null,'ACTIVE',now(),dateadd(day,1,now()),now()),
                         (13,1,3,2,102,'ACTIVE',now(),dateadd(day,1,now()),now());
                insert into plan_purchases values (1000,1,2,3,10,100),(1001,1,2,3,11,101);
                insert into plan_purchase_assessment_scopes (purchase_id,form_version,services) values (1000,1,'["WORKOUT"]'),(1001,1,'["WORKOUT"]');
                insert into subscription_assessments (subscription_id, submitted_at) values (10,now()),(11,null);
                """);
        db.update("insert into plan_file_assignments (file_id,subscription_id,upload_subscription_id,revision,assigned_at,service_code) values (?,10,null,1,now(),'WORKOUT'), (?,10,10,2,now(),'WORKOUT')", OLD, CURRENT);
        upload(CURRENT, "READY");
    }

    private void upload(UUID file, String state) {
        db.update("insert into subscription_program_uploads values (?,1,10,?,now(),100,'week.pdf','application/pdf',random_uuid(),null)",
                file, state);
    }

    private UUID draft(String state) {
        UUID file = UUID.randomUUID();
        upload(file, state);
        db.update("insert into plan_file_assignments (file_id,subscription_id,upload_subscription_id,revision,assigned_at) values (?,null,10,null,null)", file);
        return file;
    }

    @Test
    void bothDashboardsUseTheLatestRevisionAndTheExactPurchase() throws Exception {
        mvc.perform(get(ROOT).param("rosterAthleteId","55").param("delivered","true").with(user("1").roles("COACH")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].roster_athlete_id").value(55))
                .andExpect(jsonPath("$.data.content[0].program_revision").value(2))
                .andExpect(jsonPath("$.data.content[0].can_send_program").value(true))
                .andExpect(jsonPath("$.data.content[0].assessment_status").value("SUBMITTED"));
        mvc.perform(get(ROOT).param("delivered","false").with(user("1").roles("COACH")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(3))
                .andExpect(jsonPath("$.data.content[*].assessment_status", org.hamcrest.Matchers.containsInAnyOrder(
                        "REQUIRED","SCOPE_UNAVAILABLE","NOT_REQUIRED")));
        mvc.perform(get(MINE).with(user("2").roles("ATHLETE"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[3].sharedFileAvailable").value(true))
                .andExpect(jsonPath("$.data.content[3].programRevision").value(2))
                .andExpect(jsonPath("$.data.content[3].deliveryStatus").value("DELIVERED"))
                .andExpect(jsonPath("$.data.content[3].file_id").doesNotExist());
        mvc.perform(get(ROOT).param("rosterAthleteId","2").with(user("1").roles("COACH")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(0));
    }

    @Test
    void assessmentIsRequiredBeforeReadingBytesOrPublishingEvenWithAKnownUuid() throws Exception {
        for (int id : new int[]{11,13}) {
            String error = id == 11 ? "ASSESSMENT_REQUIRED" : "ASSESSMENT_SCOPE_UNAVAILABLE";
            mvc.perform(post(ROOT + "/" + id + "/program-files").with(user("1").roles("COACH")))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(error));
            mvc.perform(put(ROOT + "/" + id + "/program").with(user("1").roles("COACH"))
                    .contentType("application/json").content("{\"file_id\":\"" + CURRENT + "\",\"expected_revision\":0}"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(error));
        }
        verifyNoInteractions(storage);
    }

    @Test
    void onlyOwnerSeesTheCatalogAndOnlyPublishedVersionsSurviveDeletion() throws Exception {
        UUID draft = draft("READY");
        UUID hidden = draft("QUARANTINED");
        mvc.perform(get(FILES).with(user("2").roles("ATHLETE"))).andExpect(status().isForbidden());
        mvc.perform(get(FILES).with(user("3").roles("COACH"))).andExpect(status().isNotFound());
        mvc.perform(get(FILES).with(user("1").roles("COACH"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[*].file_status", org.hamcrest.Matchers.containsInAnyOrder(
                        "DRAFT","CURRENT","SUPERSEDED")))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(hidden.toString()))));
        mvc.perform(delete(FILES + "/" + CURRENT).with(user("1").roles("COACH"))).andExpect(status().isConflict());
        mvc.perform(delete(FILES + "/" + draft).with(user("3").roles("COACH"))).andExpect(status().isNotFound());
        verifyNoInteractions(storage);
        for (int i=0; i<2; i++) {
            mvc.perform(delete(FILES + "/" + draft).with(user("1").roles("COACH"))).andExpect(status().isOk());
        }
        verify(storage, times(1)).deleteProgram(draft, 1);
    }

    @Test
    void uploadedDraftIsPrivateUntilPublishedAndARepeatDoesNotCreateAnotherRevision() throws Exception {
        long before = db.queryForObject("select count(*) from outbox", Long.class);
        var owner = new UserAccount();
        owner.setRole(Role.COACH);
        when(users.lock(1L)).thenReturn(Optional.of(owner));
        UUID fileId = UUID.randomUUID();
        byte[] content = "Training".getBytes(UTF_8);
        var file = FileMetadata.newBuilder().setFileId(fileId.toString()).setOwnerUserId(1)
                .setPurpose(FilePurpose.ATHLETE_PROGRAM).setStatus(FileStatus.FILE_STATUS_ACTIVE)
                .setVisibility(FileVisibility.FILE_VISIBILITY_PRIVATE).setCreatedAt(Instant.now().toString())
                .setSizeBytes(content.length).setContentType("text/plain").setOriginalFilename("plan.txt")
                .setChecksumSha256(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content))).build();
        when(storage.upload(any(UploadMetadata.class), any(), eq((long) content.length))).thenReturn(file);
        when(storage.metadata(fileId)).thenReturn(file);
        String upload = ROOT + "/12/program-files";
        String multipart = "--sample\r\nContent-Disposition: form-data; name=\"file\"; filename=\"plan.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\nTraining\r\n--sample--\r\n";
        mvc.perform(post(upload).contentType("multipart/form-data; boundary=sample").content(multipart)
                        .with(user("1").roles("COACH")))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.file_id").value(fileId.toString()));
        mvc.perform(get(upload).with(user("1").roles("COACH")))
                .andExpect(jsonPath("$.data.content[0].file_status").value("DRAFT"));
        mvc.perform(get(MINE + "/12/program/download-url").with(user("2").roles("ATHLETE")))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("PROGRAM_NOT_ASSIGNED"));
        String body = "{\"file_id\":\"" + fileId + "\",\"expected_revision\":0}";
        for (int i=0; i<2; i++) {
            mvc.perform(put(ROOT + "/12/program").with(user("1").roles("COACH"))
                            .contentType("application/json").content(body))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.program_revision").value(1));
        }
        mvc.perform(get(upload).with(user("1").roles("COACH")))
                .andExpect(jsonPath("$.data.content[0].file_status").value("CURRENT"));
        mvc.perform(put(ROOT + "/12/program").with(user("1").roles("COACH"))
                        .contentType("application/json").content(body.replace(fileId.toString(), OLD.toString())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROGRAM_REVISION_CONFLICT"));
        org.assertj.core.api.Assertions.assertThat(db.queryForObject("select count(*) from outbox", Long.class)).isEqualTo(before + 1);
        var event = tools.jackson.databind.json.JsonMapper.builder().build().readTree(
                db.queryForObject("select payload from outbox order by id desc limit 1", String.class));
        org.assertj.core.api.Assertions.assertThat(event.at("/data/template_parameters/title").asString()).isEqualTo("انتشار برنامه جدید");
        org.assertj.core.api.Assertions.assertThat(event.at("/data/deliveries/0/recipient/user_id").asString()).isEqualTo("2");
        db.update("delete from plan_file_assignments where file_id=?",fileId);
        db.update("delete from subscription_program_uploads where file_id=?",fileId);
    }

    @Test
    void sharedUploadAttachesImmediatelyAndStaleDetachDoesNotRemoveIt() throws Exception {
        String path = "/api/v1/coaches/plans/3/file";
        CoachPlan plan = new CoachPlan() {};
        plan.setId(3L);
        org.springframework.test.util.ReflectionTestUtils.setField(plan, "coachId", 1L);
        when(plans.findByCoachIdAndId(1,3)).thenReturn(Optional.of(plan));
        when(plans.lock(3L)).thenReturn(Optional.of(plan));
        UUID id = UUID.randomUUID();
        byte[] content = "Guide".getBytes(UTF_8);
        var file = FileMetadata.newBuilder().setFileId(id.toString()).setOwnerUserId(1)
                .setPurpose(FilePurpose.INTERNAL_DOCUMENT).setStatus(FileStatus.FILE_STATUS_ACTIVE)
                .setVisibility(FileVisibility.FILE_VISIBILITY_PRIVATE).setSizeBytes(content.length)
                .setChecksumSha256(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content))).build();
        when(storage.upload(argThat((UploadMetadata m) -> m.getPurpose() == FilePurpose.INTERNAL_DOCUMENT
                && m.getOwnerUserId() == 1 && m.getVisibility() == FileVisibility.FILE_VISIBILITY_PRIVATE),
                any(), eq((long) content.length))).thenReturn(file);
        when(storage.metadata(id)).thenReturn(file);
        String body = "--sample\r\nContent-Disposition: form-data; name=\"file\"; filename=\"guide.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\nGuide\r\n--sample--\r\n";
        mvc.perform(post(path).with(user("2").roles("ATHLETE"))).andExpect(status().isForbidden());
        mvc.perform(post(path).with(user("3").roles("COACH"))).andExpect(status().isNotFound());
        mvc.perform(put(path).contentType("text/plain").content("bad").with(user("1").roles("COACH")))
                .andExpect(status().isUnsupportedMediaType()).andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"));
        verifyNoInteractions(storage);
        mvc.perform(post(path).contentType("multipart/form-data; boundary=sample").content(body)
                        .with(user("1").roles("COACH")))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.file_id").value(id.toString()));
        mvc.perform(delete(path).param("file_id",OLD.toString()).with(user("1").roles("COACH")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PLAN_FILE_CHANGED"));
        org.junit.jupiter.api.Assertions.assertEquals(id, plan.getFileId());
        mvc.perform(delete(path).param("file_id",id.toString()).with(user("1").roles("COACH")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PLAN_FILE_IN_USE"));
        org.junit.jupiter.api.Assertions.assertEquals(id, plan.getFileId());
        verify(storage, never()).deleteProgram(any(), anyLong());
    }

    @Test
    void uncertainDeleteCannotBePreviewedAndCanBeRetried() throws Exception {
        UUID draft = draft("READY");
        doThrow(new StorageClient.StorageUnavailableException("STORAGE_UNAVAILABLE","Unavailable",503))
                .doNothing().when(storage).deleteProgram(draft, 1);
        mvc.perform(delete(FILES + "/" + draft).with(user("1").roles("COACH")))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("STORAGE_UNAVAILABLE"));
        mvc.perform(get(FILES + "/" + draft + "/download-url").with(user("1").roles("COACH")))
                .andExpect(status().isNotFound());
        mvc.perform(delete(FILES + "/" + draft).with(user("1").roles("COACH"))).andExpect(status().isOk());
        verify(storage, times(2)).deleteProgram(draft, 1);
    }

    @Test
    void coachCanPreviewButAthleteReceivesOnlyLatestRevision() throws Exception {
        for (UUID id : new UUID[]{OLD,CURRENT}) {
            when(storage.metadata(id)).thenReturn(FileMetadata.newBuilder().setFileId(id.toString()).setOwnerUserId(1)
                    .setPurpose(FilePurpose.ATHLETE_PROGRAM).setStatus(FileStatus.FILE_STATUS_ACTIVE)
                    .setVisibility(FileVisibility.FILE_VISIBILITY_PRIVATE).build());
            when(storage.privateDownloadUrl(eq(id), any())).thenReturn(new StorageClient.TemporaryLink(
                    "https://example.test/" + id, Instant.now().plusSeconds(120).toString()));
        }
        mvc.perform(get(FILES + "/" + OLD + "/download-url").with(user("1").roles("COACH")))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.url").value("https://example.test/" + OLD));
        mvc.perform(get(MINE + "/10/program/download-url").with(user("2").roles("ATHLETE")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.url").value("https://example.test/" + CURRENT));
        mvc.perform(get(MINE + "/10/program/download-url").with(user("3").roles("ATHLETE"))).andExpect(status().isNotFound());
    }
    private CoachPlan setupPlan(long planId, long roster) {
        var user = new UserAccount();
        user.setRole(Role.COACH);
        user.setId(1L);
        var profile = new ir.vigoapp.user.entity.CoachProfile();
        profile.setStatus(ir.vigoapp.user.domain.CoachStatus.APPROVED);
        profile.setUser(user);
        profile.setUserId(1L);
        when(coaches.findByUserId(1L)).thenReturn(Optional.of(profile));
        when(users.lock(1L)).thenReturn(Optional.of(user));
        var plan = new CoachPlan(profile);
        plan.setId(planId);
        plan.setTitle("Golden");
        plan.setDurationDays(60);
        plan.setPrice(20000000);
        when(plans.lockForPurchase(planId)).thenReturn(Optional.of(plan));
        when(includes.findCodesForPlan(planId)).thenReturn(java.util.List.of("WORKOUT","NUTRITION","SUPPLEMENT"));
        db.update("insert into coach_plans values (?,'Golden',false,null)", planId);
        db.update("insert into coach_plan_includes values (?,1),(?,2),(?,3),(?,4)", planId,planId,planId,planId);
        db.update("""
                insert into coach_athletes(id,coach_id,first_name,last_name,source)
                values (?,1,'Test','Athlete','COACH_ADDED')
                """, roster);
        return plan;
    }

    private long createTerm(long roster, String body, String state) throws Exception {
        var response = mvc.perform(post("/api/v1/coaches/me/athletes/" + roster + "/subscriptions")
                        .with(user("1").roles("COACH")).contentType("application/json").content(body))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.workflow_status").value(state))
                .andExpect(jsonPath("$.data.account_linked").value(false))
                .andExpect(jsonPath("$.data.athlete_display_name").value("Test Athlete"))
                .andExpect(jsonPath("$.data.source").value("COACH_ASSIGNED"))
                .andExpect(jsonPath("$.data.required_services.length()").value(3))
                .andReturn().getResponse().getContentAsString();
        return com.jayway.jsonpath.JsonPath.<Number>read(response,"$.data.subscription_id").longValue();
    }

    private UUID staged(long term, String code) throws Exception {
        byte[] bytes = code.getBytes(UTF_8);
        var id = UUID.randomUUID();
        var meta = FileMetadata.newBuilder().setFileId(id.toString()).setOwnerUserId(1)
                .setPurpose(FilePurpose.ATHLETE_PROGRAM).setStatus(FileStatus.FILE_STATUS_ACTIVE)
                .setVisibility(FileVisibility.FILE_VISIBILITY_PRIVATE).setCreatedAt(Instant.now().toString())
                .setSizeBytes(bytes.length).setOriginalFilename("plan.txt").setContentType("text/plain")
                .setChecksumSha256(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))).build();
        when(storage.upload(any(UploadMetadata.class),any(),eq((long) bytes.length))).thenReturn(meta);
        when(storage.metadata(id)).thenReturn(meta);
        String multipart = "--sample\r\nContent-Disposition: form-data; name=\"file\"; filename=\"plan.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\n" + code + "\r\n--sample--\r\n";
        mvc.perform(post(ROOT + "/" + term + "/program-files").header("X-Program-Service",code)
                        .contentType("multipart/form-data; boundary=sample").content(multipart).with(user("1").roles("COACH")))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.service").value(code));
        return id;
    }

    @org.junit.jupiter.api.AfterEach
    void clearManualFixtures() {
        db.update("delete from plan_file_assignments where upload_subscription_id >= 100");
        db.update("delete from subscription_program_uploads where subscription_id >= 100");
        db.update("delete from plan_subscriptions where id >= 100");
        db.update("delete from coach_athletes where id >= 200");
        db.update("delete from coach_plan_includes where plan_id >= 20");
        db.update("delete from coach_plans where id >= 20");
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void scheduledTermHonorsTheOriginalRequestAndOnlyAnUnambiguousSignupClaimsIt() throws Exception {
        setupPlan(23,203);
        var key = UUID.randomUUID();
        String payload = """
                {"planId":23,"assessmentRequired":false,"basicInfo":{"ageYears":28,"heightCm":178.5,"weightKg":75.2},"idempotencyKey":"%s",
                 "startsAt":"%s","amount":230000,"description":"initial"}
                """.formatted(key, Instant.now().plusSeconds(86400));
        long id = createTerm(203, payload, "SCHEDULED");
        var coach = user("1").roles("COACH");
        mvc.perform(post(ROOT+"/"+id+"/program-files").with(coach))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SUBSCRIPTION_NOT_ACTIVE"));
        mvc.perform(patch(ROOT+"/"+id).with(coach).contentType("application/json")
                        .content("{\"amount\":240000,\"description\":\"new\"}"))
                .andExpect(status().isOk());
        org.junit.jupiter.api.Assertions.assertEquals(id, createTerm(203,payload,"SCHEDULED"));
        String url = "/api/v1/coaches/me/athletes/203/subscriptions";
        mvc.perform(post(url).with(coach).contentType("application/json").content(payload.replace("230000","240000")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ASSIGNMENT_KEY_REUSED"));
        mvc.perform(post(url).with(coach).contentType("application/json")
                        .content(payload.replace(key.toString(), UUID.randomUUID().toString())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SUBSCRIPTION_OVERLAP"));

        // An existing successful idempotency key is still replayable when the
        // roster was archived after creation; a different key cannot enroll it.
        db.update("update coach_athletes set archived_at=now() where id=203");
        entityManager.clear();
        org.junit.jupiter.api.Assertions.assertEquals(id, createTerm(203,payload,"SCHEDULED"));
        mvc.perform(post(url).with(coach).contentType("application/json")
                        .content(payload.replace(key.toString(), UUID.randomUUID().toString())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ARCHIVED"));
        db.update("update coach_athletes set archived_at=null where id=203");
        entityManager.clear();

        var accounts = new org.springframework.data.jpa.repository.support.JpaRepositoryFactory(entityManager)
                .getRepository(UserRepository.class);
        db.update("update coach_athletes set email='member@example.test' where id=203");
        db.update("insert into coach_athletes (id,coach_id,email) values (204,3,'member@example.test')");
        org.junit.jupiter.api.Assertions.assertEquals(0, accounts.linkAssignedAthlete("member@example.test", 2));
        db.update("update coach_athletes set archived_at=now() where id=204");
        org.junit.jupiter.api.Assertions.assertEquals(1, accounts.linkAssignedAthlete("member@example.test", 2));
        org.junit.jupiter.api.Assertions.assertEquals(2L, db.queryForObject(
                "select user_id from coach_athletes where id=203",Long.class));
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void anotherCoachsPurchaseAndManualEnrollmentStayIndependentOnBothDashboards() throws Exception {
        setupPlan(24,205);
        // Use the existing linked row for the first coach and a purchased term with another coach.
        db.update("delete from coach_athletes where id=205");
        db.update("insert into coach_athletes(id,coach_id,user_id) values (206,3,2)");
        db.update("insert into coach_plans values (25,'Second coach',false,random_uuid())");
        db.update("""
                insert into plan_subscriptions(id,coach_id,plan_id,athlete_id,order_id,status,starts_at,ends_at,created_at)
                values (155,3,25,2,130,'ACTIVE',dateadd(day,-1,now()),dateadd(day,15,now()),now())
                """);
        db.update("insert into plan_purchases values (1005,3,2,25,155,130)");
        db.update("insert into plan_purchase_assessment_scopes(purchase_id,form_version,services) values (1005,1,'[\"NUTRITION\"]')");
        var coach = user("1").roles("COACH");
        mvc.perform(post("/api/v1/coaches/me/athletes/55/subscriptions").with(coach)
                        .contentType("application/json").content("""
                        {"planId":24,"assessmentRequired":false,"basicInfo":{"ageYears":28,"heightCm":178.5,"weightKg":75.2},"idempotencyKey":"%s","description":"internal"}
                        """.formatted(UUID.randomUUID())))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.account_linked").value(true))
                .andExpect(jsonPath("$.data.workflow_status").value("WAITING_FOR_PROGRAM"));
        mvc.perform(get(ROOT+"/155").with(coach)).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/coaches/me/athletes/206/subscriptions").with(user("3").roles("COACH")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].workflow_status").value("WAITING_FOR_ASSESSMENT"));
        mvc.perform(get(MINE).with(user("2").roles("ATHLETE")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(6))
                .andExpect(jsonPath("$.data.content[?(@.planId == 24)].source").value(org.hamcrest.Matchers.contains("COACH_ASSIGNED")))
                .andExpect(jsonPath("$.data.content[?(@.planId == 25)].source").value(org.hamcrest.Matchers.contains("SITE_PURCHASE")))
                .andExpect(jsonPath("$.data.content[*].description").isEmpty())
                .andExpect(jsonPath("$.data.content[*].draftServices").isEmpty());
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void latestProgramIsCoachScopedAndUsesPublicationRatherThanEnrollment() throws Exception {
        setupPlan(26,207); // approved coach and an unlinked athlete with no deliveries
        var route = "/api/v1/coaches/me/athletes/";
        var tail = "/programs/latest";
        var coach = user("1").roles("COACH");
        mvc.perform(get(route + "207" + tail).with(coach))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").doesNotExist());
        mvc.perform(get(route + "9999" + tail).with(coach)).andExpect(status().isNotFound());
        mvc.perform(get(route + "55" + tail)).andExpect(status().isUnauthorized());
        mvc.perform(get(route + "55" + tail).with(user("2").roles("ATHLETE"))).andExpect(status().isForbidden());

        // The existing latest revision of the purchased term is returned, not draft
        // terms created later or the superseded revision.
        mvc.perform(get(route + "55" + tail).with(coach))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.program.subscription_id").value(10))
                .andExpect(jsonPath("$.data.program.program_revision").value(2))
                .andExpect(jsonPath("$.data.files.length()").value(1))
                .andExpect(jsonPath("$.data.files[0].file_id").value(CURRENT.toString()));

        db.update("insert into coach_athletes(id,coach_id,user_id) values (208,3,2)");
        db.update("""
                insert into plan_subscriptions(id,coach_id,plan_id,athlete_id,status,starts_at,ends_at,created_at)
                values (160,1,3,2,'ACTIVE',dateadd(day,-4,now()),dateadd(day,-1,now()),dateadd(day,-4,now())),
                       (161,3,3,2,'ACTIVE',dateadd(day,-1,now()),dateadd(day,1,now()),now())
                """);
        // Even a later delivery by another coach cannot win. Historical terms
        // remain readable by their owner without requesting Storage links.
        UUID workout = UUID.randomUUID(), nutrition = UUID.randomUUID();
        db.update("""
                insert into plan_file_assignments(file_id,subscription_id,revision,assigned_at,service_code)
                values (?,160,1,dateadd(hour,1,now()),'WORKOUT'), (?,160,1,dateadd(hour,1,now()),'NUTRITION'),
                       (random_uuid(),161,1,dateadd(hour,2,now()),'WORKOUT')
                """, workout, nutrition);
        mvc.perform(get(route + "208" + tail).with(coach)).andExpect(status().isNotFound());
        mvc.perform(get(route + "55" + tail).with(coach))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.program.subscription_id").value(160))
                .andExpect(jsonPath("$.data.program.subscription_status").value("EXPIRED"))
                .andExpect(jsonPath("$.data.files.length()").value(2))
                .andExpect(jsonPath("$.data.files[*].file_id", org.hamcrest.Matchers.containsInAnyOrder(
                        workout.toString(), nutrition.toString())));

        // A coach can also retrieve their own program for an accountless roster row.
        long id = createTerm(207, "{\"planId\":26,\"assessmentRequired\":false,\"basicInfo\":{\"ageYears\":28,\"heightCm\":178.5,\"weightKg\":75.2},\"idempotencyKey\":\""
                + UUID.randomUUID() + "\"}", "WAITING_FOR_PROGRAM");
        db.update("insert into plan_file_assignments(file_id,subscription_id,revision,assigned_at,service_code) values (random_uuid(),?,1,now(),'WORKOUT')",id);
        mvc.perform(get(route + "207" + tail).with(coach))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.program.subscription_id").value(id))
                .andExpect(jsonPath("$.data.program.account_linked").value(false));
        verifyNoInteractions(storage);
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void coachSoftDeletesPurchasedTermAndMayAssignAgainWithoutExposingItsHistory() throws Exception {
        setupPlan(27,209);
        var otherUser = new UserAccount();
        otherUser.setId(3L);
        otherUser.setRole(Role.COACH);
        var otherCoach = new ir.vigoapp.user.entity.CoachProfile();
        otherCoach.setUser(otherUser);
        otherCoach.setUserId(3L);
        otherCoach.setStatus(ir.vigoapp.user.domain.CoachStatus.APPROVED);
        when(coaches.findByUserId(3L)).thenReturn(Optional.of(otherCoach));
        db.update("insert into users values (4,'New athlete')");
        db.update("update coach_athletes set user_id=4 where id=209");
        db.update("""
                insert into plan_subscriptions(id,coach_id,plan_id,athlete_id,order_id,status,starts_at,ends_at,created_at)
                values (170,1,27,4,1700,'ACTIVE',dateadd(day,-1,now()),dateadd(day,3,now()),now())
                """);
        db.update("insert into plan_purchases values (1170,1,4,27,170,1700)");
        db.update("insert into plan_purchase_assessment_scopes(purchase_id,form_version,services) values (1170,1,'[\"WORKOUT\"]')");
        db.update("insert into subscription_assessments(subscription_id,submitted_at) values (170,now())");
        UUID file = UUID.randomUUID();
        db.update("insert into plan_file_assignments(file_id,subscription_id,revision,assigned_at,service_code) values (?,170,1,now(),'WORKOUT')", file);
        var coach = user("1").roles("COACH");
        var athlete = user("4").roles("ATHLETE");
        String path = ROOT + "/170";
        String roster = "/api/v1/coaches/me/athletes/209";
        String payload = """
                {"planId":27,"assessmentRequired":false,"basicInfo":{"ageYears":28,"heightCm":178.5,"weightKg":75.2},"idempotencyKey":"%s","startsAt":"%s"}
                """.formatted(UUID.randomUUID(), Instant.now().plusSeconds(86400 * 10));
        org.assertj.core.api.Assertions.assertThat(subscriptions.hasActiveSubscription(27L,4L,
                ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus.ACTIVE, Instant.now())).isTrue();
        // Active purchased term prevents assignment even with a later nonoverlapping start.
        mvc.perform(post(roster + "/subscriptions").with(coach).contentType("application/json").content(payload))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SUBSCRIPTION_OVERLAP"));
        mvc.perform(get(roster + "/programs/latest").with(coach))
                .andExpect(jsonPath("$.data.program.subscription_id").value(170));
        mvc.perform(delete(path).with(user("3").roles("COACH"))).andExpect(status().isNotFound());
        mvc.perform(delete(path).with(athlete)).andExpect(status().isForbidden());
        mvc.perform(delete(path)).andExpect(status().isUnauthorized());
        for (int i=0;i<2;i++) {
            mvc.perform(delete(path).with(coach)).andExpect(status().isNoContent()).andExpect(content().string(""));
        }
        org.assertj.core.api.Assertions.assertThat(subscriptions.hasActiveSubscription(27L,4L,
                ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus.ACTIVE, Instant.now())).isFalse();
        org.assertj.core.api.Assertions.assertThat(subscriptions.findLivePlanEnd(27L,4L,Instant.now())).isEmpty();
        mvc.perform(get(path).with(coach)).andExpect(status().isNotFound());
        mvc.perform(get(roster + "/subscriptions").with(coach))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(0));
        mvc.perform(get(ROOT).with(coach)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[?(@.subscription_id == 170)]").isEmpty());
        for (boolean active : new boolean[]{true,false}) {
            mvc.perform(get(MINE).param("active", Boolean.toString(active)).with(athlete))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.content[?(@.subscriptionId == 170)]").isEmpty());
        }
        mvc.perform(get(roster + "/programs/latest").with(coach))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").doesNotExist());
        mvc.perform(get(path + "/program-files").with(coach)).andExpect(status().isNotFound());
        mvc.perform(get(MINE + "/170/program/download-url").with(athlete)).andExpect(status().isNotFound());
        org.assertj.core.api.Assertions.assertThat(db.queryForObject(
                "select count(*) from plan_subscriptions where id=170 and deleted_at is not null and status='CANCELLED'", Long.class)).isOne();
        org.assertj.core.api.Assertions.assertThat(db.queryForObject(
                "select count(*) from plan_purchases where subscription_id=170", Long.class)).isOne();
        org.assertj.core.api.Assertions.assertThat(db.queryForObject(
                "select count(*) from plan_file_assignments where subscription_id=170", Long.class)).isOne();
        org.assertj.core.api.Assertions.assertThat(db.queryForObject(
                "select count(*) from subscription_assessments where subscription_id=170", Long.class)).isOne();
        mvc.perform(post(roster + "/subscriptions").with(coach).contentType("application/json").content(payload))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.workflow_status").value("SCHEDULED"));
        verifyNoInteractions(storage);
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void coachEndsPurchasedTermWithoutDeletingHistoryAndCanAssignAgain() throws Exception {
        setupPlan(27,209);
        var otherUser = new UserAccount();
        otherUser.setId(3L);
        otherUser.setRole(Role.COACH);
        var otherCoach = new ir.vigoapp.user.entity.CoachProfile();
        otherCoach.setUser(otherUser);
        otherCoach.setStatus(ir.vigoapp.user.domain.CoachStatus.APPROVED);
        when(coaches.findByUserId(3L)).thenReturn(Optional.of(otherCoach));
        db.update("insert into users values (4,'New athlete')");
        db.update("update coach_athletes set user_id=4 where id=209");
        db.update("""
                insert into plan_subscriptions(id,coach_id,plan_id,athlete_id,order_id,status,starts_at,ends_at,created_at)
                values (170,1,27,4,1700,'ACTIVE',dateadd(day,-1,now()),dateadd(day,3,now()),now())
                """);
        db.update("insert into plan_purchases values (1170,1,4,27,170,1700)");
        db.update("insert into plan_purchase_assessment_scopes(purchase_id,form_version,services) values (1170,1,'[\"WORKOUT\"]')");
        db.update("insert into subscription_assessments(subscription_id,submitted_at) values (170,now())");
        db.update("insert into plan_file_assignments(file_id,subscription_id,revision,assigned_at,service_code) values (?,170,1,now(),'WORKOUT')", UUID.randomUUID());

        var coach = user("1").roles("COACH");
        var athlete = user("4").roles("ATHLETE");
        String path = ROOT + "/170";
        String roster = "/api/v1/coaches/me/athletes/209";
        mvc.perform(get(path).with(coach)).andExpect(jsonPath("$.data.can_end").value(true))
                .andExpect(jsonPath("$.data.end_reason").doesNotExist());
        var original = db.queryForObject("select ends_at from plan_subscriptions where id=170", java.time.OffsetDateTime.class);
        mvc.perform(patch(path + "/end").with(user("3").roles("COACH"))).andExpect(status().isNotFound());
        mvc.perform(patch(path + "/end").with(athlete)).andExpect(status().isForbidden());
        mvc.perform(patch(path + "/end")).andExpect(status().isUnauthorized());

        var response = mvc.perform(patch(path + "/end").with(coach))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.subscription_status").value("EXPIRED"))
                .andExpect(jsonPath("$.data.workflow_status").value("EXPIRED"))
                .andExpect(jsonPath("$.data.end_reason").value("COACH_ENDED"))
                .andExpect(jsonPath("$.data.can_end").value(false))
                .andExpect(jsonPath("$.data.can_send_program").value(false))
                .andExpect(jsonPath("$.data.can_publish").value(false))
                .andExpect(jsonPath("$.data.program_revision").value(1))
                .andReturn();
        var data = tools.jackson.databind.json.JsonMapper.builder().build()
                .readTree(response.getResponse().getContentAsString()).get("data");
        String endedAt = data.get("ended_at").asString();
        org.assertj.core.api.Assertions.assertThat(Instant.parse(endedAt)).isBefore(original.toInstant());
        org.assertj.core.api.Assertions.assertThat(Instant.parse(data.get("scheduled_ends_at").asString())).isEqualTo(original.toInstant());
        org.assertj.core.api.Assertions.assertThat(data.get("ends_at").asString()).isEqualTo(endedAt);
        mvc.perform(patch(path + "/end").with(coach)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ended_at").value(endedAt))
                .andExpect(jsonPath("$.data.end_reason").value("COACH_ENDED"));
        mvc.perform(get(path).with(coach)).andExpect(jsonPath("$.data.end_reason").value("COACH_ENDED"));
        mvc.perform(get(roster + "/subscriptions").with(coach)).andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].end_reason").value("COACH_ENDED"));
        mvc.perform(get(roster + "/programs/latest").with(coach))
                .andExpect(jsonPath("$.data.program.end_reason").value("COACH_ENDED"));
        mvc.perform(get(MINE).with(athlete)).andExpect(jsonPath("$.data.totalElements").value(0));
        mvc.perform(get(MINE).param("active","false").with(athlete))
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].status").value("EXPIRED"))
                .andExpect(jsonPath("$.data.content[0].endReason").value("COACH_ENDED"))
                .andExpect(jsonPath("$.data.content[0].endedAt").value(endedAt))
                .andExpect(jsonPath("$.data.content[0].scheduledEndsAt").value(data.get("scheduled_ends_at").asString()));
        mvc.perform(get(path + "/program-files").with(coach)).andExpect(status().isOk());
        mvc.perform(get(MINE + "/170/program/download-url").with(athlete))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SUBSCRIPTION_NOT_ACTIVE"));
        mvc.perform(post(path + "/program-files").with(coach))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SUBSCRIPTION_NOT_ACTIVE"));
        mvc.perform(put(path + "/program").with(coach).contentType("application/json")
                        .content("{\"expected_revision\":1,\"file_id\":\""+CURRENT+"\"}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SUBSCRIPTION_NOT_ACTIVE"));
        mvc.perform(put(MINE + "/170/basic-info").with(athlete).contentType("application/json")
                        .content("{\"ageYears\":28,\"heightCm\":178.5,\"weightKg\":75.2}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SUBSCRIPTION_CLOSED"));
        org.assertj.core.api.Assertions.assertThat(subscriptions.hasActiveSubscription(27L,4L,
                ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus.ACTIVE, Instant.now())).isFalse();
        org.assertj.core.api.Assertions.assertThat(subscriptions.findLivePlanEnd(27L,4L,Instant.now())).isEmpty();
        org.assertj.core.api.Assertions.assertThat(db.queryForObject(
                "select count(*) from plan_subscriptions where id=170 and deleted_at is null and status='EXPIRED'", Long.class)).isOne();
        org.assertj.core.api.Assertions.assertThat(db.queryForObject(
                "select count(*) from plan_purchases where subscription_id=170", Long.class)).isOne();
        org.assertj.core.api.Assertions.assertThat(db.queryForObject(
                "select count(*) from subscription_assessments where subscription_id=170", Long.class)).isOne();
        String payload = """
                {"planId":27,"assessmentRequired":false,"basicInfo":{"ageYears":28,"heightCm":178.5,"weightKg":75.2},"idempotencyKey":"%s"}
                """.formatted(UUID.randomUUID());
        mvc.perform(post(roster + "/subscriptions").with(coach).contentType("application/json").content(payload))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.can_end").value(true));
        verifyNoInteractions(storage);
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void endRespectsNaturalExpiryAndRejectsOtherNonLiveStates() throws Exception {
        setupPlan(28,210);
        var coach = user("1").roles("COACH");
        db.update("""
                insert into plan_subscriptions(id,coach_id,plan_id,athlete_id,status,starts_at,ends_at,created_at) values
                (181,1,28,2,'ACTIVE',dateadd(day,-2,now()),dateadd(day,-1,now()),now()),
                (182,1,28,2,'ACTIVE',dateadd(day,1,now()),dateadd(day,2,now()),now()),
                (183,1,28,2,'CANCELLED',dateadd(day,-1,now()),dateadd(day,1,now()),now()),
                (184,1,28,2,'PENDING_PAYMENT',null,null,now())
                """);
        for (long id : new long[]{182,183,184}) {
            mvc.perform(get(ROOT + "/" + id).with(coach)).andExpect(jsonPath("$.data.can_end").value(false));
            mvc.perform(patch(ROOT + "/" + id + "/end").with(coach))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SUBSCRIPTION_NOT_ACTIVE"));
        }
        var original = db.queryForObject("select ends_at from plan_subscriptions where id=181", java.time.OffsetDateTime.class);
        mvc.perform(patch(ROOT + "/181/end").with(coach))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.end_reason").value("NATURAL_EXPIRY"))
                .andExpect(jsonPath("$.data.subscription_status").value("EXPIRED"))
                .andExpect(jsonPath("$.data.can_end").value(false));
        org.assertj.core.api.Assertions.assertThat(db.queryForObject("select ends_at from plan_subscriptions where id=181",java.time.OffsetDateTime.class)).isEqualTo(original);
        org.assertj.core.api.Assertions.assertThat(db.queryForObject("select scheduled_ends_at from plan_subscriptions where id=181",java.time.OffsetDateTime.class)).isNull();

        String request = """
                {"planId":28,"assessmentRequired":false,"basicInfo":{"ageYears":28,"heightCm":178.5,"weightKg":75.2},"idempotencyKey":"%s"}
                """.formatted(UUID.randomUUID());
        // Remove the unrelated scheduled fixture before creating a manual term.
        db.update("update plan_subscriptions set status='CANCELLED' where id=182");
        long id = createTerm(210,request,"WAITING_FOR_PROGRAM");
        mvc.perform(patch(ROOT + "/" + id + "/end").with(coach))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.end_reason").value("COACH_ENDED"))
                .andExpect(jsonPath("$.data.account_linked").value(false));
        mvc.perform(delete(ROOT + "/" + id).with(coach)).andExpect(status().isNoContent());
        mvc.perform(patch(ROOT + "/" + id + "/end").with(coach)).andExpect(status().isNotFound());
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void softDeletedManualAssignmentRequiresNewKeyAndPendingPaymentCannotBeRemoved() throws Exception {
        setupPlan(28,210);
        String key = UUID.randomUUID().toString();
        String payload = """
                {"planId":28,"assessmentRequired":false,"basicInfo":{"ageYears":28,"heightCm":178.5,"weightKg":75.2},"idempotencyKey":"%s"}
                """.formatted(key);
        long id = createTerm(210,payload,"WAITING_FOR_PROGRAM");
        var coach = user("1").roles("COACH");
        String roster = "/api/v1/coaches/me/athletes/210/subscriptions";
        mvc.perform(post(roster).with(coach).contentType("application/json")
                        .content(payload.replace(key, UUID.randomUUID().toString())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SUBSCRIPTION_OVERLAP"));
        mvc.perform(delete(ROOT + "/" + id).with(coach)).andExpect(status().isNoContent());
        mvc.perform(post(roster).with(coach).contentType("application/json").content(payload))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SUBSCRIPTION_DELETED"));
        long next = createTerm(210,payload.replace(key,UUID.randomUUID().toString()),"WAITING_FOR_PROGRAM");
        org.assertj.core.api.Assertions.assertThat(next).isNotEqualTo(id);
        db.update("insert into plan_subscriptions(id,coach_id,plan_id,athlete_id,status,created_at) values (180,1,28,2,'PENDING_PAYMENT',now())");
        mvc.perform(delete(ROOT + "/180").with(coach)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SUBSCRIPTION_PAYMENT_PENDING"));
        org.assertj.core.api.Assertions.assertThat(db.queryForObject(
                "select count(*) from plan_subscriptions where id=180 and deleted_at is null and status='PENDING_PAYMENT'",Long.class)).isOne();
    }

    @Test
    void structuralEditsReturnConflictButPriceAndDeliveryDaysCanChange() throws Exception {
        var plan = setupPlan(22,202);
        when(plans.lock(22L)).thenReturn(Optional.of(plan));
        when(plans.hasSubscriptions(22L)).thenReturn(true);
        String url = "/api/v1/coaches/me/plans/22";
        var coach = user("1").roles("COACH");
        for (String field : java.util.List.of("fields", "includes", "features", "durationDays")) {
            mvc.perform(patch(url).with(coach).contentType("application/json")
                            .content("{\""+field+"\":[],\"price\":250000}"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PLAN_STRUCTURE_LOCKED"));
        }
        verify(plans,never()).saveAndFlush(any());
        mvc.perform(patch(url).with(coach).contentType("application/json")
                        .content("{\"title\":\"Title changed\",\"price\":160000,\"firstDeliveryDays\":4}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.structureLocked").value(true))
                .andExpect(jsonPath("$.data.price").value(160000))
                .andExpect(jsonPath("$.data.firstDeliveryDays").value(4))
                .andExpect(jsonPath("$.data.includes.length()").value(3));
    }

    @Test
    void manualTermSupportsIncrementalDeliveryAndReplacementWithoutSharedFile() throws Exception {
        setupPlan(20, 200);
        String request = """
                {"planId":20,"assessmentRequired":false,"basicInfo":{"ageYears":28,"heightCm":178.5,"weightKg":75.2},"idempotencyKey":"%s"}
                """.formatted(UUID.randomUUID());
        long id = createTerm(200,request,"WAITING_FOR_PROGRAM");
        org.junit.jupiter.api.Assertions.assertEquals(id,createTerm(200,request,"WAITING_FOR_PROGRAM"));
        String path = ROOT + "/" + id;
        var coach = user("1").roles("COACH");
        mvc.perform(get("/api/v1/coaches/me/athletes/200/subscriptions").with(coach))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(1));
        mvc.perform(get(path).with(user("3").roles("COACH"))).andExpect(status().isNotFound());
        mvc.perform(post(path + "/program-files").with(coach))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PROGRAM_SERVICE_REQUIRED"));
        mvc.perform(post(path + "/program-files").header("X-Program-Service","CHAT_SUPPORT").with(coach))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PROGRAM_SERVICE_INVALID"));
        var workout = staged(id,"WORKOUT");
        mvc.perform(get(path).with(coach)).andExpect(jsonPath("$.data.workflow_status").value("READY_TO_PUBLISH"))
                .andExpect(jsonPath("$.data.can_publish").value(true))
                .andExpect(jsonPath("$.data.missing_services.length()").value(2));
        // Typed service is required for a multi-service plan.
        mvc.perform(put(path+"/program").with(coach).contentType("application/json")
                        .content("{\"file_id\":\""+workout+"\",\"expected_revision\":0}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PROGRAM_SERVICE_REQUIRED"));
        String first = """
                {"expected_revision":0,"files":[{"service":"WORKOUT","file_id":"%s"}]}
                """.formatted(workout);
        for (int i=0;i<2;i++) {
            mvc.perform(put(path+"/program").with(coach).contentType("application/json").content(first))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.program_revision").value(1))
                    .andExpect(jsonPath("$.data.delivery_status").value("WAITING_FOR_PROGRAM"))
                    .andExpect(jsonPath("$.data.files.length()").value(1));
        }
        mvc.perform(get(path).with(coach)).andExpect(jsonPath("$.data.can_publish").value(false))
                .andExpect(jsonPath("$.data.program_revision").value(1))
                .andExpect(jsonPath("$.data.published_services[0]").value("WORKOUT"))
                .andExpect(jsonPath("$.data.missing_services.length()").value(2));
        mvc.perform(get(ROOT).param("rosterAthleteId","200").param("delivered","false").with(coach))
                .andExpect(jsonPath("$.data.totalElements").value(1));
        String read = MINE + "/" + id + "/program/download-url";
        mvc.perform(get(read).with(user("2").roles("ATHLETE"))).andExpect(status().isNotFound());
        // Emulate the roster link trigger in H2; partially delivered files are downloadable.
        db.update("update plan_subscriptions set athlete_id=2 where id=?",id);
        mvc.perform(get(MINE).with(user("2").roles("ATHLETE")))
                .andExpect(jsonPath("$.data.content[?(@.subscriptionId == " + id + ")].deliveryStatus",
                        org.hamcrest.Matchers.contains("WAITING_FOR_PROGRAM")))
                .andExpect(jsonPath("$.data.content[?(@.subscriptionId == " + id + ")].programRevision",
                        org.hamcrest.Matchers.contains(1)));
        when(storage.privateDownloadUrl(eq(workout),any())).thenReturn(new StorageClient.TemporaryLink(
                "https://example.test/workout", Instant.now().plusSeconds(120).toString()));
        mvc.perform(get(read).param("service","WORKOUT").with(user("2").roles("ATHLETE")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.url").value("https://example.test/workout"));
        mvc.perform(get(read).param("service","NUTRITION").with(user("2").roles("ATHLETE")))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("PROGRAM_NOT_ASSIGNED"));
        var nutrition = staged(id,"NUTRITION");
        var supplement = staged(id,"SUPPLEMENT");
        String publish = """
                {"expected_revision":1,"files":[{"service":"NUTRITION","file_id":"%s"},
                {"service":"SUPPLEMENT","file_id":"%s"}]}
                """.formatted(nutrition,supplement);
        mvc.perform(get(path).with(coach)).andExpect(jsonPath("$.data.can_publish").value(true))
                .andExpect(jsonPath("$.data.missing_services.length()").value(0))
                .andExpect(jsonPath("$.data.delivery_status").value("WAITING_FOR_PROGRAM"));
        mvc.perform(put(path+"/program").with(coach).contentType("application/json")
                        .content(publish.replace(nutrition.toString(),supplement.toString())))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DUPLICATE_PROGRAM_FILE"));
        mvc.perform(put(path+"/program").with(coach).contentType("application/json")
                        .content(publish.replace("NUTRITION","TEMP").replace("SUPPLEMENT","NUTRITION").replace("TEMP","SUPPLEMENT")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROGRAM_SERVICE_MISMATCH"));
        for(int i=0;i<2;i++) {
            mvc.perform(put(path+"/program").with(coach).contentType("application/json").content(publish))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.program_revision").value(2))
                    .andExpect(jsonPath("$.data.delivery_status").value("DELIVERED"))
                    .andExpect(jsonPath("$.data.files.length()").value(3));
        }
        var replacement = staged(id,"NUTRITION");
        String replace = """
                {"expected_revision":2,"files":[{"service":"NUTRITION","file_id":"%s"}]}
                """.formatted(replacement);
        mvc.perform(get(path).with(coach)).andExpect(jsonPath("$.data.can_publish").value(true))
                .andExpect(jsonPath("$.data.delivery_status").value("DELIVERED"));
        for(int i=0;i<2;i++) {
            mvc.perform(put(path+"/program").with(coach).contentType("application/json").content(replace))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.program_revision").value(3))
                    .andExpect(jsonPath("$.data.delivery_status").value("DELIVERED"))
                    .andExpect(jsonPath("$.data.files[*].file_id",org.hamcrest.Matchers.containsInAnyOrder(
                            workout.toString(),supplement.toString(),replacement.toString())));
        }
        mvc.perform(put(path+"/program").with(coach).contentType("application/json").content(first))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROGRAM_REVISION_CONFLICT"));
        mvc.perform(get(path).with(coach)).andExpect(jsonPath("$.data.workflow_status").value("DELIVERED"))
                .andExpect(jsonPath("$.data.can_publish").value(false))
                .andExpect(jsonPath("$.data.published_services.length()").value(3));
        mvc.perform(get(ROOT).param("rosterAthleteId","200").param("delivered","true").with(coach))
                .andExpect(jsonPath("$.data.totalElements").value(1));
        mvc.perform(get(MINE).with(user("2").roles("ATHLETE")))
                .andExpect(jsonPath("$.data.content[?(@.subscriptionId == " + id + ")].deliveryStatus",
                        org.hamcrest.Matchers.contains("DELIVERED")))
                .andExpect(jsonPath("$.data.content[?(@.subscriptionId == " + id + ")].programRevision",
                        org.hamcrest.Matchers.contains(3)));
        mvc.perform(get(path+"/program-files").with(coach))
                .andExpect(jsonPath("$.data.content[?(@.file_status == 'CURRENT')].file_id",org.hamcrest.Matchers.containsInAnyOrder(
                        workout.toString(),supplement.toString(),replacement.toString())))
                .andExpect(jsonPath("$.data.content[?(@.file_status == 'SUPERSEDED')].file_id",org.hamcrest.Matchers.contains(nutrition.toString())));
        mvc.perform(get("/api/v1/coaches/me/athletes/200/programs/latest").with(coach))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.files.length()").value(3));
        when(storage.privateDownloadUrl(eq(replacement),any())).thenReturn(new StorageClient.TemporaryLink(
                "https://example.test/food", Instant.now().plusSeconds(120).toString()));
        mvc.perform(get(read).with(user("2").roles("ATHLETE"))).andExpect(status().isBadRequest());
        mvc.perform(get(read).param("service","NUTRITION").with(user("2").roles("ATHLETE")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.url").value("https://example.test/food"));
        mvc.perform(get(read).param("service","WORKOUT").with(user("2").roles("ATHLETE")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.program_revision").value(3))
                .andExpect(jsonPath("$.data.url").value("https://example.test/workout"));
        mvc.perform(patch(path+"/cancel").with(coach)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.workflow_status").value("CANCELLED"));
        mvc.perform(get(read).param("service","NUTRITION").with(user("2").roles("ATHLETE")))
                .andExpect(status().isForbidden());
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void manualAssessmentRequestNotifiesTheLinkedAthleteExactlyOnce() throws Exception {
        setupPlan(21,201);
        db.update("update coach_athletes set user_id=2 where id=201");
        when(scopes.saveManualAssessmentScope(anyLong())).thenAnswer(call ->
                db.update("insert into plan_purchase_assessment_scopes values (null,1,?,?)",
                        "[\"WORKOUT\",\"NUTRITION\",\"SUPPLEMENT\"]",call.<Long>getArgument(0)));
        String request = """
                {"planId":21,"assessmentRequired":true,"idempotencyKey":"%s","amount":0}
                """.formatted(UUID.randomUUID());
        long before = db.queryForObject("select count(*) from outbox", Long.class);
        for (int i=0; i<2; i++) {
            mvc.perform(post("/api/v1/coaches/me/athletes/201/subscriptions")
                    .with(user("1").roles("COACH")).contentType("application/json").content(request))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.account_linked").value(true))
                    .andExpect(jsonPath("$.data.workflow_status").value("WAITING_FOR_BASIC_INFO"));
        }
        org.assertj.core.api.Assertions.assertThat(db.queryForObject("select count(*) from outbox", Long.class)).isEqualTo(before + 1);
        var command = tools.jackson.databind.json.JsonMapper.builder().build().readTree(
                db.queryForObject("select payload from outbox order by id desc limit 1", String.class));
        org.assertj.core.api.Assertions.assertThat(command.at("/data/template_parameters/title").asString()).isEqualTo("درخواست ارزیابی");
        org.assertj.core.api.Assertions.assertThat(command.at("/data/deliveries/0/recipient/user_id").asString()).isEqualTo("2");
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void manualFormBlocksBothUploadAndPublishUntilSubmitted() throws Exception {
        setupPlan(21,201);
        when(scopes.saveManualAssessmentScope(anyLong())).thenAnswer(call ->
                db.update("insert into plan_purchase_assessment_scopes values (null,1,?,?)",
                        "[\"WORKOUT\",\"NUTRITION\",\"SUPPLEMENT\"]",call.<Long>getArgument(0)));
        String request = """
                {"planId":21,"assessmentRequired":true,"idempotencyKey":"%s","amount":0}
                """.formatted(UUID.randomUUID());
        long before = db.queryForObject("select count(*) from outbox", Long.class);
        long id = createTerm(201,request,"WAITING_FOR_BASIC_INFO");
        // An offline roster entry has no JWT subject yet.
        org.assertj.core.api.Assertions.assertThat(db.queryForObject("select count(*) from outbox", Long.class)).isEqualTo(before);
        String path = ROOT+"/"+id;
        var coach = user("1").roles("COACH");
        mvc.perform(post(path+"/program-files").with(coach))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BASIC_INFO_REQUIRED"));
        mvc.perform(put(path+"/program").with(coach).contentType("application/json")
                        .content("{\"file_id\":\""+CURRENT+"\",\"expected_revision\":0}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BASIC_INFO_REQUIRED"));
        verifyNoInteractions(storage);
        db.update("insert into subscription_assessments (subscription_id, submitted_at) values (?, now())", id);
        mvc.perform(get(path).with(coach)).andExpect(jsonPath("$.data.workflow_status").value("WAITING_FOR_BASIC_INFO"))
                .andExpect(jsonPath("$.data.can_send_program").value(false));
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                dynamicPrograms.publish(1, id, 0, 1, java.util.List.of("WORKOUT")))
                .isInstanceOfSatisfying(ir.vigoapp.user.api.ApiException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.code).isEqualTo("BASIC_INFO_REQUIRED"));
        // Link the offline entry, then let the athlete (not the coach) provide the data.
        db.update("update plan_subscriptions set athlete_id=2 where id=?", id);
        entityManager.clear();
        String info = "{\"ageYears\":28,\"heightCm\":178.5,\"weightKg\":75.2}";
        mvc.perform(put(path+"/basic-info").with(coach).contentType("application/json").content(info))
                .andExpect(status().isForbidden());
        mvc.perform(put(MINE+"/"+id+"/basic-info").with(user("2").roles("ATHLETE"))
                        .contentType("application/json").content(info))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("COMPLETED"));
        mvc.perform(get(path).with(coach)).andExpect(jsonPath("$.data.workflow_status").value("WAITING_FOR_PROGRAM"))
                .andExpect(jsonPath("$.data.can_send_program").value(true));
        mvc.perform(patch(path).with(coach).contentType("application/json").content("{\"amount\":150000}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.amount").value(150000));
        mvc.perform(patch(ROOT+"/10/cancel").with(coach))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("NOT_COACH_ASSIGNED"));
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void manualAssignmentRequiresBasicInfoFromTheCorrectActor() throws Exception {
        setupPlan(21,201);
        var coach = user("1").roles("COACH");
        var athlete = user("2").roles("ATHLETE");
        String url = "/api/v1/coaches/me/athletes/201/subscriptions";
        String request = """
                {"planId":21,"assessmentRequired":false,"idempotencyKey":"%s"}
                """.formatted(UUID.randomUUID()).strip();
        mvc.perform(post(url).with(coach).contentType("application/json").content(request))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BASIC_INFO_REQUIRED"));
        String valid = "{\"ageYears\":28,\"heightCm\":178.5,\"weightKg\":75.2}";
        String payload = request.substring(0, request.length()-1) + ",\"basicInfo\":" + valid + "}";
        mvc.perform(post(url).with(coach).contentType("application/json").content(payload.replace("75.2","-1")))
                .andExpect(status().isBadRequest());
        mvc.perform(post(url).with(coach).contentType("application/json").content(payload.replace("28","28.9")))
                .andExpect(status().isBadRequest());
        mvc.perform(post(url).with(coach).contentType("application/json").content(payload.replace("false","true")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BASIC_INFO_ATHLETE_ONLY"));
        long id = createTerm(201, payload, "WAITING_FOR_PROGRAM");
        String coachPath = ROOT + "/" + id + "/basic-info";
        String athletePath = MINE + "/" + id + "/basic-info";
        mvc.perform(get(coachPath).with(coach)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.status").value("COMPLETED"))
                .andExpect(jsonPath("$.data.responder").value("COACH"))
                .andExpect(jsonPath("$.data.basicInfo.weightKg").value(75.2));
        mvc.perform(post(url).with(coach).contentType("application/json").content(payload.replace("75.2","76.2")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ASSIGNMENT_KEY_REUSED"));
        mvc.perform(get(athletePath).with(athlete)).andExpect(status().isNotFound());
        db.update("update plan_subscriptions set athlete_id=2 where id=?", id);
        entityManager.clear();
        mvc.perform(get(athletePath).with(athlete)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.basicInfo.ageYears").value(28));
        mvc.perform(put(athletePath).with(athlete).contentType("application/json").content(valid))
                .andExpect(status().isForbidden());
        mvc.perform(put(coachPath).with(coach).contentType("application/json").content(valid.replace("75.2","76.2")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.basicInfo.weightKg").value(76.2));
        mvc.perform(get(athletePath).with(user("3").roles("ATHLETE"))).andExpect(status().isNotFound());
        mvc.perform(delete(ROOT + "/" + id).with(coach)).andExpect(status().isNoContent());
        mvc.perform(get(coachPath).with(coach)).andExpect(status().isNotFound());
        mvc.perform(get(athletePath).with(athlete)).andExpect(status().isNotFound());
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void coachBasicInfoHistoryIsChronologicalAndScopedToOwnRosterAndSubscriptions() throws Exception {
        setupPlan(29, 211);
        db.update("insert into users values (44,'History athlete')");
        db.update("update coach_athletes set user_id=44 where id=211");
        db.update("insert into coach_athletes (id,coach_id,user_id) values (212,3,44),(213,1,null),(214,1,null)");
        db.execute("""
                insert into plan_subscriptions
                    (id,coach_id,plan_id,athlete_id,roster_athlete_id,status,starts_at,ends_at,created_at,
                     basic_age_years,basic_height_cm,basic_weight_kg)
                values
                    (900,1,29,44,211,'ACTIVE',dateadd(day,-1,now()),dateadd(day,30,now()),now(),28,178.5,75.2),
                    (901,1,29,44,null,'EXPIRED',dateadd(day,-90,now()),dateadd(day,-60,now()),now(),27,178.5,80.2),
                    (902,1,29,44,211,'CANCELLED',dateadd(day,-1,now()),dateadd(day,30,now()),now(),28,178.5,76.1),
                    (903,3,29,44,212,'ACTIVE',now(),dateadd(day,30,now()),now(),28,178.5,99),
                    (904,1,29,44,null,'ACTIVE',now(),dateadd(day,30,now()),now(),28,178.5,97),
                    (905,1,29,44,null,'PENDING_PAYMENT',now(),dateadd(day,30,now()),now(),28,178.5,96),
                    (906,1,29,44,null,'EXPIRED',dateadd(day,-120,now()),dateadd(day,-90,now()),now(),null,null,null),
                    (907,1,29,null,213,'ACTIVE',now(),dateadd(day,30,now()),now(),30,180,81),
                    (908,1,29,44,null,'ACTIVE',dateadd(day,30,now()),dateadd(day,60,now()),now(),28,178.5,74);
                update plan_subscriptions set deleted_at=now() where id=904;
                update plan_subscriptions set starts_at=(select starts_at from plan_subscriptions where id=900) where id=902;
                """);
        String path = "/api/v1/coaches/me/athletes/211/basic-info/history";
        var coach = user("1").roles("COACH");
        mvc.perform(get(path).with(coach))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.rosterAthleteId").value(211))
                .andExpect(jsonPath("$.data.points.length()").value(4))
                .andExpect(jsonPath("$.data.points[*].subscriptionId", org.hamcrest.Matchers.contains(901,900,902,908)))
                .andExpect(jsonPath("$.data.points[0].planTitle").value("Golden"))
                .andExpect(jsonPath("$.data.points[0].ageYears").value(27))
                .andExpect(jsonPath("$.data.points[0].heightCm").value(178.5))
                .andExpect(jsonPath("$.data.points[0].weightKg").value(80.2));
        mvc.perform(get(path.replace("211", "212")).with(coach)).andExpect(status().isNotFound());
        mvc.perform(get(path.replace("211", "999")).with(coach)).andExpect(status().isNotFound());
        mvc.perform(get(path.replace("211", "213")).with(coach)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.points[0].subscriptionId").value(907));
        mvc.perform(get(path.replace("211", "214")).with(coach)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.points").isEmpty());
        mvc.perform(get(path).with(user("44").roles("ATHLETE"))).andExpect(status().isForbidden());
        mvc.perform(get(path).with(user("44").roles("ADMIN"))).andExpect(status().isForbidden());
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
    }
}
