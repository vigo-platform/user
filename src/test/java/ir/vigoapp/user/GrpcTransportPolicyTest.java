package ir.vigoapp.user;
import ir.vigoapp.user.grpc.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.health.autoconfigure.registry.HealthContributorRegistryAutoConfiguration;
import org.springframework.boot.health.registry.HealthContributorRegistry;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import io.grpc.*;
import io.micrometer.observation.ObservationRegistry;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.reflection.v1alpha.ServerReflectionGrpc;
import io.grpc.reflection.v1alpha.ServerReflectionRequest;
import io.grpc.reflection.v1alpha.ServerReflectionResponse;
import io.grpc.stub.StreamObserver;
import ir.vigoapp.contracts.user.v1.GetUserByIdRequest;
import ir.vigoapp.contracts.user.v1.UserAuthInfo;
import ir.vigoapp.contracts.user.v1.UserServiceGrpc;
import ir.vigoapp.user.service.CredentialService;
import ir.vigoapp.user.service.athlete.InvitationAcceptanceService;
import ir.vigoapp.user.service.plan.PlanPurchaseService;
import javax.net.ssl.SSLSession;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
class GrpcTransportPolicyTest {
 private static final String AUTH_URI = "spiffe://vigo.local/service/auth";
 private static final String ORDER_URI = "spiffe://vigo.local/service/order";

 private UserGrpcEndpoint endpoint() {
  return new UserGrpcEndpoint(mock(CredentialService.class), mock(PlanPurchaseService.class), mock(InvitationAcceptanceService.class));
 }

 @Test void actuatorRegistersGrpcUnderReadinessName(){
  new ApplicationContextRunner()
   .withConfiguration(AutoConfigurations.of(HealthContributorRegistryAutoConfiguration.class))
   .withUserConfiguration(GrpcServerLifecycle.class)
   .withBean(UserGrpcEndpoint.class,this::endpoint)
   .withBean(ObservationRegistry.class,()->ObservationRegistry.NOOP)
   .withInitializer(context->context.getEnvironment().setActiveProfiles("dev"))
   .withPropertyValues("app.grpc.dev-plaintext-enabled=true","app.grpc.port=0")
   .run(context->{
    var registry=context.getBean(HealthContributorRegistry.class);
    assertThat(registry.getContributor("grpc")).isSameAs(context.getBean(GrpcServerLifecycle.class));
   });
 }
 @Test void plaintextRequiresDevProfileAndExplicitFlag(){
  var env=new MockEnvironment().withProperty("app.grpc.dev-plaintext-enabled","true");
  var lifecycle=new GrpcServerLifecycle(endpoint(),env,ObservationRegistry.NOOP);
  assertThatThrownBy(lifecycle::start).isInstanceOf(IllegalStateException.class).hasMessageContaining("dev profile");assertThat(lifecycle.isRunning()).isFalse();
 }
 @Test void defaultMissingTlsFailsClosedAndStopIsIdempotent(){
  var lifecycle=new GrpcServerLifecycle(endpoint(),new MockEnvironment(),ObservationRegistry.NOOP);
  assertThatThrownBy(lifecycle::start).isInstanceOf(IllegalStateException.class).hasMessageContaining("Secure gRPC startup failed");
  lifecycle.stop();lifecycle.stop();assertThat(lifecycle.isRunning()).isFalse();
 }
 @Test void developmentLifecycleStartsEphemeralLoopbackAndCleansUp(){
  var env=new MockEnvironment().withProperty("app.grpc.dev-plaintext-enabled","true").withProperty("app.grpc.port","0").withProperty("app.grpc.auth-service-identity","spiffe://vigo.local/service/auth");env.setActiveProfiles("dev");
  var lifecycle=new GrpcServerLifecycle(endpoint(),env,ObservationRegistry.NOOP);
  try{lifecycle.start();assertThat(lifecycle.isRunning()).isTrue();lifecycle.start();}finally{lifecycle.stop();}
  assertThat(lifecycle.isRunning()).isFalse();
 }
 @Test void developmentLoopbackListsUserServiceThroughBrunoReflectionProtocol()throws Exception{
  var env=new MockEnvironment().withProperty("app.grpc.dev-plaintext-enabled","true").withProperty("app.grpc.port","0");
  env.setActiveProfiles("dev");
  var lifecycle=new GrpcServerLifecycle(endpoint(),env,ObservationRegistry.NOOP);
  lifecycle.start();
  try{
   var server=(Server)ReflectionTestUtils.getField(lifecycle,"server");
   var channel=NettyChannelBuilder.forAddress("127.0.0.1",server.getPort()).usePlaintext().build();
   try{
    var response=new CompletableFuture<ServerReflectionResponse>();
    var requests=ServerReflectionGrpc.newStub(channel).withDeadlineAfter(3,TimeUnit.SECONDS)
     .serverReflectionInfo(new StreamObserver<ServerReflectionResponse>(){
      public void onNext(ServerReflectionResponse value){response.complete(value);}
      public void onError(Throwable error){response.completeExceptionally(error);}
      public void onCompleted(){}
     });
    requests.onNext(ServerReflectionRequest.newBuilder().setListServices("").build());
    requests.onCompleted();
    assertThat(response.get(3,TimeUnit.SECONDS).getListServicesResponse().getServiceList())
     .anyMatch(service->service.getName().equals("vigo.user.v1.UserService"));
   }finally{channel.shutdownNow();}
  }finally{lifecycle.stop();}
 }
 @SuppressWarnings("unchecked") @Test void onlyExactAuthUriSanPassesServiceIdentity()throws Exception{
  ServerCall<GetUserByIdRequest,UserAuthInfo> call=mock(ServerCall.class);ServerCallHandler<GetUserByIdRequest,UserAuthInfo> next=mock(ServerCallHandler.class);SSLSession session=mock(SSLSession.class);X509Certificate cert=mock(X509Certificate.class);
  when(call.getMethodDescriptor()).thenReturn(UserServiceGrpc.getGetUserByIdMethod());
  when(next.startCall(any(),any())).thenReturn(new ServerCall.Listener<>(){});
  when(call.getAttributes()).thenReturn(Attributes.newBuilder().set(Grpc.TRANSPORT_ATTR_SSL_SESSION,session).build());when(session.getPeerCertificates()).thenReturn(new java.security.cert.Certificate[]{cert});
  when(cert.getSubjectAlternativeNames()).thenReturn(List.of(List.of(6,"spiffe://vigo.local/service/other"),List.of(2,"auth")));
  var interceptor=new AuthServiceInterceptor(AUTH_URI,ORDER_URI,false,"","","");
  interceptor.interceptCall(call,new Metadata(),next);verifyNoInteractions(next);verify(call).close(argThat(s->s.getCode()==Status.Code.PERMISSION_DENIED),any());
  when(cert.getSubjectAlternativeNames()).thenReturn(List.of(List.of(6,"spiffe://vigo.local/service/auth")));
  interceptor.interceptCall(call,new Metadata(),next);verify(next).startCall(eq(call),any());verify(cert,times(2)).checkValidity();
 }

