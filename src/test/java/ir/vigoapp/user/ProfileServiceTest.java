package ir.vigoapp.user;
import ir.vigoapp.user.api.*;
import ir.vigoapp.user.domain.*;
import ir.vigoapp.user.dto.Requests;
import ir.vigoapp.user.entity.CoachProfile;
import ir.vigoapp.user.entity.UserAccount;
import ir.vigoapp.user.outbox.OutboxWriter;
import ir.vigoapp.user.repository.CoachPlanRepository;
import ir.vigoapp.user.repository.CoachRepository;
import ir.vigoapp.user.repository.UserRepository;
import ir.vigoapp.user.service.ProfileService;
import ir.vigoapp.user.service.plan.PublicCoachPlanService;
import org.junit.jupiter.api.*;
import tools.jackson.databind.json.JsonMapper;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;
class ProfileServiceTest {
 UserRepository users=mock(UserRepository.class);CoachRepository coaches=mock(CoachRepository.class);OutboxWriter events=mock(OutboxWriter.class);
 CoachPlanRepository plans=mock(CoachPlanRepository.class);
 ProfileService service=new ProfileService(users,coaches,events,JsonMapper.builder().findAndAddModules().build(),plans,
  mock(PublicCoachPlanService.class), mock(ir.vigoapp.user.repository.athlete.CoachLinkGrantRepository.class));
 UserAccount u;CoachProfile c;long admin=2L;
 @BeforeEach void init(){u=new UserAccount();u.setId(1L);u.setDisplayName("Test Athlete");c=new CoachProfile();c.setUser(u);c.setUserId(u.getId());c.setDisplayName("Test Coach");c.setSpecialties("[\"fitness\"]");c.setBio("A synthetic biography long enough.");
  when(users.lock(u.getId())).thenReturn(Optional.of(u));when(coaches.findByUserId(u.getId())).thenReturn(Optional.of(c));}
 @Test void twoFactorToggleRequiresAnActiveAthleteOrCoachAndVerifiedEmail(){
  assertThatThrownBy(()->service.setTwoFactor(u.getId(),true))
   .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.code).isEqualTo("VERIFIED_EMAIL_REQUIRED"));
  u.setEmail("test@example.test");u.setEmailVerified(true);
  for(var role:List.of(Role.ATHLETE,Role.COACH)){
   u.setRole(role);
   assertThat(service.setTwoFactor(u.getId(),true).twoFactorEnabled()).isTrue();
   assertThat(u.isTwoFactorAuthentication()).isTrue();
   var updatedAt=u.getUpdatedAt();
   assertThat(service.setTwoFactor(u.getId(),true).twoFactorEnabled()).isTrue();
   assertThat(u.getUpdatedAt()).isEqualTo(updatedAt);
   assertThat(service.setTwoFactor(u.getId(),false).twoFactorEnabled()).isFalse();
   assertThat(u.isTwoFactorAuthentication()).isFalse();
  }
  u.setRole(Role.ADMIN);
  assertThatThrownBy(()->service.setTwoFactor(u.getId(),true))
   .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.status).isEqualTo(403));
  u.setRole(Role.ATHLETE);u.setStatus(AccountStatus.SUSPENDED);
  assertThatThrownBy(()->service.setTwoFactor(u.getId(),false))
   .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.status).isEqualTo(403));
 }
 @Test void approvalHasTwoOrderedEventsAndCannotRepeat(){
  var result=service.decide(admin,u.getId(),true,null);assertThat(u.getRole()).isEqualTo(Role.COACH);assertThat(c.getStatus()).isEqualTo(CoachStatus.APPROVED);assertThat(result.get("status")).isEqualTo(CoachStatus.APPROVED);
  var order=inOrder(events);order.verify(events).emit(eq(u),eq("CoachApproved"),anyMap());order.verify(events).emit(eq(u),eq("UserRoleChanged"),anyMap());
  assertThatThrownBy(()->service.decide(admin,u.getId(),true,null)).isInstanceOfSatisfying(ApiException.class,e->assertThat(e.code).isEqualTo("INVALID_STATE"));
 }
 @Test void rejectionAndResubmitPreserveAthleteRole(){
  service.decide(admin,u.getId(),false,"Needs valid certification");assertThat(u.getRole()).isEqualTo(Role.ATHLETE);assertThat(c.getStatus()).isEqualTo(CoachStatus.REJECTED);
  service.updateCoach(u.getId(),request());assertThat(c.getStatus()).isEqualTo(CoachStatus.PENDING);assertThat(c.getRejectionReason()).isNull();
 }
 @Test void publicViewHasNoPrivateReviewDataAndRequiresActiveApproved(){
  assertThatThrownBy(()->service.publicCoach(u.getId())).isInstanceOf(ApiException.class);
  c.setStatus(CoachStatus.APPROVED);u.setRole(Role.COACH);
  var view=service.publicCoach(u.getId());assertThat(view).doesNotContainKeys("status","rejectionReason");assertThat(view.get("minPlanPrice")).isNull();assertThat(view.get("activeAthletesCount")).isEqualTo(0);
  assertThat(view).containsEntry("has_active_plan",false).containsEntry("price",null)
   .containsEntry("compare_at_price",null).containsEntry("currency",null).containsEntry("plans",List.of());
  u.setStatus(AccountStatus.SUSPENDED);assertThatThrownBy(()->service.publicCoach(u.getId())).isInstanceOf(ApiException.class);
 }
 @Test void legacyCertificatesUseCamelCaseInTheProfileResponse(){
  c.setCertifications("""
   [{"title":"BSc","field_of_study":"Sport science","file_id":"legacy-file"}]
   """);
  var expected=JsonMapper.builder().build().readTree("""
   [{"title":"BSc","fieldOfStudy":"Sport science","fileId":"legacy-file"}]
   """);
  assertThat(service.own(u.getId())).containsEntry("certifications",expected);
 }
 @Test void selfAndAdministratorSuspensionAreProtected(){
  assertThatThrownBy(()->service.status(u.getId(),u.getId(),new Requests.Status(AccountStatus.SUSPENDED,null))).isInstanceOfSatisfying(ApiException.class,e->assertThat(e.code).isEqualTo("SELF_ACTION_NOT_ALLOWED"));
  u.setRole(Role.ADMIN);assertThatThrownBy(()->service.status(admin,u.getId(),new Requests.Status(AccountStatus.SUSPENDED,null))).isInstanceOfSatisfying(ApiException.class,e->assertThat(e.code).isEqualTo("ADMIN_PROTECTED"));
  verifyNoInteractions(events);
 }
 @Test void duplicateApplicationIsConflictAndRoleCannotEscalate(){
  when(coaches.existsById(1L)).thenReturn(true);assertThatThrownBy(()->service.apply(u.getId(),request())).isInstanceOfSatisfying(ApiException.class,e->assertThat(e.code).isEqualTo("COACH_PROFILE_EXISTS"));
  u.setRole(Role.ADMIN);assertThatThrownBy(()->service.apply(u.getId(),request())).isInstanceOf(ApiException.class);
 }
 @Test void noOpStatusDoesNotEmitAndSuspensionEmits(){
  service.status(admin,u.getId(),new Requests.Status(AccountStatus.ACTIVE,null));verifyNoInteractions(events);
  service.status(admin,u.getId(),new Requests.Status(AccountStatus.SUSPENDED,"Moderation"));verify(events).emit(eq(u),eq("UserStatusChanged"),anyMap());
 }
 static Requests.Coach request(){return new Requests.Coach("Test Coach",null,"A synthetic biography long enough.",List.of("fitness"),3,List.of(),null,List.of());}
}
