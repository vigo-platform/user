package ir.vigoapp.user.service;
import ir.vigoapp.user.domain.*;
import ir.vigoapp.user.entity.CoachInvitation;
import ir.vigoapp.user.entity.CoachProfile;
import ir.vigoapp.user.entity.UserAccount;
import ir.vigoapp.user.outbox.OutboxWriter;
import ir.vigoapp.user.logging.OperationLog;
import ir.vigoapp.user.logging.SafeFailureDiagnostics;
import org.slf4j.event.Level;
import lombok.extern.slf4j.Slf4j;
import ir.vigoapp.user.repository.CoachApplicationRepository;
import ir.vigoapp.user.repository.CoachInvitationRepository;
import ir.vigoapp.user.repository.CoachRepository;
import ir.vigoapp.user.repository.UserRepository;
import ir.vigoapp.user.repository.athlete.AthleteInvitationRepository;
import ir.vigoapp.contracts.user.v1.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.beans.factory.annotation.Value;
import java.time.*;
import java.util.*;
import io.grpc.Status;
@Service @Transactional
@Slf4j
public class CredentialService {
 private final UserRepository users; private final OutboxWriter events; private final Duration maxAge;
 private final CoachInvitationRepository invitations; private final CoachApplicationRepository applications; private final CoachRepository coaches;
 private final AthleteInvitationRepository athleteInvitations;
 public CredentialService(UserRepository users,OutboxWriter events,@Value("${app.credentials-max-age:PT0S}") Duration maxAge,
   CoachInvitationRepository invitations,CoachApplicationRepository applications,CoachRepository coaches,
   AthleteInvitationRepository athleteInvitations){
  if(maxAge.isNegative())throw new IllegalArgumentException("Credential max age cannot be negative");this.users=users;this.events=events;this.maxAge=maxAge;
  this.invitations=invitations;this.applications=applications;this.coaches=coaches;
  this.athleteInvitations=athleteInvitations;
 }
 public UserAuthInfo byId(long id){Identifiers.id(id);return info(users.findById(id).orElseThrow(()->Status.NOT_FOUND.asRuntimeException()));}
 public UserLoginInfoResponse loginById(long id){Identifiers.id(id);return login(users.findById(id));}
 public UserLoginInfoResponse loginByEmail(String email){return login(users.findByEmail(Identifiers.email(email)));}
 public UserLoginInfoResponse loginByPhone(String phone){return login(users.findByPhone(Identifiers.phone(phone)));}
 public boolean emailExists(String email){return users.existsByEmail(Identifiers.email(email));}
 public boolean phoneExists(String phone){return users.existsByPhone(Identifiers.phone(phone));}
 public UserAuthInfo create(CreateUserRequest r){
  var operation=new OperationLog(log,"REGISTER_ACCOUNT").put("registration_path","ORDINARY")
   .put("has_email",r.hasEmail()).put("has_phone",r.hasPhone());
  try {
   var account=createAccount(r,false,operation);
   var response=info(account);
   operation.put("user_id",account.getId()).put("role",account.getRole().name())
    .put("account_status",account.getStatus().name()).put("phase","TRANSACTION_COMMIT")
    .afterTransaction("user_registration_completed","User registration completed.");
   return response;
  } catch(RuntimeException error){
   var event=operation.event("user_registration_failed",error instanceof IllegalArgumentException || error instanceof io.grpc.StatusRuntimeException ? Level.WARN : Level.ERROR)
    .addKeyValue("result",error instanceof IllegalArgumentException || error instanceof io.grpc.StatusRuntimeException ? "REJECTED" : "FAILURE");
   if(error instanceof io.grpc.StatusRuntimeException status)event.addKeyValue("grpc_status",status.getStatus().getCode());
   else event.addKeyValue("reason",error instanceof IllegalArgumentException ? "INVALID_REQUEST_ARGUMENT" : error.getClass().getSimpleName());
   SafeFailureDiagnostics.add(event,error);event.log("User registration could not be completed.");
   throw error;
  }
 }

 @Transactional(readOnly=true)
 public boolean hasActiveCoachInvitation(String email,Instant now){
  return invitations.existsByEmailIgnoreCaseAndConsumedAtIsNullAndExpiresAtAfter(email,now);
 }

 /** Auth verified this address for an athlete invitation, never for a coach promotion.
  * The acceptance transaction must attach the selected row and clean up other invitations. */
 @Transactional(propagation=Propagation.MANDATORY)
 public UserAccount createInvitedAthlete(String email, String firstName, String lastName, String passwordHash){
  var request=CreateUserRequest.newBuilder().setEmail(email).setFirstName(firstName)
    .setLastName(lastName).setPasswordHash(passwordHash).build();
  return createAccount(request, true, null);
 }

