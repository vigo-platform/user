package ir.vigoapp.user.grpc;
import com.google.protobuf.Empty;
import lombok.RequiredArgsConstructor;
import io.grpc.*;
import io.grpc.stub.StreamObserver;
import ir.vigoapp.contracts.user.v1.*;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.service.CredentialService;
import ir.vigoapp.user.service.athlete.InvitationAcceptanceService;
import ir.vigoapp.user.service.athlete.InvitationRejection;
import ir.vigoapp.user.logging.SafeFailureDiagnostics;
import ir.vigoapp.user.service.plan.PlanPurchaseService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.stereotype.Component;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessException;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.time.temporal.ChronoField;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
@Component
@RequiredArgsConstructor
public class UserGrpcEndpoint extends UserServiceGrpc.UserServiceImplBase {
 private static final Logger log=LoggerFactory.getLogger(UserGrpcEndpoint.class);
 private static final Instant EARLIEST_PROTO_TIMESTAMP=Instant.parse("0001-01-01T00:00:00Z");
 private final CredentialService service;
 private final PlanPurchaseService purchases;
 private final InvitationAcceptanceService invitations;

 @Override
 public void validateAthleteInvitation(ValidateAthleteInvitationRequest request,
                                       StreamObserver<ValidateAthleteInvitationResponse> observer) {
  reply(observer, () -> invitations.validate(request), 0, 0);
 }

 @Override
 public void completeAthleteInvitation(CompleteAthleteInvitationRequest request,
                                       StreamObserver<CompleteAthleteInvitationResponse> observer) {
  reply(observer, () -> invitations.complete(request), 0, 0, request.getInvitationId(), request.getGeneration());
 }

