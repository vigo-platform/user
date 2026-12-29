package ir.vigoapp.user;
import ir.vigoapp.user.api.*;
import ir.vigoapp.user.api.plan.PublicCoachPlanController;
import ir.vigoapp.user.api.plan.PlanPurchaseController;
import ir.vigoapp.user.api.plan.SubscriptionAssessmentController;
import ir.vigoapp.user.domain.*;
import ir.vigoapp.user.dto.Requests;
import ir.vigoapp.user.dto.Views;
import ir.vigoapp.user.api.plan.CoachPlanManagementController;
import ir.vigoapp.user.entity.UserAccount;
import ir.vigoapp.user.repository.UserRepository;
import ir.vigoapp.user.security.SecurityConfig;
import ir.vigoapp.user.service.ProfileService;
import ir.vigoapp.user.service.plan.OwnedCoachPlanService;
import ir.vigoapp.user.service.plan.PlanPurchaseService;
import ir.vigoapp.user.service.plan.PublicCoachPlanService;
import ir.vigoapp.user.service.plan.assessment.AssessmentV1;
import ir.vigoapp.user.service.plan.assessment.SubscriptionAssessmentService;
import ir.vigoapp.user.dto.plan.PlanPurchases.Purchase;
import org.junit.jupiter.api.*;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.security.oauth2.jwt.*;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.*;
import com.nimbusds.jwt.*;
import java.security.*;
import java.security.interfaces.*;
import java.time.*;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
@WebMvcTest(controllers={UserController.class, CoachPlanManagementController.class, ir.vigoapp.user.api.plan.CoachPlanController.class, PublicCoachPlanController.class, PlanPurchaseController.class, SubscriptionAssessmentController.class},properties={"app.assessment.enabled=true","app.jwt.jwks-uri=https://auth.example.test/jwks","app.jwt.issuer=https://auth.example.test","app.jwt.audience=vigo-api"})
@Import({SecurityConfig.class,JwtSecurityTest.Keys.class})
class JwtSecurityTest {
 static final String ISSUER="https://auth.example.test";static final long ID=1L;
 static final KeyPair KEY=key(),OTHER=key();
 @Autowired MockMvc mvc;@MockitoBean ProfileService profiles;@MockitoBean UserRepository users;
 @MockitoBean ir.vigoapp.user.service.plan.CoachPlanManagementService plans;
 @MockitoBean ir.vigoapp.user.service.plan.CoachPlanService formOptions;
 @MockitoBean OwnedCoachPlanService ownedPlans;
 @MockitoBean PublicCoachPlanService publicPlans;
 @MockitoBean PlanPurchaseService purchases;
 @MockitoBean SubscriptionAssessmentService assessments;

