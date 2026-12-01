package ir.vigoapp.user.support;

import io.grpc.BindableService;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Disposable credentials and the relevant Storage TLS/URI SAN policy for protocol tests. */
public final class StorageTestTls {
    public static final String USER_IDENTITY = "spiffe://vigo.test/service/user";

    private final Path directory;
    private final String password = UUID.randomUUID().toString();
    private final Path issuer;
    private final Path ca;

    public StorageTestTls(Path directory) throws Exception {
        this.directory = directory;
        this.issuer = directory.resolve("test-ca.p12");
        this.ca = directory.resolve("test-ca.pem");
        keytool("-genkeypair", "-alias", "issuer", "-keystore", issuer.toString(), "-keyalg", "EC",
                "-dname", "CN=Synthetic Storage Test CA", "-startdate", "-3d", "-validity", "30",
                "-ext", "BC:critical=ca:true", "-ext", "KU:critical=keyCertSign,cRLSign");
        keytool("-exportcert", "-alias", "issuer", "-keystore", issuer.toString(), "-rfc", "-file", ca.toString());
    }

    public Path ca() {
        return ca;
    }

    public Identity serverIdentity() throws Exception {
        return issue("server", "dns:localhost", "serverAuth", "-1d", "7");
    }

    public Identity clientIdentity(String name, String uri) throws Exception {
        return issue(name, "uri:" + uri, "clientAuth", "-1d", "7");
    }

    public Identity expiredClientIdentity() throws Exception {
        return issue("expired", "uri:" + USER_IDENTITY, "clientAuth", "-2d", "1");
    }

    public Server startServer(Identity identity, BindableService service) throws IOException {
        var sslContext = GrpcSslContexts.forServer(identity.certificate().toFile(), identity.key().toFile())
                .trustManager(ca.toFile()).clientAuth(ClientAuth.REQUIRE).build();
        return NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .sslContext(sslContext).maxInboundMessageSize(1024 * 1024)
                .addService(ServerInterceptors.intercept(service, new CallerIdentity()))
                .build().start();
    }

    private Identity issue(String name, String san, String usage, String start, String validity) throws Exception {
        Path store = directory.resolve(name + ".p12");
        Path request = directory.resolve(name + ".csr");
        Path certificate = directory.resolve(name + ".pem");
        Path key = directory.resolve(name + ".key");
        keytool("-genkeypair", "-alias", name, "-keystore", store.toString(), "-keyalg", "EC",
                "-dname", "CN=" + name, "-validity", "7");
        keytool("-certreq", "-alias", name, "-keystore", store.toString(), "-file", request.toString());
        keytool("-gencert", "-alias", "issuer", "-keystore", issuer.toString(), "-infile", request.toString(),
                "-outfile", certificate.toString(), "-rfc", "-startdate", start, "-validity", validity,
                "-ext", "SAN=" + san, "-ext", "KU:critical=digitalSignature", "-ext", "EKU=" + usage);
        var keys = KeyStore.getInstance(store.toFile(), password.toCharArray());
        var encoded = Base64.getMimeEncoder(64, new byte[]{'\n'})
                .encodeToString(keys.getKey(name, password.toCharArray()).getEncoded());
        Files.writeString(key, "-----BEGIN PRIVATE KEY-----\n" + encoded + "\n-----END PRIVATE KEY-----\n");
        return new Identity(certificate, key);
    }

    private void keytool(String... arguments) throws IOException, InterruptedException {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        var executable = Path.of(System.getProperty("java.home"), "bin", windows ? "keytool.exe" : "keytool");
        var command = new ArrayList<>(List.of(executable.toString(), "-storepass", password, "-storetype", "PKCS12"));
        command.addAll(List.of(arguments));
        Path output = directory.resolve("keytool.log");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("Synthetic keytool command timed out");
        }
        if (process.exitValue() != 0) throw new IOException(Files.readString(output));
    }

    public record Identity(Path certificate, Path key) { }

    private static final class CallerIdentity implements ServerInterceptor {
        @Override
        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
                                                                     ServerCallHandler<ReqT, RespT> next) {
            try {
                var tls = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
                var leaf = (X509Certificate) tls.getPeerCertificates()[0];
                leaf.checkValidity();
                if (leaf.getSubjectAlternativeNames().stream()
                        .anyMatch(san -> Integer.valueOf(6).equals(san.get(0)) && USER_IDENTITY.equals(san.get(1)))) {
                    return next.startCall(call, headers);
                }
            } catch (Exception ignored) {
                // The isolated service rejects all unverifiable clients.
            }
            call.close(Status.PERMISSION_DENIED, new Metadata());
            return new ServerCall.Listener<>() { };
        }
    }
}
