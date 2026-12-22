package ir.vigoapp.user.service.storage;

import com.google.protobuf.ByteString;
import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContext;
import io.grpc.stub.BlockingClientCall;
import ir.vigoapp.contracts.storage.v1.*;
import jakarta.annotation.PreDestroy;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Internal client for the Storage service.
 *
 * <p>User is the only business service that may call Storage on behalf of an end
 * user, and it does so <strong>after</strong> authorizing that user. Storage
 * itself performs no business authorization, so every method here must be
 * reached only from a flow that already checked ownership or subscription.
 *
 * <p>Plaintext is disabled by default and must be enabled explicitly for local runs;
 * production uses mutual TLS between services.
 */
@Component
public class StorageClient {
    private static final String SETTINGS = "app.storage-grpc.";
    private static final int UPLOAD_CHUNK_BYTES = 32 * 1024;

    private final ManagedChannel channel;
    private final StorageServiceGrpc.StorageServiceBlockingStub blocking;
    private final StorageServiceGrpc.StorageServiceBlockingV2Stub streaming;
    private final StorageServiceGrpc.StorageServiceStub async;
    private final Duration timeout;
    private final Duration uploadTimeout;

    public StorageClient(Environment environment) {
        String host = environment.getProperty(SETTINGS + "host", "127.0.0.1");
        int port = environment.getProperty(SETTINGS + "port", Integer.class, 9090);
        int timeoutMs = environment.getProperty(SETTINGS + "timeout-ms", Integer.class, 3000);
        int uploadTimeoutMs = environment.getProperty(SETTINGS + "upload-timeout-ms", Integer.class, 30_000);
        if (timeoutMs <= 0 || uploadTimeoutMs <= 0) {
            throw new IllegalArgumentException("Storage gRPC timeouts must be positive");
        }
        var builder = NettyChannelBuilder.forAddress(host, port)
                // An upload may have committed before a transport failure is reported.
                .disableRetry()
                .maxInboundMessageSize(1024 * 1024);
        if (environment.getProperty(SETTINGS + "plaintext", Boolean.class, false)) {
            boolean localStorage = "127.0.0.1".equals(host) || "::1".equals(host) || "storage".equals(host);
            if (!List.of(environment.getActiveProfiles()).equals(List.of("dev"))
                    || !localStorage) {
                throw new IllegalStateException("Plaintext Storage gRPC requires the dev profile alone and a loopback IP or the Compose host 'storage'");
            }
            builder.usePlaintext();
        } else {
            // Netty verifies the server certificate against the configured host.
            builder.sslContext(secureContext(environment));
        }
        channel = builder.build();
        blocking = StorageServiceGrpc.newBlockingStub(channel);
        streaming = StorageServiceGrpc.newBlockingV2Stub(channel);
        async = StorageServiceGrpc.newStub(channel);
        timeout = Duration.ofMillis(timeoutMs);
        uploadTimeout = Duration.ofMillis(uploadTimeoutMs);
    }

    private static SslContext secureContext(Environment environment) {
        File trust = requiredPem(environment, "trust-certificate");
        File certificate = requiredPem(environment, "certificate");
        File key = requiredPem(environment, "private-key");
        try (var input = Files.newInputStream(certificate.toPath())) {
            var chain = CertificateFactory.getInstance("X.509").generateCertificates(input);
            if (chain.isEmpty()) throw new IllegalStateException("Storage gRPC client certificate chain is empty");
            for (var member : chain) ((X509Certificate) member).checkValidity();
            return GrpcSslContexts.forClient().trustManager(trust).keyManager(certificate, key).build();
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            throw new IllegalStateException("Invalid Storage gRPC TLS material");
        }
    }

    private static File requiredPem(Environment environment, String name) {
        String path = environment.getProperty(SETTINGS + name, "");
        if (path.isBlank()) throw new IllegalStateException("Storage gRPC TLS requires " + SETTINGS + name);
        return new File(path);
    }

