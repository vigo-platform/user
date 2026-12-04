package ir.vigoapp.user.grpc;

import io.grpc.*;
import ir.vigoapp.contracts.user.v1.UserServiceGrpc;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.security.cert.X509Certificate;

/** The client CA establishes trust; the RPC and exact URI SAN determine authorization. */
@RequiredArgsConstructor
public final class AuthServiceInterceptor implements ServerInterceptor {
    private static final Logger log = LoggerFactory.getLogger(AuthServiceInterceptor.class);
    private static final Metadata.Key<String> USER_AGENT = Metadata.Key.of("user-agent", Metadata.ASCII_STRING_MARSHALLER);
    static final Context.Key<ServerCall<?, ?>> CALL = Context.key("user-grpc-call");
    static final Context.Key<String> CALLER_IDENTITY = Context.key("user-grpc-caller-identity");
    static final Context.Key<String> CALLER_SERVICE = Context.key("user-grpc-caller-service");

    private final String authUri;
    private final String orderUri;
    private final boolean developmentPlaintext;
    private final String devAuthUserAgent;

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
                                                               ServerCallHandler<ReqT, RespT> next) {
        String method = call.getMethodDescriptor().getFullMethodName();
        boolean orderMethod = UserServiceGrpc.getActivatePlanSubscriptionMethod().getFullMethodName().equals(method);
        String requiredService = orderMethod ? "order" : "auth";
        if (developmentPlaintext && !orderMethod) {
            // Loopback client signatures are a development log hint only.
            boolean authHint = !devAuthUserAgent.isBlank() && devAuthUserAgent.equals(headers.get(USER_AGENT))
                    && call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR) instanceof InetSocketAddress peer
                    && peer.getAddress() != null && peer.getAddress().isLoopbackAddress();
            return Contexts.interceptCall(Context.current().withValues(CALL, call,
                    CALLER_IDENTITY, authHint ? "dev_inferred" : "unverified",
                    CALLER_SERVICE, authHint ? "auth" : "unverified"), call, headers, next);
        }

        String requiredUri = orderMethod ? orderUri : authUri;
        if (!developmentPlaintext && hasServiceIdentity(call, requiredUri)) {
            return Contexts.interceptCall(Context.current().withValues(CALL, call,
                    CALLER_IDENTITY, "mtls", CALLER_SERVICE, requiredService), call, headers, next);
        }

        var event = log.atWarn().addKeyValue("event", "grpc_access_denied").addKeyValue("result", "REJECTED")
                .addKeyValue("grpc_method", method).addKeyValue("grpc_status", Status.Code.PERMISSION_DENIED)
                .addKeyValue("caller_service", "unverified").addKeyValue("transport", developmentPlaintext ? "plaintext" : "mtls")
                .addKeyValue("reason", requiredService + "_service_identity_required");
        if (call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR) instanceof InetSocketAddress peer) {
            event.addKeyValue("ip_address", peer.getHostString());
        }
        event.log("User gRPC request rejected because the required service identity could not be verified.");
        call.close(Status.PERMISSION_DENIED.withDescription(orderMethod ? "Order service identity required" : "Auth service identity required"),
                new Metadata());
        return new ServerCall.Listener<>() {};
    }

    private boolean hasServiceIdentity(ServerCall<?, ?> call, String requiredUri) {
        var session = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
        if (session == null || requiredUri.isBlank()) return false;
        try {
            var certificate = (X509Certificate) session.getPeerCertificates()[0];
            certificate.checkValidity();
            var sans = certificate.getSubjectAlternativeNames();
            return sans != null && sans.stream().anyMatch(san -> Integer.valueOf(6).equals(san.get(0)) && requiredUri.equals(san.get(1)));
        } catch (Exception e) {
            return false;
        }
    }
}
