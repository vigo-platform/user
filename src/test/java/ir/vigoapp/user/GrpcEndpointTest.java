package ir.vigoapp.user;
import com.google.protobuf.Empty;
import com.google.protobuf.Timestamp;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.grpc.*;
import ir.vigoapp.user.service.CredentialService;
import ir.vigoapp.user.service.athlete.InvitationAcceptanceService;
import ir.vigoapp.user.service.plan.PlanPurchaseService;
import ir.vigoapp.contracts.user.v1.*;
import io.grpc.*;
import io.grpc.inprocess.*;
import org.junit.jupiter.api.*;
import java.time.Instant;
import java.util.List;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;
class GrpcEndpointTest {
 CredentialService service=mock(CredentialService.class);Server server;ManagedChannel channel;UserServiceGrpc.UserServiceBlockingStub client;
 PlanPurchaseService purchases=mock(PlanPurchaseService.class);
 UserAuthInfo user=UserAuthInfo.newBuilder().setUserId(7).addRoles("ATHLETE").setCredentialVersion(1).setStatus(UserStatus.USER_STATUS_ACTIVE).setCredentialsExpired(false).build();
 @BeforeEach void start()throws Exception{
  String name=InProcessServerBuilder.generateName();server=InProcessServerBuilder.forName(name).directExecutor().addService(new UserGrpcEndpoint(service,purchases,mock(InvitationAcceptanceService.class))).build().start();
  channel=InProcessChannelBuilder.forName(name).directExecutor().build();client=UserServiceGrpc.newBlockingStub(channel);
 }
 @AfterEach void stop()throws Exception{channel.shutdownNow().awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS);server.shutdownNow().awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS);}
 @Test void everyRpcRoundTripsSyntheticPayloads(){
  var login=UserLoginInfoResponse.newBuilder().setUser(user).setPasswordHash("synthetic-encoded").build();
  when(service.loginByEmail("a@example.test")).thenReturn(login);when(service.loginByPhone("+989121234567")).thenReturn(login);when(service.loginById(7)).thenReturn(login);when(service.byId(7)).thenReturn(user);
  when(service.emailExists("a@example.test")).thenReturn(true);when(service.phoneExists("+989121234567")).thenReturn(false);when(service.create(any())).thenReturn(user);when(service.change(any())).thenReturn(2L);
  assertThat(client.getUserLoginInfoByEmail(GetUserLoginInfoByEmailRequest.newBuilder().setEmail("a@example.test").build())).isEqualTo(login);
  assertThat(client.getUserLoginInfoByPhone(GetUserLoginInfoByPhoneRequest.newBuilder().setPhone("+989121234567").build())).isEqualTo(login);
  assertThat(client.getUserLoginInfoById(GetUserLoginInfoByIdRequest.newBuilder().setUserId(7).build())).isEqualTo(login);
  assertThat(client.getUserById(GetUserByIdRequest.newBuilder().setUserId(7).build())).isEqualTo(user);
  assertThat(client.checkEmailExists(CheckEmailExistsRequest.newBuilder().setEmail("a@example.test").build()).getExists()).isTrue();
  assertThat(client.checkPhoneExists(CheckPhoneExistsRequest.newBuilder().setPhone("+989121234567").build()).getExists()).isFalse();
  assertThat(client.createUser(CreateUserRequest.newBuilder().setEmail("a@example.test").setFirstName("A").setLastName("B").setPasswordHash("synthetic-encoded").build()).getUser()).isEqualTo(user);
  assertThat(client.changeUserPassword(ChangeUserPasswordRequest.newBuilder().setUserId(7).setExpectedCredentialVersion(1).setNewPasswordHash("new-synthetic-encoded").build()).getCredentialVersion()).isEqualTo(2);
 }
 @org.junit.jupiter.params.ParameterizedTest
 @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
 void twoFactorSettingSurvivesGrpcSerializationOnEveryAccountResponse(boolean enabled){
  var account=user.toBuilder().setTwoFactorEnabled(enabled).build();
  var login=UserLoginInfoResponse.newBuilder().setUser(account).setPasswordHash("synthetic-encoded").build();
  when(service.loginByEmail("a@example.test")).thenReturn(login);when(service.loginByPhone("+989121234567")).thenReturn(login);
  when(service.loginById(7)).thenReturn(login);when(service.byId(7)).thenReturn(account);when(service.create(any())).thenReturn(account);
  assertThat(client.getUserLoginInfoByEmail(GetUserLoginInfoByEmailRequest.newBuilder().setEmail("a@example.test").build()).getUser().getTwoFactorEnabled()).isEqualTo(enabled);
  assertThat(client.getUserLoginInfoByPhone(GetUserLoginInfoByPhoneRequest.newBuilder().setPhone("+989121234567").build()).getUser().getTwoFactorEnabled()).isEqualTo(enabled);
  assertThat(client.getUserLoginInfoById(GetUserLoginInfoByIdRequest.newBuilder().setUserId(7).build()).getUser().getTwoFactorEnabled()).isEqualTo(enabled);
  assertThat(client.getUserById(GetUserByIdRequest.newBuilder().setUserId(7).build()).getTwoFactorEnabled()).isEqualTo(enabled);
  assertThat(client.createUser(CreateUserRequest.getDefaultInstance()).getUser().getTwoFactorEnabled()).isEqualTo(enabled);
 }
 @Test void errorsHaveSafeDescriptionsAndCorrectCodes(){
  when(service.loginById(0)).thenThrow(new IllegalArgumentException("SECRET HASH SHOULD NOT LEAK"));
  assertThatThrownBy(()->client.getUserLoginInfoById(GetUserLoginInfoByIdRequest.getDefaultInstance())).satisfies(e->{assertThat(Status.fromThrowable(e).getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);assertThat(e.getMessage()).doesNotContain("SECRET");});
  when(service.change(any())).thenThrow(Status.ABORTED.asRuntimeException());assertThatThrownBy(()->client.changeUserPassword(ChangeUserPasswordRequest.getDefaultInstance())).satisfies(e->assertThat(Status.fromThrowable(e).getCode()).isEqualTo(Status.Code.ABORTED));
  when(service.create(any())).thenThrow(new org.springframework.dao.DataIntegrityViolationException("secret SQL"));assertThatThrownBy(()->client.createUser(CreateUserRequest.getDefaultInstance())).satisfies(e->assertThat(Status.fromThrowable(e).getCode()).isEqualTo(Status.Code.ALREADY_EXISTS));
 }
 @Test void transportWithoutServiceIdentityCannotCallEvenNonCredentialRpc()throws Exception{
  String name=InProcessServerBuilder.generateName();var secured=InProcessServerBuilder.forName(name).directExecutor().addService(ServerInterceptors.intercept(new UserGrpcEndpoint(service,purchases,mock(InvitationAcceptanceService.class)),new AuthServiceInterceptor("spiffe://vigo.local/service/auth","",false,"","",""))).build().start();
  var connection=InProcessChannelBuilder.forName(name).directExecutor().build();
  try{assertThatThrownBy(()->UserServiceGrpc.newBlockingStub(connection).checkEmailExists(CheckEmailExistsRequest.getDefaultInstance())).satisfies(e->assertThat(Status.fromThrowable(e).getCode()).isEqualTo(Status.Code.PERMISSION_DENIED));}
  finally{connection.shutdownNow().awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS);secured.shutdownNow().awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS);}
 }

 @Test void orderActivationUsesSettlementTimeAndReturnsAnEmptyResponse() {
  assertThat(client.activatePlanSubscription(activationRequest().build())).isEqualTo(Empty.getDefaultInstance());
  verify(purchases).activate(204, 9001, Instant.ofEpochSecond(1, 123));
 }

 @Test void orderActivationRejectsInvalidRequestsBeforeCallingPurchaseService() {
  var future = Timestamp.newBuilder().setSeconds(Instant.now().plusSeconds(60).getEpochSecond());
  var negativeNanos = Timestamp.newBuilder().setSeconds(1).setNanos(-1);
  var invalidSeconds = Timestamp.newBuilder().setSeconds(Long.MIN_VALUE);
  for (var request : List.of(activationRequest().setPurchaseReference(0), activationRequest().setOrderId(-1),
    activationRequest().clearSettledAt(), activationRequest().setSettledAt(future),
    activationRequest().setSettledAt(negativeNanos), activationRequest().setSettledAt(invalidSeconds))) {
   assertActivationStatus(request.build(), Status.Code.INVALID_ARGUMENT);
  }
  verifyNoInteractions(purchases);
 }

 @Test void orderActivationMapsPurchaseErrorsToTheContract() {
  var request = activationRequest().build();
  doThrow(ApiException.notFound(), ApiException.conflict("ORDER_ID_MISMATCH"),
    ApiException.conflict("ORDER_SUBSCRIPTION_CANCELLED")).when(purchases).activate(anyLong(), anyLong(), any());
  assertActivationStatus(request, Status.Code.NOT_FOUND);
  assertActivationStatus(request, Status.Code.FAILED_PRECONDITION);
  assertActivationStatus(request, Status.Code.FAILED_PRECONDITION);
 }

 private ActivatePlanSubscriptionRequest.Builder activationRequest() {
  return ActivatePlanSubscriptionRequest.newBuilder().setPurchaseReference(204).setOrderId(9001)
    .setSettledAt(Timestamp.newBuilder().setSeconds(1).setNanos(123));
 }

 private void assertActivationStatus(ActivatePlanSubscriptionRequest request, Status.Code code) {
  assertThatThrownBy(() -> client.activatePlanSubscription(request)).isInstanceOfSatisfying(StatusRuntimeException.class,
    error -> assertThat(error.getStatus().getCode()).isEqualTo(code));
 }
}