    /** Sends metadata followed by bounded chunks and waits for the final RPC status. */
    public FileMetadata upload(UploadMetadata metadata, InputStream input, long expectedSize) {
        var deadline = Deadline.after(uploadTimeout.toMillis(), TimeUnit.MILLISECONDS);
        var call = streaming.withDeadline(deadline).uploadFile();
        boolean completed = false;
        try {
            writeUpload(call, UploadFileRequest.newBuilder().setMetadata(metadata).build(), deadline);
            byte[] buffer = new byte[UPLOAD_CHUNK_BYTES];
            long sent = 0;
            int count;
            while ((count = input.readNBytes(buffer, 0, buffer.length)) > 0) {
                sent += count;
                if (sent > expectedSize) throw Status.INVALID_ARGUMENT.asException();
                writeUpload(call, UploadFileRequest.newBuilder()
                        .setChunk(ByteString.copyFrom(buffer, 0, count)).build(), deadline);
            }
            if (sent != expectedSize) throw Status.INVALID_ARGUMENT.asException();
            call.halfClose();
            var response = call.read(deadline.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS);
            if (response == null || !response.hasFile()
                    || call.read(deadline.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS) != null) {
                throw Status.INTERNAL.asException();
            }
            completed = true;
            return response.getFile();
        } catch (StatusException | StatusRuntimeException e) {
            // A transport-level RESOURCE_EXHAUSTED can mean an oversized reply after commit.
            var status = Status.fromThrowable(e);
            if (status.getCode() == Status.Code.INVALID_ARGUMENT) {
                if ("Unsupported file type".equals(status.getDescription())) {
                    throw new StorageUnavailableException("UNSUPPORTED_MEDIA_TYPE", "Unsupported file type", 415);
                }
                throw new StorageUnavailableException("INVALID_PROGRAM_FILE", "Invalid program file", 400);
            }
            if (status.getCode() == Status.Code.RESOURCE_EXHAUSTED
                    && "File exceeds the size limit".equals(status.getDescription())) {
                throw new StorageUnavailableException("PROGRAM_FILE_TOO_LARGE", "File exceeds the size limit", 413);
            }
            throw unavailable();
        } catch (IOException | TimeoutException e) {
            throw unavailable();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } finally {
            if (!completed) call.cancel("Program upload did not complete", null);
        }
    }

    private static void writeUpload(BlockingClientCall<UploadFileRequest, UploadFileResponse> call,
                                    UploadFileRequest request, Deadline deadline)
            throws InterruptedException, StatusException, TimeoutException {
        if (!call.write(request, deadline.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS)) {
            throw Status.INTERNAL.asException();
        }
    }

    private static StorageUnavailableException unavailable() {
        return new StorageUnavailableException("STORAGE_UNAVAILABLE", "Storage is temporarily unavailable", 503);
    }