 @Override public void getUserLoginInfoByEmail(GetUserLoginInfoByEmailRequest r,StreamObserver<UserLoginInfoResponse> o){reply(o,()->service.loginByEmail(r.getEmail()),0,0);}
 @Override public void getUserLoginInfoByPhone(GetUserLoginInfoByPhoneRequest r,StreamObserver<UserLoginInfoResponse> o){reply(o,()->service.loginByPhone(r.getPhone()),0,0);}
 @Override public void getUserLoginInfoById(GetUserLoginInfoByIdRequest r,StreamObserver<UserLoginInfoResponse> o){reply(o,()->service.loginById(r.getUserId()),r.getUserId(),0);}
 @Override public void getUserById(GetUserByIdRequest r,StreamObserver<UserAuthInfo> o){reply(o,()->service.byId(r.getUserId()),r.getUserId(),0);}
 @Override public void checkEmailExists(CheckEmailExistsRequest r,StreamObserver<ExistsResponse> o){reply(o,()->ExistsResponse.newBuilder().setExists(service.emailExists(r.getEmail())).build(),0,0);}
 @Override public void checkPhoneExists(CheckPhoneExistsRequest r,StreamObserver<ExistsResponse> o){reply(o,()->ExistsResponse.newBuilder().setExists(service.phoneExists(r.getPhone())).build(),0,0);}
 @Override public void createUser(CreateUserRequest r,StreamObserver<CreateUserResponse> o){reply(o,()->CreateUserResponse.newBuilder().setUser(service.create(r)).build(),0,0);}
 @Override public void changeUserPassword(ChangeUserPasswordRequest r,StreamObserver<ChangeUserPasswordResponse> o){reply(o,()->ChangeUserPasswordResponse.newBuilder().setCredentialVersion(service.change(r)).build(),r.getUserId(),r.getExpectedCredentialVersion());}
 @Override
 public void activatePlanSubscription(ActivatePlanSubscriptionRequest request, StreamObserver<Empty> observer) {
  reply(observer, () -> {
   if (request.getPurchaseReference() <= 0 || request.getOrderId() <= 0 || !request.hasSettledAt()) {
    throw new IllegalArgumentException("Purchase reference, order ID and settlement time are required");
   }
   var timestamp = request.getSettledAt();
   var now = Instant.now();
   if (timestamp.getSeconds() < EARLIEST_PROTO_TIMESTAMP.getEpochSecond()
     || timestamp.getSeconds() > now.getEpochSecond()
     || !ChronoField.NANO_OF_SECOND.range().isValidValue(timestamp.getNanos())) {
    throw new IllegalArgumentException("Invalid settlement time");
   }
   var settledAt = Instant.ofEpochSecond(timestamp.getSeconds(), timestamp.getNanos());
   if (settledAt.isAfter(now)) throw new IllegalArgumentException("Settlement time is in the future");

   try {
    purchases.activate(request.getPurchaseReference(), request.getOrderId(), settledAt);
   } catch (ApiException e) {
    throw switch (e.code) {
     case "NOT_FOUND" -> Status.NOT_FOUND.asRuntimeException();
     case "ORDER_ID_MISMATCH", "ORDER_SUBSCRIPTION_CANCELLED", "ATHLETE_HAS_ACTIVE_COACH" ->
       Status.FAILED_PRECONDITION.asRuntimeException();
     default -> e;
    };
   } catch (TransientDataAccessException e) {
    throw Status.UNAVAILABLE.asRuntimeException();
   }
   return Empty.getDefaultInstance();
  }, 0, 0);
 }
 private <T> void reply(StreamObserver<T> out,Supplier<T> work,long userId,long expectedVersion){
  reply(out,work,userId,expectedVersion,0,0);
 }
 private <T> void reply(StreamObserver<T> out,Supplier<T> work,long userId,long expectedVersion,long invitationId,long generation){
  long startedAt=System.nanoTime();
  Status status=Status.OK;String failureType=null;Throwable failure=null;T response=null;
  try {response=work.get();out.onNext(response);out.onCompleted();}
  catch(IllegalArgumentException e){status=Status.INVALID_ARGUMENT.withDescription("Invalid request");failure=e;failureType="INVALID_ARGUMENT";}
  catch(DataIntegrityViolationException e){status=Status.ALREADY_EXISTS.withDescription("Identifier already registered");failure=e;failureType="DATA_INTEGRITY_VIOLATION";}
  catch(StatusRuntimeException e){
   status=e.getStatus().withDescription("Operation could not be completed").withCause(null);failure=e;
   if(e instanceof InvitationRejection rejection){failureType=rejection.reason();if(rejection.invitationId()>0)invitationId=rejection.invitationId();}
   else failureType=e.getStatus().getCode().name();
  }
  catch(TransientDataAccessException e){status=Status.UNAVAILABLE.withDescription("Temporary database failure");failure=e;failureType="TEMPORARY_DATABASE_FAILURE";}
  catch(Exception e){status=Status.INTERNAL.withDescription("Internal service error");failure=e;failureType=e.getClass().getSimpleName();}
  var call=AuthServiceInterceptor.CALL.get();
  if(call!=null){
   var code=call.isCancelled()?Status.Code.CANCELLED:status.getCode();
   var level=switch(code){
    case OK -> response instanceof ExistsResponse?Level.DEBUG:Level.INFO;
    case CANCELLED -> Level.DEBUG;
    case NOT_FOUND,ALREADY_EXISTS -> failure instanceof InvitationRejection || failure instanceof DataIntegrityViolationException ? Level.WARN : Level.DEBUG;
    case INTERNAL,UNKNOWN,DATA_LOSS,UNAVAILABLE -> Level.ERROR;
    default -> Level.WARN;
   };
   String identity=AuthServiceInterceptor.CALLER_IDENTITY.get();
   boolean mtls="mtls".equals(identity);
   String callerService=AuthServiceInterceptor.CALLER_SERVICE.get();
   var event=log.atLevel(level).addKeyValue("event","grpc_request_completed")
    .addKeyValue("result",code==Status.Code.OK?"SUCCESS":code==Status.Code.CANCELLED?"CANCELLED":"FAILURE")
    .addKeyValue("grpc_method",call.getMethodDescriptor().getFullMethodName()).addKeyValue("grpc_status",code)
    .addKeyValue("caller_service",callerService).addKeyValue("caller_identity",identity)
    .addKeyValue("transport",mtls?"mtls":"plaintext")
    .addKeyValue("duration_ms",TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-startedAt));
   if(call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR) instanceof InetSocketAddress peer)event.addKeyValue("ip_address",peer.getHostString());
   switch(response){
    case UserAuthInfo r -> userId=r.getUserId();
    case UserLoginInfoResponse r -> userId=r.getUser().getUserId();
    case CreateUserResponse r -> userId=r.getUser().getUserId();
    case ChangeUserPasswordResponse r -> event.addKeyValue("credential_version",r.getCredentialVersion());
    case ExistsResponse r -> event.addKeyValue("exists",r.getExists());
    case ValidateAthleteInvitationResponse r -> {invitationId=r.getInvitationId();event.addKeyValue("generation",r.getGeneration()).addKeyValue("athlete_id",r.getAthleteId());}
    case CompleteAthleteInvitationResponse r -> {userId=r.getUserId();event.addKeyValue("athlete_id",r.getAthleteId()).addKeyValue("account_created",r.getAccountCreated());}
    case null, default -> { }
   }
   if(userId>0)event.addKeyValue("user_id",userId);
   if(expectedVersion>0)event.addKeyValue("expected_credential_version",expectedVersion);
   if(invitationId>0)event.addKeyValue("invitation_id",invitationId);
   if(generation>0)event.addKeyValue("requested_generation",generation);
   if(failureType!=null)event.addKeyValue("reason",failureType);
   if(failure!=null)SafeFailureDiagnostics.add(event,failure);
   event.log("User gRPC request finished.");
  }
  if(!status.isOk())out.onError(status.asRuntimeException());
 }
}
