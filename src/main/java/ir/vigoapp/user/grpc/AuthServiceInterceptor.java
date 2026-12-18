package ir.vigoapp.user.grpc;

import io.grpc.*;
import io.grpc.netty.shaded.io.netty.util.NetUtil;
import ir.vigoapp.contracts.user.v1.UserServiceGrpc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.security.cert.X509Certificate;

/** Authorizes mTLS callers by RPC and exact URI SAN, with a development plaintext policy. */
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
    private final String devOrderPeerAddress;
    private final String devAuthPeer;

    public AuthServiceInterceptor(String authUri, String orderUri, boolean developmentPlaintext,
                                  String devAuthUserAgent, String devOrderPeerAddress, String devAuthPeer) {
        if (!devOrderPeerAddress.isEmpty() && !NetUtil.isValidIpV4Address(devOrderPeerAddress)) {
            throw new IllegalArgumentException("Development Order peer address must be a numeric IPv4 address");
        }
        this.authUri = authUri;
        this.orderUri = orderUri;
        this.developmentPlaintext = developmentPlaintext;
        this.devAuthUserAgent = devAuthUserAgent;
        this.devOrderPeerAddress = devOrderPeerAddress;
        this.devAuthPeer = devAuthPeer;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
                                                               ServerCallHandler<ReqT, RespT> next) {
        String method = call.getMethodDescriptor().getFullMethodName();
        boolean orderMethod = UserServiceGrpc.getActivatePlanSubscriptionMethod().getFullMethodName().equals(method);
        String requiredService = orderMethod ? "order" : "auth";
        boolean invitationMethod = UserServiceGrpc.getValidateAthleteInvitationMethod().getFullMethodName().equals(method)
                || UserServiceGrpc.getCompleteAthleteInvitationMethod().getFullMethodName().equals(method);
        if (developmentPlaintext && invitationMethod && matchesDevAuthPeer(call)) {
            return Contexts.interceptCall(Context.current().withValues(CALL, call,
                    CALLER_IDENTITY, "dev_network", CALLER_SERVICE, "auth"), call, headers, next);
        }
        if (developmentPlaintext && !orderMethod && !invitationMethod) {
            // Loopback client signatures are a development log hint only.
            boolean authHint = !devAuthUserAgent.isBlank() && devAuthUserAgent.equals(headers.get(USER_AGENT))
                    && call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR) instanceof InetSocketAddress peer
                    && peer.getAddress() != null && peer.getAddress().isLoopbackAddress();
            return Contexts.interceptCall(Context.current().withValues(CALL, call,
                    CALLER_IDENTITY, authHint ? "dev_inferred" : "unverified",
                    CALLER_SERVICE, authHint ? "auth" : "unverified"), call, headers, next);
        }

        if (developmentPlaintext && orderMethod && !devOrderPeerAddress.isEmpty()
                && call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR) instanceof InetSocketAddress peer
                && peer.getAddress() != null && peer.getAddress().isSiteLocalAddress()
                && devOrderPeerAddress.equals(peer.getAddress().getHostAddress())) {
            return Contexts.interceptCall(Context.current().withValues(CALL, call,
                    CALLER_IDENTITY, "dev_network", CALLER_SERVICE, "order"), call, headers, next);
        }

        String requiredUri = orderMethod ? orderUri : authUri;
        if (!developmentPlaintext && hasServiceIdentity(call, requiredUri)) {
            return Contexts.interceptCall(Context.current().withValues(CALL, call,
                    CALLER_IDENTITY, "mtls", CALLER_SERVICE, requiredService), call, headers, next);
        }

        String reason = developmentPlaintext ? requiredService + "_dev_peer_required" : requiredService + "_service_identity_required";
        var event = log.atWarn().addKeyValue("event", "grpc_access_denied").addKeyValue("result", "REJECTED")
                .addKeyValue("grpc_method", method).addKeyValue("grpc_status", Status.Code.PERMISSION_DENIED)
                .addKeyValue("caller_service", "unverified").addKeyValue("transport", developmentPlaintext ? "plaintext" : "mtls")
                .addKeyValue("reason", reason);
        if (call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR) instanceof InetSocketAddress peer) {
            event.addKeyValue("ip_address", peer.getHostString());
        }
        event.log("User gRPC request rejected by the service access policy.");
        String description = developmentPlaintext ? "Configured development " + requiredService + " peer required"
                : orderMethod ? "Order service identity required" : "Auth service identity required";
        call.close(Status.PERMISSION_DENIED.withDescription(description), new Metadata());
        return new ServerCall.Listener<>() {};
    }

    // Dev Compose uses the private Auth service address. Headers cannot establish identity.
    private boolean matchesDevAuthPeer(ServerCall<?, ?> call) {
        if (devAuthPeer.isBlank() || !(call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR)
                instanceof InetSocketAddress peer) || peer.isUnresolved()) return false;
        InetAddress address = peer.getAddress();
        if (!address.isSiteLocalAddress() || devOrderPeerAddress.equals(address.getHostAddress())) return false;
        try {
            return Arrays.asList(InetAddress.getAllByName(devAuthPeer)).contains(address);
        } catch (UnknownHostException e) {
            return false;
        }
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
