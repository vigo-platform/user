package ir.vigoapp.user.service.athlete;

import ir.vigoapp.user.UserApplication;
import ir.vigoapp.user.domain.CoachStatus;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.entity.CoachProfile;
import ir.vigoapp.user.entity.UserAccount;
import ir.vigoapp.user.grpc.GrpcServerLifecycle;
import ir.vigoapp.user.repository.CoachRepository;
import ir.vigoapp.user.repository.UserRepository;
import ir.vigoapp.user.service.storage.StorageClient;
import org.h2.tools.SimpleResultSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.ProducerListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.Types;
import java.util.Map;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = UserApplication.class, properties = {
        "spring.datasource.url=jdbc:h2:mem:dashboard;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.kafka.bootstrap-servers=localhost:9092", "app.outbox.enabled=false", "app.credentials-max-age=P90D"})
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
public abstract class DashboardTestSupport {
    static final String ROOT = "/api/v1/coaches/me/";
    static final String ROWS = ROOT + "athletes";
    static final String MAIL = ROOT + "athlete-invitations";
    static final String ADD = """
            {"firstName":"Ali","lastName":"Amini","email":" Ali@Example.test ","phoneNumber":"+989121234567",
             "description":"  private note  ","sendInvitation":true}
            """;
    @MockitoBean GrpcServerLifecycle grpc;
    @MockitoBean JwtDecoder decoder;
    @MockitoBean StorageClient storage;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired CoachRepository coaches;
    @Autowired TransactionTemplate tx;
    @Autowired InvitationMail mail;
    @Autowired ProducerListener<Object, Object> producerListener;
    @Autowired KafkaTemplate<Object, Object> kafkaTemplate;
    long coach;
    long other;

    // H2 exercises row locks. These aliases do not simulate PostgreSQL advisory locks.
    public static long hash(String email, int seed) { return java.util.Objects.hashCode(email); }
    public static ResultSet noLock(long key) {
        var result = new SimpleResultSet();
        result.addColumn("n", Types.INTEGER, 10, 0);
        result.addRow(1);
        return result;
    }

    boolean usesH2() { return true; }

    List<String> matchingLogs(CapturedOutput output, Map<String, ?> fields) {
        return output.getAll().lines().filter(line -> {
            // Support both the host key/value console and the Docker JSON encoder.
            if (line.startsWith("{") && line.contains("\"event\":")) {
                var object = json.readTree(line);
                return fields.entrySet().stream().allMatch(entry -> {
                    var node = object.get(entry.getKey());
                    return node != null && String.valueOf(entry.getValue()).equals(node.asString());
                });
            }
            return fields.entrySet().stream().allMatch(entry ->
                    line.contains(entry.getKey() + "=\"" + entry.getValue() + "\""));
        }).toList();
    }

    @BeforeEach
    void setup() throws Exception {
        if (usesH2()) {
            db.execute("CREATE ALIAS IF NOT EXISTS hashtextextended FOR 'ir.vigoapp.user.service.athlete.DashboardTestSupport.hash'");
            db.execute("CREATE ALIAS IF NOT EXISTS pg_advisory_xact_lock FOR 'ir.vigoapp.user.service.athlete.DashboardTestSupport.noLock'");
            db.execute("""
                CREATE TABLE IF NOT EXISTS outbox (event_id UUID, aggregate_id VARCHAR, aggregate_version BIGINT,
                payload TEXT, occurred_at TIMESTAMP WITH TIME ZONE, UNIQUE(aggregate_id, aggregate_version))
                """);
            db.execute(new ClassPathResource("db/migration/V24__athlete_invitation_signing_key.sql")
                .getContentAsString(UTF_8).replace("CREATE TABLE ", "CREATE TABLE IF NOT EXISTS "));
        }
        for (String table : new String[]{"outbox", "athlete_invitation_signing_key", "athlete_invitations", "coach_athletes", "coach_link_grants", "coach_invitations",
                "coach_profiles", "users"}) db.update("DELETE FROM " + table);
        coach = coach("coach@example.test");
        other = coach("second@example.test");
    }

    private long coach(String email) {
        return tx.execute(s -> {
            var profile = new CoachProfile();
            profile.setUser(account(email, Role.COACH));
            profile.setDisplayName("Coach");
            profile.setBio("Test coach");
            profile.setSpecialties("[]");
            profile.setStatus(CoachStatus.APPROVED);
            return coaches.saveAndFlush(profile).getUserId();
        });
    }

    UserAccount account(String email, Role role) {
        var account = new UserAccount();
        account.setEmail(email);
        account.setEmailVerified(true);
        account.setDisplayName("Registered User");
        account.setFirstName("Registered");
        account.setLastName("User");
        account.setRole(role);
        account.replacePassword("test");
        return users.saveAndFlush(account);
    }

    JsonNode call(MockHttpServletRequestBuilder request, int expected) throws Exception {
        return callAs(request, coach, "COACH", expected);
    }

    JsonNode callAs(MockHttpServletRequestBuilder request, long id, String role, int expected) throws Exception {
        var response = mvc.perform(request.contentType("application/json").with(user("" + id).roles(role)))
                .andDo(result -> {
                    if (result.getResponse().getStatus() >= 500 && result.getResolvedException() != null)
                        throw result.getResolvedException();
                }).andExpect(status().is(expected)).andReturn().getResponse();
        if (expected == 204) {
            assertThat(response.getContentAsByteArray()).isEmpty();
            return null;
        }
        var body = json.readTree(response.getContentAsByteArray());
        assertThat(body.get("success").booleanValue()).isEqualTo(expected < 300);
        return expected < 300 ? body.get("data") : body;
    }
}
