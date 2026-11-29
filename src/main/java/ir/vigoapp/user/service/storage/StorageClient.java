package ir.vigoapp.user.service.storage;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import ir.vigoapp.contracts.storage.v1.*;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Iterator;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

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
    private final ManagedChannel channel;
    private final StorageServiceGrpc.StorageServiceBlockingStub blocking;
    private final Duration timeout;

    public StorageClient(@Value("${app.storage-grpc.host:127.0.0.1}") String host,
                         @Value("${app.storage-grpc.port:9090}") int port,
                         @Value("${app.storage-grpc.timeout-ms:3000}") long timeoutMs,
                         @Value("${app.storage-grpc.plaintext:false}") boolean plaintext) {
        if (timeoutMs <= 0) throw new IllegalArgumentException("Storage gRPC timeout must be positive");
        var builder = ManagedChannelBuilder.forAddress(host, port)
                .enableRetry()
                .maxInboundMessageSize(1024 * 1024);
        channel = (plaintext ? builder.usePlaintext() : builder.useTransportSecurity()).build();
        blocking = StorageServiceGrpc.newBlockingStub(channel);
        timeout = Duration.ofMillis(timeoutMs);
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
            default -> new StorageUnavailableException("STORAGE_UNAVAILABLE", "Storage is temporarily unavailable", 503);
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