 private UserAccount createAccount(CreateUserRequest r, boolean athleteOnly, OperationLog operation){
  if(operation!=null)operation.put("phase","INPUT_VALIDATION");
  String email=r.hasEmail()?Identifiers.email(r.getEmail()):null;
  String phone=r.hasPhone()?Identifiers.phone(r.getPhone()):null;
  if(email==null&&phone==null)throw new IllegalArgumentException("Identifier required");
  Identifiers.hash(r.getPasswordHash());
  var u=new UserAccount();
  u.setEmail(email);u.setPhone(phone);
  u.setFirstName(Identifiers.name(r.getFirstName()));
  u.setLastName(Identifiers.name(r.getLastName()));
  u.setDisplayName(u.getFirstName()+" "+u.getLastName());
  u.replacePassword(r.getPasswordHash());
  if(email!=null){
   if(operation!=null)operation.put("phase","EMAIL_LOCK");
   users.serializeEmail(email);
   // The database uniqueness constraint is the final guard, but concurrent signup
   // should return a clean conflict rather than logging a duplicate-key SQL error.
   if(users.existsByEmail(email)){
    if(operation!=null)operation.put("reason","ACCOUNT_ALREADY_REGISTERED");
    throw Status.ALREADY_EXISTS.asRuntimeException();
   }
  }
  // Approved D5: restricted Auth CreateUser attests email OTP was verified before signup.
  // Phone verification is not attested by this contract and remains false.
  u.setEmailVerified(email!=null);
  u.setPhoneVerified(false);
  // Role, status and credential version are server-assigned defaults. A pending
  // coach invitation matched to this verified email is the only way this call
  // can create a COACH instead; the invitation is consumed exactly once.
  if(operation!=null)operation.put("phase","COACH_APPROVAL_CHECK");
  var invitation=email==null?Optional.<CoachInvitation>empty()
    :invitations.lockActiveByEmail(email,Instant.now());
  if(athleteOnly && invitation.isPresent())throw Status.FAILED_PRECONDITION.asRuntimeException();
  invitation.ifPresent(i->u.setRole(Role.COACH));
  if(operation!=null)operation.put("phase","ACCOUNT_CREATE");
  users.saveAndFlush(u);
  invitation.ifPresent(i->{
   i.setConsumedAt(Instant.now());i.setConsumedUserId(u.getId());
   var application=applications.findById(i.getApplicationId()).orElse(null);
   if(application!=null) {
    var c=new CoachProfile();c.setUser(u);c.setDisplayName(application.getFullName());c.setHeadline(application.getHeadline());
    c.setBio(application.getBio());c.setSpecialties(application.getSpecialties());c.setExperienceYears(application.getExperienceYears());
    c.setCertifications(application.getCertifications());c.setInstagramHandle(application.getInstagramHandle());
    c.setResultImageUrls("[]");c.setStatus(CoachStatus.APPROVED);coaches.saveAndFlush(c);
   }
  });
  // A verified signup can claim one unambiguous roster with a manual assignment.
  if (!athleteOnly && email != null && u.getRole() == Role.ATHLETE) users.linkAssignedAthlete(email,u.getId());
  // Invitation-based signup performs cleanup after the selected invitation is accepted.
  if(!athleteOnly && email!=null){
   if(operation!=null)operation.put("phase","REVOKE_PENDING_INVITATIONS");
   int revoked=athleteInvitations.revokePendingForRegistration(email,0L,Instant.now());
   if(operation!=null)operation.put("revoked_invitation_count",revoked);
  }
  if(operation!=null)operation.put("phase","OUTBOX_WRITE");
  Map<String,Object> data=new LinkedHashMap<>();data.put("user_id",u.getId());data.put("email",email);data.put("phone",phone);data.put("display_name",u.getDisplayName());data.put("role",u.getRole());data.put("status",u.getStatus());
  events.emit(u,"UserRegistered",data);return u;
 }
 public long change(ChangeUserPasswordRequest r){
  Identifiers.id(r.getUserId());Identifiers.hash(r.getNewPasswordHash());
  if(r.getExpectedCredentialVersion()<=0||r.getExpectedCredentialVersion()==Long.MAX_VALUE)throw new IllegalArgumentException("Invalid credential version");
  int changed=users.changePassword(r.getUserId(),r.getExpectedCredentialVersion(),r.getNewPasswordHash(),Instant.now());
  if(changed==0){if(!users.existsById(r.getUserId()))throw Status.NOT_FOUND.asRuntimeException();throw Status.ABORTED.asRuntimeException();}
  return r.getExpectedCredentialVersion()+1;
 }
 private UserLoginInfoResponse login(Optional<UserAccount> result){var u=result.orElseThrow(()->Status.NOT_FOUND.asRuntimeException());return UserLoginInfoResponse.newBuilder().setUser(info(u)).setPasswordHash(u.passwordHash()).build();}
 public UserAuthInfo info(UserAccount u){
  var b=UserAuthInfo.newBuilder().setUserId(u.getId()).addRoles(u.getRole().name())
   .setStatus(u.getStatus()==AccountStatus.ACTIVE?UserStatus.USER_STATUS_ACTIVE:UserStatus.USER_STATUS_SUSPENDED)
   .setEmailVerified(u.getEmail()!=null&&u.isEmailVerified()).setPhoneVerified(u.getPhone()!=null&&u.isPhoneVerified())
   .setTwoFactorEnabled(u.isTwoFactorAuthentication())
   .setCredentialVersion(u.getCredentialVersion()).setCredentialsExpired(expired(u.getCredentialsChangedAt(),Instant.now(),maxAge));
  if(u.getEmail()!=null)b.setEmail(u.getEmail());if(u.getPhone()!=null)b.setPhone(u.getPhone());return b.build();
 }
 public static boolean expired(Instant changed,Instant now,Duration age){return !age.isZero()&&!now.isBefore(changed.plus(age));}
}