 @SuppressWarnings("unchecked")
 @ParameterizedTest
 @CsvSource({
   "true,  order, false, true,  true",
   "true,  auth,  false, true,  false",
   "true,  other, false, true,  false",
   "true,  order, false, false, false",
   "true,  order, true,  true,  false",
   "false, order, false, true,  false"
 })
 void activationRequiresConfiguredOrderMtlsIdentity(boolean activation, String service, boolean plaintext,
                                                     boolean orderConfigured, boolean allowed) throws Exception {
  ServerCall<Object, Object> call = mock(ServerCall.class);
  ServerCallHandler<Object, Object> next = mock(ServerCallHandler.class);
  doReturn(activation ? UserServiceGrpc.getActivatePlanSubscriptionMethod() : UserServiceGrpc.getGetUserByIdMethod())
    .when(call).getMethodDescriptor();
  var session = mock(SSLSession.class);
  var cert = mock(X509Certificate.class);
  when(call.getAttributes()).thenReturn(plaintext ? Attributes.EMPTY
    : Attributes.newBuilder().set(Grpc.TRANSPORT_ATTR_SSL_SESSION, session).build());
  when(session.getPeerCertificates()).thenReturn(new java.security.cert.Certificate[]{cert});
  when(cert.getSubjectAlternativeNames()).thenReturn(List.of(List.of(6, "spiffe://vigo.local/service/" + service)));
  when(next.startCall(any(), any())).thenReturn(new ServerCall.Listener<>() {});

  new AuthServiceInterceptor(AUTH_URI, orderConfigured ? ORDER_URI : "", plaintext, "", "", "")
    .interceptCall(call, new Metadata(), next);
  if (allowed) {
   verify(next).startCall(eq(call), any());
  } else {
   verifyNoInteractions(next);
   verify(call).close(argThat(status -> status.getCode() == Status.Code.PERMISSION_DENIED), any());
  }
 }

 @SuppressWarnings("unchecked")
 @ParameterizedTest
 @CsvSource({
   "auth, true", "order, false", "other, false",
   "172.18.0.10, true", "172.18.0.19, false", "172.18.0.20, false", "127.0.0.1, false"
 })
 void invitationRpcsRequireAuth(String caller, boolean allowed) throws Exception {
  boolean plaintext = Character.isDigit(caller.charAt(0));
  var attributes = Attributes.newBuilder();
  if (plaintext) {
   attributes.set(Grpc.TRANSPORT_ATTR_REMOTE_ADDR, new java.net.InetSocketAddress(caller, 50051));
  } else {
   var session = mock(SSLSession.class);
   var cert = mock(X509Certificate.class);
   when(session.getPeerCertificates()).thenReturn(new java.security.cert.Certificate[]{cert});
   when(cert.getSubjectAlternativeNames()).thenReturn(List.of(List.of(6, "spiffe://vigo.local/service/" + caller)));
   attributes.set(Grpc.TRANSPORT_ATTR_SSL_SESSION, session);
  }
  var interceptor = new AuthServiceInterceptor(AUTH_URI, ORDER_URI, plaintext, "auth", "172.18.0.19", "172.18.0.10");
  var headers = new Metadata();
  headers.put(Metadata.Key.of("user-agent", Metadata.ASCII_STRING_MARSHALLER), "auth");
  for (var method : List.of(UserServiceGrpc.getValidateAthleteInvitationMethod(),
                              UserServiceGrpc.getCompleteAthleteInvitationMethod())) {
   ServerCall<Object, Object> call = mock(ServerCall.class);
   ServerCallHandler<Object, Object> next = mock(ServerCallHandler.class);
   doReturn(method).when(call).getMethodDescriptor();
   when(call.getAttributes()).thenReturn(attributes.build());
   when(next.startCall(any(), any())).thenReturn(new ServerCall.Listener<>() {});
   interceptor.interceptCall(call, headers, next);
   if (allowed) {
    verify(next).startCall(call, headers);
   } else {
    verifyNoInteractions(next);
    verify(call).close(argThat(status -> status.getCode() == Status.Code.PERMISSION_DENIED), any());
   }
  }
 }
}