    /**
     * Uploads one file on behalf of the authenticated owner.
     *
     * <p>Client-streaming: metadata first, then chunks. The owner id comes from the
     * caller's authenticated principal, never from the request, and the visibility
     * is decided by the calling flow. Storage validates the real bytes.
     */
    public FileMetadata upload(java.io.InputStream input, long ownerUserId,
                               FileVisibility visibility, FilePurpose purpose,
                               String originalFilename, String contentType) {
        var result = new java.util.concurrent.CompletableFuture<FileMetadata>();
        var request = async.withDeadlineAfter(timeout.toMillis() * 10, TimeUnit.MILLISECONDS)
                .uploadFile(new io.grpc.stub.StreamObserver<>() {
                    @Override public void onNext(UploadFileResponse value) { result.complete(value.getFile()); }
                    @Override public void onError(Throwable t) { result.completeExceptionally(t); }
                    @Override public void onCompleted() {
                        if (!result.isDone()) result.completeExceptionally(
                                new IllegalStateException("Storage returned no metadata"));
                    }
                });
        try (input) {
            request.onNext(UploadFileRequest.newBuilder().setMetadata(UploadMetadata.newBuilder()
                    .setOriginalFilename(originalFilename == null ? "" : originalFilename)
                    .setContentType(contentType == null ? "application/octet-stream" : contentType)
                    .setVisibility(visibility)
                    .setPurpose(purpose)
                    .setOwnerUserId(ownerUserId)).build());
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                request.onNext(UploadFileRequest.newBuilder()
                        .setChunk(com.google.protobuf.ByteString.copyFrom(buffer, 0, read)).build());
            }
            request.onCompleted();
            return result.get();
        } catch (java.io.IOException e) {
            request.onError(e);
            throw new StorageUnavailableException("STORAGE_UPLOAD_FAILED", "File could not be read", 400);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StorageUnavailableException("STORAGE_UNAVAILABLE", "Storage is temporarily unavailable", 503);
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof StatusRuntimeException status) throw translate(status);
            throw new StorageUnavailableException("STORAGE_UNAVAILABLE", "Storage is temporarily unavailable", 503);
        }
    }

    /** Only for an authorized, unpublished draft already marked DELETING by User. */
    public void deleteProgram(UUID fileId, long coachId) {
        try {
            var result = blocking.withDeadlineAfter(timeout.toMillis(), TimeUnit.MILLISECONDS)
                    .deleteFile(DeleteFileRequest.newBuilder().setFileId(fileId.toString()).setOwnerUserId(coachId).build());
            if (!fileId.toString().equals(result.getFileId()) || result.getStatus() != FileStatus.FILE_STATUS_DELETED) {
                throw unavailable();
            }
        } catch (StatusRuntimeException e) {
            // A retried deletion can arrive after Storage committed but the response was lost.
            if (e.getStatus().getCode() != Status.Code.NOT_FOUND) throw translate(e);
        }
    }

    public FileMetadata metadata(UUID fileId) {
        try {
            return blocking.withDeadlineAfter(timeout.toMillis(), TimeUnit.MILLISECONDS)
                    .getFileMetadata(GetFileMetadataRequest.newBuilder().setFileId(fileId.toString()).build())
                    .getFile();
        } catch (StatusRuntimeException e) {
            throw translate(e);
        }
    }

    /** Stable public link, only for a PUBLIC file. */
    public String publicUrl(UUID fileId) {
        try {
            return blocking.withDeadlineAfter(timeout.toMillis(), TimeUnit.MILLISECONDS)
                    .getPublicUrl(GetPublicUrlRequest.newBuilder().setFileId(fileId.toString()).build())
                    .getUrl();
        } catch (StatusRuntimeException e) {
            throw translate(e);
        }
    }

    /** Short-lived capability. Callers must have authorized the user already. */
    public TemporaryLink privateDownloadUrl(UUID fileId, Duration ttl) {
        try {
            var request = CreatePrivateDownloadUrlRequest.newBuilder().setFileId(fileId.toString());
            if (ttl != null && !ttl.isZero()) request.setTtlSeconds((int) Math.min(Integer.MAX_VALUE, ttl.getSeconds()));
            var response = blocking.withDeadlineAfter(timeout.toMillis(), TimeUnit.MILLISECONDS)
                    .createPrivateDownloadUrl(request.build());
            if (!fileId.toString().equals(response.getFileId())) {
                throw new StorageUnavailableException("STORAGE_INVALID_LINK", "Unexpected download file", 503);
            }
            return new TemporaryLink(response.getUrl(), response.getExpiresAt());
        } catch (StatusRuntimeException e) {
            throw translate(e);
        }
    }

    /** Fallback path when the backend cannot sign URLs. */
    public byte[] download(UUID fileId, long maxBytes) {
        try {
            Iterator<DownloadFileResponse> chunks = blocking.withDeadlineAfter(timeout.toMillis() * 10, TimeUnit.MILLISECONDS)
                    .downloadFile(DownloadFileRequest.newBuilder().setFileId(fileId.toString()).build());
            var out = new java.io.ByteArrayOutputStream();
            while (chunks.hasNext()) {
                byte[] chunk = chunks.next().getChunk().toByteArray();
                if (out.size() + chunk.length > maxBytes) throw new IllegalStateException("File exceeds transfer limit");
                out.write(chunk);
            }
            return out.toByteArray();
        } catch (StatusRuntimeException e) {
            throw translate(e);
        } catch (java.io.IOException e) {
            throw new StorageUnavailableException("STORAGE_UNAVAILABLE", "Storage is temporarily unavailable", 503);
        }
    }

    private RuntimeException translate(StatusRuntimeException e) {
        var code = e.getStatus().getCode();
        return switch (code) {
            case NOT_FOUND -> new StorageUnavailableException("STORAGE_NOT_FOUND", "File not found", 404);
            case INVALID_ARGUMENT -> new StorageUnavailableException("STORAGE_INVALID_REQUEST", "Invalid file reference", 400);
            case FAILED_PRECONDITION -> new StorageUnavailableException("STORAGE_PRECONDITION", "File cannot be used for this operation", 409);
            case UNIMPLEMENTED -> new StorageUnavailableException("STORAGE_UNSUPPORTED", "Signed links are unavailable", 503);
            default -> unavailable();
        };
    }

    @PreDestroy
    void shutdown() {
        channel.shutdown();
        try {
            if (!channel.awaitTermination(5, TimeUnit.SECONDS)) channel.shutdownNow();
        } catch (InterruptedException e) {
            channel.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public record TemporaryLink(String url, String expiresAt) { }

    /** Translatable failure raised by the storage boundary. */
    public static final class StorageUnavailableException extends RuntimeException {
        private final String code;
        private final int status;
        public StorageUnavailableException(String code, String message, int status) {
            super(message); this.code = code; this.status = status;
        }
        public String code() { return code; }
        public int status() { return status; }
    }
}
