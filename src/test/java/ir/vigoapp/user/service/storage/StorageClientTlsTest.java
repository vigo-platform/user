package ir.vigoapp.user.service.storage;

import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.StreamObserver;
import ir.vigoapp.contracts.storage.v1.FileMetadata;
import ir.vigoapp.contracts.storage.v1.FileMetadataResponse;
import ir.vigoapp.contracts.storage.v1.GetFileMetadataRequest;
import ir.vigoapp.contracts.storage.v1.StorageServiceGrpc;
import ir.vigoapp.user.support.StorageTestTls;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static ir.vigoapp.user.support.StorageTestTls.USER_IDENTITY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StorageClientTlsTest {
    @TempDir static Path directory;
    private static final String SETTINGS = "app.storage-grpc.";
    private static final UUID FILE = UUID.randomUUID();
    private static final AtomicInteger accepted = new AtomicInteger();
    private static StorageTestTls pki;
    private static StorageTestTls.Identity user;
    private static Server server;

    @BeforeAll
    static void start() throws Exception {
        pki = new StorageTestTls(directory);
        user = pki.clientIdentity("user", USER_IDENTITY);
        server = pki.startServer(pki.serverIdentity(), new StorageServiceGrpc.StorageServiceImplBase() {
            @Override
            public void getFileMetadata(GetFileMetadataRequest request, StreamObserver<FileMetadataResponse> response) {
                accepted.incrementAndGet();
                response.onNext(FileMetadataResponse.newBuilder()
                        .setFile(FileMetadata.newBuilder().setFileId(request.getFileId())).build());
                response.onCompleted();
            }
        });
    }

    @AfterAll
    static void stop() throws InterruptedException {
        if (server != null) server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void authenticatesTheServerAndExactUserIdentity() {
        var client = new StorageClient(environment(user));
        try {
            assertThat(client.metadata(FILE).getFileId()).isEqualTo(FILE.toString());
        } finally {
            client.shutdown();
        }
    }

    @Test
    void rejectsTrustedClientWithWrongUriSan() throws Exception {
        var other = pki.clientIdentity("other", USER_IDENTITY + "/other");
        assertRpcRejected(environment(other));
    }

    @Test
    void rejectsUntrustedServerIssuer() throws Exception {
        var other = new StorageTestTls(Files.createDirectory(directory.resolve("other-ca")));
        assertRpcRejected(environment(user).withProperty(SETTINGS + "trust-certificate", other.ca().toString()));
    }

    @Test
    void rejectsWrongServerHostname() {
        assertRpcRejected(environment(user).withProperty(SETTINGS + "host", "127.0.0.1"));
    }

    @Test
    void failsStartupForMissingOrUnreadableTlsMaterial() {
        for (String key : new String[]{"trust-certificate", "certificate", "private-key"}) {
            assertThatThrownBy(() -> new StorageClient(environment(user).withProperty(SETTINGS + key, "")))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining(SETTINGS + key);
        }
        assertThatThrownBy(() -> new StorageClient(environment(user)
                .withProperty(SETTINGS + "private-key", directory.resolve("absent.key").toString())))
                .isInstanceOf(IllegalStateException.class).hasMessage("Invalid Storage gRPC TLS material").hasNoCause();
    }

    @Test
    void rejectsExpiredLocalClientCertificate() throws Exception {
        var expired = pki.expiredClientIdentity();
        assertThatThrownBy(() -> new StorageClient(environment(expired)))
                .isInstanceOf(IllegalStateException.class).hasMessage("Invalid Storage gRPC TLS material");
    }

    @Test
    void serverRejectsConnectionWithoutClientCertificate() throws Exception {
        var tls = GrpcSslContexts.forClient().trustManager(pki.ca().toFile()).build();
        var channel = NettyChannelBuilder.forAddress("localhost", server.getPort()).sslContext(tls).build();
        int before = accepted.get();
        try {
            var stub = StorageServiceGrpc.newBlockingStub(channel).withDeadlineAfter(3, TimeUnit.SECONDS);
            assertThatThrownBy(() -> stub.getFileMetadata(GetFileMetadataRequest.getDefaultInstance()))
                    .isInstanceOfSatisfying(StatusRuntimeException.class,
                            e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
            assertThat(accepted.get()).isEqualTo(before);
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void plaintextAllowsLoopbackOrComposeStorageWithDevAlone() {
        var environment = new MockEnvironment().withProperty(SETTINGS + "plaintext", "true")
                .withProperty(SETTINGS + "host", "storage");
        assertThatThrownBy(() -> new StorageClient(environment)).isInstanceOf(IllegalStateException.class);
        environment.setActiveProfiles("dev", "prod");
        assertThatThrownBy(() -> new StorageClient(environment)).isInstanceOf(IllegalStateException.class);
        environment.setActiveProfiles("dev");
        new StorageClient(environment).shutdown();
        environment.setProperty(SETTINGS + "host", "storage.example.com");
        assertThatThrownBy(() -> new StorageClient(environment)).isInstanceOf(IllegalStateException.class);
        environment.setProperty(SETTINGS + "host", "127.0.0.1");
        new StorageClient(environment).shutdown();
    }

    private static MockEnvironment environment(StorageTestTls.Identity identity) {
        return new MockEnvironment().withProperty(SETTINGS + "host", "localhost")
                .withProperty(SETTINGS + "port", Integer.toString(server.getPort()))
                .withProperty(SETTINGS + "certificate", identity.certificate().toString())
                .withProperty(SETTINGS + "private-key", identity.key().toString())
                .withProperty(SETTINGS + "trust-certificate", pki.ca().toString());
    }

    private static void assertRpcRejected(MockEnvironment environment) {
        int before = accepted.get();
        var client = new StorageClient(environment);
        try {
            assertThatThrownBy(() -> client.metadata(FILE))
                    .isInstanceOfSatisfying(StorageClient.StorageUnavailableException.class,
                            e -> assertThat(e.status()).isEqualTo(503));
            assertThat(accepted.get()).isEqualTo(before);
        } finally {
            client.shutdown();
        }
    }
}