 @Test void assessmentRoutesBindSignedIdentityAndEnforceRoles() throws Exception {
  String mine = "/api/v1/users/me/subscriptions/701/assessment";
  String review = "/api/v1/coaches/me/subscriptions/701/assessment";
  String athlete = "Bearer " + good("ATHLETE");
  var questions = AssessmentV1.questions(List.of("WORKOUT"), List.of());
  var empty = AssessmentV1.view(701, questions, 0, null, Map.of());
  when(assessments.athlete(ID, 701L)).thenReturn(empty);
  mvc.perform(get(mine)).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
  mvc.perform(put(mine)).andExpect(status().isUnauthorized());
  mvc.perform(get(review)).andExpect(status().isUnauthorized());
  mvc.perform(get(mine).header("Authorization", athlete).header("X-User-Id", "81"))
     .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
     .andExpect(jsonPath("$.success").value(true)).andExpect(jsonPath("$.code").value("SUCCESS"))
     .andExpect(jsonPath("$.timestamp").isString()).andExpect(jsonPath("$.messageFa").isString())
     .andExpect(jsonPath("$.data.subscriptionId").value(701))
     .andExpect(jsonPath("$.data.status").value("NOT_STARTED")).andExpect(jsonPath("$.data.revision").value(0));
  mvc.perform(get(review).header("Authorization", athlete)).andExpect(status().isForbidden())
     .andExpect(jsonPath("$.code").value("FORBIDDEN"));
  mvc.perform(post(mine).header("Authorization", athlete)).andExpect(status().isForbidden());
  when(assessments.write(eq(ID), eq(701L), anyMap())).thenAnswer(call ->
      AssessmentV1.apply(empty, call.getArgument(2), Instant.now()));
  mvc.perform(put(mine).header("Authorization", athlete).contentType("application/json").content("""
     {"formVersion":1,"expectedRevision":0,"action":"SAVE_DRAFT","shareWithCoach":false,"answers":{"trainingDays":2}}
     """)).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
     .andExpect(jsonPath("$.data.status").value("DRAFT")).andExpect(jsonPath("$.data.revision").value(1));
  mvc.perform(put(mine).header("Authorization", athlete).contentType("application/json").content("""
     {"formVersion":1,"expectedRevision":0,"action":"SUBMIT","shareWithCoach":true,"answers":{}}
     """)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
     .andExpect(jsonPath("$.data[0].field").value("answers.primaryGoal"));
  String coach = "Bearer " + good("COACH");
  mvc.perform(get(review).header("Authorization", coach)).andExpect(status().isForbidden());
  users.findById(ID).orElseThrow().setRole(Role.COACH);
  var submitted = AssessmentV1.view(701, questions, 2, Instant.parse("2026-12-17T12:01:30Z"),
          Map.of("primaryGoal", "GENERAL_FITNESS", "experience", "BEGINNER", "limitations", "SKIP", "trainingDays", 2));
  when(assessments.coach(ID, 701L)).thenReturn(submitted);
  when(assessments.coach(ID, 702L)).thenThrow(AssessmentV1.notFound());
  mvc.perform(get(review).header("Authorization", coach)).andExpect(status().isOk())
     .andExpect(header().string("Cache-Control", "no-store"))
     .andExpect(jsonPath("$.data.status").value("SUBMITTED")).andExpect(jsonPath("$.data.revision").value(2))
     .andExpect(jsonPath("$.data.submittedAt").value("2026-12-17T12:01:30Z"));
  mvc.perform(get(review.replace("701", "702")).header("Authorization", coach)).andExpect(status().isNotFound())
     .andExpect(jsonPath("$.code").value("NOT_FOUND"));
  mvc.perform(put(review).header("Authorization", coach)).andExpect(status().isForbidden());
  mvc.perform(get(mine).header("Authorization", coach)).andExpect(status().isForbidden());
  mvc.perform(put(mine).header("Authorization", coach)).andExpect(status().isForbidden());
  verify(assessments).athlete(ID,701L);
  verify(assessments,times(2)).write(eq(ID),eq(701L),anyMap());
  verify(assessments).coach(ID,701L);
  verify(assessments).coach(ID,702L);
  verifyNoMoreInteractions(assessments);
 }

 @Test void assessmentRejectsMalformedRequestsBeforeCallingTheService() throws Exception {
  String path = "/api/v1/users/me/subscriptions/701/assessment";
  String athlete = "Bearer " + good("ATHLETE");
  for (String body : List.of("", "null", "[]", "{", "{} {}", "{}" + " ".repeat(8192),
          "{\"answers\":{\"trainingDays\":3,\"trainingDays\":4}}")) {
   mvc.perform(put(path).header("Authorization", athlete).contentType("application/json").content(body))
      .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"))
      .andExpect(jsonPath("$.code").value("VALIDATION_FAILED")).andExpect(jsonPath("$.message").value("Validation failed"));
  }
  for (String invalidId : List.of("0", "-3", "abc")) {
   mvc.perform(get(path.replace("701", invalidId)).header("Authorization", athlete))
      .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
      .andExpect(jsonPath("$.message").value("Validation failed"));
  }
  verifyNoInteractions(assessments);
 }

 @Test void purchaseRoutesUseTheAuthenticatedAthleteAndValidateInputs() throws Exception {
  String purchase = "/api/v1/users/me/plans/10/purchase";
  String subscriptions = "/api/v1/users/me/subscriptions";
  var key = UUID.randomUUID();
  when(purchases.purchase(ID, 10, key, null)).thenReturn(new Purchase(55));
  when(purchases.list(eq(ID), anyBoolean(), anyInt(), anyInt()))
    .thenReturn(new Views.Paged<>(0, 20, 0, 0, List.of()));

  mvc.perform(post(purchase)).andExpect(status().isUnauthorized());
  mvc.perform(get(subscriptions)).andExpect(status().isUnauthorized());
  String athlete = "Bearer " + good("ATHLETE");
  mvc.perform(post(purchase).header("Authorization", athlete)).andExpect(status().isBadRequest());
  mvc.perform(post(purchase).header("Authorization", athlete).header("Idempotency-Key", "invalid"))
    .andExpect(status().isBadRequest());
  mvc.perform(post(purchase).header("Authorization", athlete).header("Idempotency-Key", UUID.randomUUID())
      .contentType("application/json").content("{\"idempotencyKey\":\"" + key + "\"}"))
    .andExpect(status().isBadRequest());
  mvc.perform(post(purchase).header("Authorization", athlete).header("Idempotency-Key", key)
      .header("X-User-Id", "81")).andExpect(status().isOk())
    .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.data.orderId").value(55))
    .andExpect(jsonPath("$.data.subscriptionId").doesNotHaveJsonPath());

  mvc.perform(get(subscriptions).header("Authorization", athlete)).andExpect(status().isOk());
  mvc.perform(get(subscriptions).param("active", "false").header("Authorization", athlete)).andExpect(status().isOk());
  mvc.perform(get(subscriptions).param("active", "invalid").header("Authorization", athlete)).andExpect(status().isBadRequest());
  mvc.perform(get(subscriptions).param("size", "101").header("Authorization", athlete)).andExpect(status().isBadRequest());
  for (String suffix : List.of("/active", "/past", "/archived", "/44/order")) {
   mvc.perform(get(subscriptions + suffix).header("Authorization", athlete)).andExpect(status().isForbidden());
  }

  users.findById(ID).orElseThrow().setRole(Role.COACH);
  String coach = "Bearer " + good("COACH");
  mvc.perform(post(purchase).header("Authorization", coach).header("Idempotency-Key", key)).andExpect(status().isForbidden());
  mvc.perform(get(subscriptions).header("Authorization", coach)).andExpect(status().isForbidden());
  verify(purchases).purchase(ID, 10, key, null);
  verify(purchases).list(ID, true, 0, 20);
  verify(purchases).list(ID, false, 0, 20);
  verifyNoMoreInteractions(purchases);
 }

 @Test void orderRoutesAreUnavailableOnUserHttpApi() throws Exception {
  String athlete = "Bearer " + good("ATHLETE");
  mvc.perform(get("/api/v1/orders").header("Authorization", athlete)).andExpect(status().isForbidden());
  mvc.perform(get("/api/v1/orders/55").header("Authorization", athlete)).andExpect(status().isForbidden());
  mvc.perform(post("/api/v1/orders/55/fake-payment").header("Authorization", athlete)).andExpect(status().isForbidden());
  mvc.perform(post("/internal/v1/orders/55/settlement").header("Authorization", athlete)).andExpect(status().isForbidden());
  verifyNoInteractions(purchases);
 }

 @Test void coachPlanReadsRequireCoachRole() throws Exception {
  var paths = List.of("/api/v1/coaches/me/plans", "/api/v1/coaches/me/plan", "/api/v1/coaches/me/plan/2",
    "/api/v1/coaches/me/plan/form-options", "/api/v1/coaches/me/plan/form-options/features/1");
  String athleteToken = good("ATHLETE");
  for (String path : paths) {
   mvc.perform(get(path)).andExpect(status().isUnauthorized());
   mvc.perform(get(path).header("Authorization", "Bearer " + athleteToken))
     .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
  }
  verifyNoInteractions(plans, formOptions, ownedPlans, publicPlans);

  users.findById(ID).orElseThrow().setRole(Role.COACH);
  String coachToken = good("COACH");
  for (String path : paths) {
   mvc.perform(get(path).header("Authorization", "Bearer " + coachToken).header("X-User-Id", "42"))
    .andExpect(status().isOk());
  }
  for (String planId : List.of("0", "-1", "invalid")) {
   mvc.perform(get("/api/v1/coaches/me/plan/{plan_id}", planId).header("Authorization", "Bearer " + coachToken))
    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
  }
  verify(ownedPlans).list(ID);
  verify(ownedPlans).getDetail(ID, 2L);
  verify(formOptions).getFormOptions();
  verify(formOptions).getFeatureDetails(1L);
  verifyNoMoreInteractions(ownedPlans, formOptions);
  verifyNoInteractions(publicPlans);
 }
 @Test void planCreationAcceptsLevelInFieldValuesWithNoFeaturesAndPutIsDenied() throws Exception {
  users.findById(ID).orElseThrow().setRole(Role.COACH);
  String coachToken = good("COACH");
  String body = """
   {"title":"Workout plan","price":100000,"durationDays":30,"includes":["WORKOUT"],
    "fieldValues":[{"fieldId":12,"value":["BEGINNER"]}]}
   """;
  var request = JsonMapper.builder().build().readTree(body);

  mvc.perform(post("/api/v1/coaches/me/plans").header("Authorization", "Bearer " + coachToken)
    .contentType("application/json").content(body)).andExpect(status().isCreated());
  mvc.perform(put("/api/v1/coaches/me/plans/1").header("Authorization", "Bearer " + coachToken)
    .contentType("application/json").content(body)).andExpect(status().isForbidden());
  verify(plans).create(ID, request);
  verifyNoMoreInteractions(plans);
 }
 @Test void onlyCoachesCanPatchPlans() throws Exception {
  String path = "/api/v1/coaches/me/plans/1";
  String body = "{\"price\":120000}";
  mvc.perform(patch(path).contentType("application/json").content(body))
    .andExpect(status().isUnauthorized());
  mvc.perform(patch(path).header("Authorization", "Bearer " + good("ATHLETE"))
    .contentType("application/json").content(body)).andExpect(status().isForbidden());
  verifyNoInteractions(plans);
  users.findById(ID).orElseThrow().setRole(Role.COACH);
  mvc.perform(patch(path).header("Authorization", "Bearer " + good("COACH"))
    .contentType("application/json").content(body)).andExpect(status().isOk());
  verify(plans).patch(ID, 1L, JsonMapper.builder().build().readTree(body));
 }
 @Test void onlyCoachesCanRecommendPlans() throws Exception {
  String path = "/api/v1/coaches/me/plans/2/recommendation";
  mvc.perform(put(path)).andExpect(status().isUnauthorized());
  mvc.perform(put(path).header("Authorization", "Bearer " + good("ATHLETE")))
    .andExpect(status().isForbidden());
  verifyNoInteractions(plans);

  users.findById(ID).orElseThrow().setRole(Role.COACH);
  mvc.perform(put(path).header("Authorization", "Bearer " + good("COACH")).header("X-User-Id", "42"))
    .andExpect(status().isOk());
  verify(plans).recommend(ID, 2L);
 }
 @Test void onlyCoachesCanRemovePlanRecommendations() throws Exception {
  String path = "/api/v1/coaches/me/plans/2/recommendation";
  mvc.perform(delete(path)).andExpect(status().isUnauthorized());
  mvc.perform(delete(path).header("Authorization", "Bearer " + good("ATHLETE")))
    .andExpect(status().isForbidden());
  users.findById(ID).orElseThrow().setRole(Role.ADMIN);
  mvc.perform(delete(path).header("Authorization", "Bearer " + good("ADMIN")))
    .andExpect(status().isForbidden());
  verifyNoInteractions(plans);

  users.findById(ID).orElseThrow().setRole(Role.COACH);
  mvc.perform(delete(path).header("Authorization", "Bearer " + good("COACH")).header("X-User-Id", "42"))
    .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
  verify(plans).removeRecommendation(ID, 2L);
 }
 @Test void onlyCoachesCanArchiveOrRestorePlansAndAdminStatusRouteIsDenied() throws Exception {
  String coachPath = "/api/v1/coaches/me/plans/1";

  var account = users.findById(ID).orElseThrow();
  account.setRole(Role.COACH);
  String coach = "Bearer " + good("COACH");
  mvc.perform(delete(coachPath).header("Authorization", coach)).andExpect(status().isOk());
  mvc.perform(post(coachPath + "/unarchive").header("Authorization", coach)).andExpect(status().isOk());
  mvc.perform(post(coachPath + "/activate").header("Authorization", coach)).andExpect(status().isForbidden());
  verify(plans).archive(ID, 1L);
  verify(plans).unarchive(ID, 1L);

  account.setRole(Role.ADMIN);
  String admin = "Bearer " + good("ADMIN");
  mvc.perform(delete(coachPath).header("Authorization", admin)).andExpect(status().isForbidden());
  mvc.perform(post(coachPath + "/unarchive").header("Authorization", admin)).andExpect(status().isForbidden());
  mvc.perform(patch("/api/v1/admin/plans/1/status").header("Authorization", admin).contentType("application/json")
    .content("{\"isActive\":false}")).andExpect(status().isForbidden());
  verifyNoMoreInteractions(plans);
 }
 static KeyPair key(){try{var generator=KeyPairGenerator.getInstance("RSA");generator.initialize(2048);return generator.generateKeyPair();}catch(Exception e){throw new IllegalStateException(e);}}
 @TestConfiguration static class Keys {
  @Bean @Primary JwtDecoder realCryptographicDecoder(){
   var decoder=NimbusJwtDecoder.withPublicKey((RSAPublicKey)KEY.getPublic()).validateType(false).build();
   decoder.setJwtValidator(SecurityConfig.tokenValidator(ISSUER,"vigo-api"));return decoder;
  }
 }
 @BeforeEach void setUp(){var u=new UserAccount();u.setId(ID);u.setRole(Role.ATHLETE);u.setEmail("synthetic@example.test");u.setDisplayName("Synthetic User");
  when(users.findById(ID)).thenReturn(Optional.of(u));when(profiles.get(ID)).thenReturn(Views.profile(u));}
 String good(String role)throws Exception{return authToken(Long.toString(ID),List.of(role),"access");}
 String authToken(String subject,List<String> roles,String use)throws Exception{
  return token(KEY,roles,subject,ISSUER,"vigo-api",Instant.now().plusSeconds(600),use);
 }
 String token(KeyPair key,List<String> roles,String subject,String issuer,String audience,Instant expires,String use)throws Exception{
  Instant now=Instant.now();
  var claims=new JWTClaimsSet.Builder().subject(subject).issuer(issuer).audience(audience)
   .jwtID(UUID.randomUUID().toString()).issueTime(Date.from(now)).notBeforeTime(Date.from(now)).expirationTime(Date.from(expires))
   .claim("token_use",use).claim("sid",UUID.randomUUID().toString()).claim("credential_version",1).claim("roles",roles).build();
  var jwt=new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).type(new JOSEObjectType("at+jwt")).build(),claims);
  jwt.sign(new RSASSASigner((RSAPrivateKey)key.getPrivate()));return jwt.serialize();
 }
 @Test void twoFactorRoutesOnlyAllowTheAuthenticatedAthleteOrCoach()throws Exception{
  String enable="/api/v1/users/me/2fa/enable",disable="/api/v1/users/me/2fa/disable";
  when(profiles.setTwoFactor(ID,true)).thenReturn(new Views.TwoFactor(true));
  when(profiles.setTwoFactor(ID,false)).thenReturn(new Views.TwoFactor(false));
  for(var path:List.of(enable,disable)){
   mvc.perform(put(path)).andExpect(status().isUnauthorized());
   mvc.perform(put(path).header("Authorization","Bearer "+good("ADMIN"))).andExpect(status().isForbidden());
  }
  for(var role:List.of(Role.ATHLETE,Role.COACH)){
   users.findById(ID).orElseThrow().setRole(role);
   var token="Bearer "+good(role.name());
   mvc.perform(put(enable).header("Authorization",token).header("X-User-Id","42"))
    .andExpect(status().isOk()).andExpect(jsonPath("$.data.twoFactorEnabled").value(true));
   mvc.perform(put(disable).header("Authorization",token))
    .andExpect(status().isOk()).andExpect(jsonPath("$.data.twoFactorEnabled").value(false));
  }
  users.findById(ID).orElseThrow().setRole(Role.ADMIN);
  for(var path:List.of(enable,disable))
   mvc.perform(put(path).header("Authorization","Bearer "+good("ADMIN"))).andExpect(status().isForbidden());
  verify(profiles,times(2)).setTwoFactor(ID,true);
  verify(profiles,times(2)).setTwoFactor(ID,false);
 }
 @Test void validRealSignedTokenAndSpoofedIdentityIgnored()throws Exception{
  mvc.perform(get("/api/v1/users/me").header("Authorization","Bearer "+good("ATHLETE")).header("X-User-Id",UUID.randomUUID()).header("X-User-Role","ADMIN"))
   .andExpect(status().isOk()).andExpect(jsonPath("$.data.userId").value(ID))
   .andExpect(jsonPath("$.data.twoFactorEnabled").value(false))
   .andExpect(jsonPath("$.data.user_id").doesNotHaveJsonPath())
   .andExpect(jsonPath("$.messageFa").isNotEmpty()).andExpect(jsonPath("$.message_fa").doesNotHaveJsonPath())
   .andExpect(jsonPath("$.data.passwordHash").doesNotExist())
   .andExpect(jsonPath("$.data.password_hash").doesNotExist()).andExpect(header().doesNotExist("Set-Cookie"));
 }
 @Test void authAccessTokenUsesTheSameNumericIdInRest()throws Exception{
  String access=authToken("1",List.of("ATHLETE"),"access");
  mvc.perform(get("/api/v1/users/me").header("Authorization","Bearer "+access))
   .andExpect(status().isOk()).andExpect(jsonPath("$.data.userId").value(ID));
  mvc.perform(get("/api/v1/users").header("Authorization","Bearer "+authToken("1",List.of("ADMIN"),"access")))
   .andExpect(status().isForbidden());
  for(String invalid:List.of(authToken("01",List.of("ATHLETE"),"access"),authToken("1",List.of("ATHLETE"),"refresh"),
   authToken("1",List.of("ROOT"),"access"),authToken("2",List.of("ATHLETE"),"access"),
   authToken(UUID.randomUUID().toString(),List.of("ATHLETE"),"access")))
   mvc.perform(get("/api/v1/users/me").header("Authorization","Bearer "+invalid)).andExpect(status().isUnauthorized());
 }
 @Test void headersAloneCannotAuthenticateAndMeIsNotPublic()throws Exception{
  mvc.perform(get("/api/v1/users/me").header("X-User-Id",ID).header("X-User-Role","ADMIN"))
   .andExpect(status().isUnauthorized())
   .andExpect(jsonPath("$.messageFa").isNotEmpty()).andExpect(jsonPath("$.message_fa").doesNotHaveJsonPath());
  mvc.perform(get("/api/v1/coaches/me")).andExpect(status().isUnauthorized());
  mvc.perform(get("/api/v1/coaches/"+ID)).andExpect(status().isOk());
  mvc.perform(get("/api/v1/coaches/"+UUID.randomUUID())).andExpect(status().isBadRequest());
 }
 @Test void coachListAcceptsAnonymousRequestsAndPaginates()throws Exception{
  when(profiles.listPublicCoaches(0,20)).thenReturn(new Views.Paged<>(0,20,0,0,List.of()));
  when(profiles.listPublicCoaches(1,5)).thenReturn(new Views.Paged<>(1,5,6,2,List.of(Map.of("coachId",ID))));

  mvc.perform(get("/api/v1/coaches"))
   .andExpect(status().isOk()).andExpect(jsonPath("$.data.page").value(0))
   .andExpect(jsonPath("$.data.size").value(20)).andExpect(jsonPath("$.data.content").isEmpty());
  mvc.perform(get("/api/v1/coaches").param("page","1").param("size","5"))
   .andExpect(status().isOk()).andExpect(jsonPath("$.data.page").value(1))
   .andExpect(jsonPath("$.data.size").value(5)).andExpect(jsonPath("$.data.totalElements").value(6))
   .andExpect(jsonPath("$.data.totalPages").value(2)).andExpect(jsonPath("$.data.content[0].coachId").value(ID));
  mvc.perform(post("/api/v1/coaches")).andExpect(status().isUnauthorized());
 }
 @Test void publicPlanDetailAllowsOnlyGetAndRequiresPositiveNumericIds()throws Exception{
  String path="/api/v1/coaches/"+ID+"/plan/2";
  mvc.perform(get(path)).andExpect(status().isOk());
  mvc.perform(post(path)).andExpect(status().isUnauthorized());
  for(String invalid:List.of("0/plan/2","abc/plan/2",ID+"/plan/0",ID+"/plan/abc")){
   mvc.perform(get("/api/v1/coaches/"+invalid)).andExpect(status().isBadRequest())
    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
  }
  verify(publicPlans).getDetail(ID,2L);
  verifyNoMoreInteractions(publicPlans);
 }
 @Test void coachListRejectsInvalidPagination()throws Exception{
  for(var invalid:Map.of("page",List.of("-1","abc"),"size",List.of("0","101","abc")).entrySet()){
   for(String value:invalid.getValue()){
    mvc.perform(get("/api/v1/coaches").param(invalid.getKey(),value))
     .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
   }
  }
  verifyNoInteractions(profiles);
 }
 @Test void badSignaturesClaimsAndExpiredAreRejected()throws Exception{
  var roles=List.of("ATHLETE");
  String subject=Long.toString(ID);
  Instant future=Instant.now().plusSeconds(300);
  var bad=List.of(token(OTHER,roles,subject,ISSUER,"vigo-api",future,"access"),
   token(KEY,roles,subject,"wrong","vigo-api",future,"access"),
   token(KEY,roles,subject,ISSUER,"other",future,"access"),
   token(KEY,roles,subject,ISSUER,"vigo-api",Instant.now().minusSeconds(3600),"access"));
  for(String value:bad)mvc.perform(get("/api/v1/users/me").header("Authorization","Bearer "+value)).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
 }
 @Test void noneAndHs256CannotConfuseRsaDecoder()throws Exception{
  var claims=new JWTClaimsSet.Builder().subject(Long.toString(ID)).issuer(ISSUER).audience("vigo-api")
   .claim("roles",List.of("ATHLETE")).claim("token_use","access").expirationTime(Date.from(Instant.now().plusSeconds(600))).build();
  var hmac=new SignedJWT(new JWSHeader(JWSAlgorithm.HS256),claims);hmac.sign(new MACSigner(new byte[32]));
  for(String value:List.of(new PlainJWT(claims).serialize(),hmac.serialize()))mvc.perform(get("/api/v1/users/me").header("Authorization","Bearer "+value)).andExpect(status().isUnauthorized());
 }
 @Test void roleIntersectionAndImmediateSuspension()throws Exception{
  mvc.perform(get("/api/v1/users").header("Authorization","Bearer "+good("ADMIN"))).andExpect(status().isForbidden());
  var u=users.findById(ID).orElseThrow();u.setRole(Role.ADMIN);
  mvc.perform(get("/api/v1/users").header("Authorization","Bearer "+good("ATHLETE"))).andExpect(status().isForbidden());
  u.setStatus(AccountStatus.SUSPENDED);
  mvc.perform(get("/api/v1/users/me").header("Authorization","Bearer "+good("ADMIN"))).andExpect(status().isUnauthorized());
 }
 @Test void strictUnknownFieldsAndValidation()throws Exception{
  mvc.perform(put("/api/v1/users/me").header("Authorization","Bearer "+good("ATHLETE")).contentType("application/json").content("{\"displayName\":\"Valid Name\",\"role\":\"ADMIN\"}")).andExpect(status().isBadRequest());
  mvc.perform(put("/api/v1/users/me").header("Authorization","Bearer "+good("ATHLETE")).contentType("application/json").content("{\"displayName\":\"x\"}"))
   .andExpect(status().isBadRequest()).andExpect(jsonPath("$.data[0].field").value("displayName"))
   .andExpect(jsonPath("$.data[0].messageFa").isNotEmpty()).andExpect(jsonPath("$.data[0].message_fa").doesNotHaveJsonPath());
 }
 @Test void athleteAvatarAcceptsAnHttpsUrlAndRejectsTheRemovedMediaPath()throws Exception{
  // The old /api/v1/media/... route no longer exists, so the field must accept what a client can really produce.
  mvc.perform(put("/api/v1/users/me").header("Authorization","Bearer "+good("ATHLETE")).contentType("application/json")
   .content("{\"displayName\":\"Valid Name\",\"avatarUrl\":\"https://cdn.example.test/avatar.png\"}"))
   .andExpect(status().isOk());
  mvc.perform(put("/api/v1/users/me").header("Authorization","Bearer "+good("ATHLETE")).contentType("application/json")
   .content("{\"displayName\":\"Valid Name\",\"avatarUrl\":null}"))
   .andExpect(status().isOk());
  mvc.perform(put("/api/v1/users/me").header("Authorization","Bearer "+good("ATHLETE")).contentType("application/json")
   .content("{\"displayName\":\"Valid Name\",\"avatarUrl\":\"/api/v1/media/7d1c0b1e-0000-4000-8000-000000000001\"}"))
   .andExpect(status().isBadRequest()).andExpect(jsonPath("$.data[0].field").value("avatarUrl"));
  mvc.perform(put("/api/v1/users/me").header("Authorization","Bearer "+good("ATHLETE")).contentType("application/json")
   .content("{\"displayName\":\"Valid Name\",\"avatarUrl\":\"http://insecure.example.test/a.png\"}"))
   .andExpect(status().isBadRequest());
 }
 @Test void prometheusNotExposedOnApplicationPortAndWrongMethodsDenied()throws Exception{
  mvc.perform(get("/actuator/prometheus")).andExpect(status().isUnauthorized());
  mvc.perform(post("/api/v1/coaches/"+ID)).andExpect(status().isUnauthorized());
 }
}
