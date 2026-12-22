package ir.vigoapp.user.service.storage;

import ir.vigoapp.user.api.ApiException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;

/** Bounds both the requested lifetime and the link actually returned by Storage. */
public final class PrivateFileLinks {
    private PrivateFileLinks() { }

    public static Duration lifetime(Instant end) {
        long seconds = end == null ? 600 : Math.min(600, Duration.between(Instant.now(), end).toSeconds());
        if (seconds < 1) throw inactiveSubscription();
        return Duration.ofSeconds(seconds);
    }

    public static ApiException inactiveSubscription() {
        return new ApiException(403, "SUBSCRIPTION_NOT_ACTIVE", "Subscription is not active", "اشتراک فعال نیست");
    }

    public static void validate(StorageClient.TemporaryLink link, Instant end, Instant maxExpiry) {
        if (link.url() != null && link.expiresAt() != null) {
            try {
                URI uri = URI.create(link.url());
                Instant expiry = Instant.parse(link.expiresAt());
                if (("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                        && uri.getHost() != null && uri.getUserInfo() == null && uri.getFragment() == null
                        && expiry.isAfter(Instant.now()) && (end == null || !expiry.isAfter(end))
                        && !expiry.isAfter(maxExpiry)) return;
            } catch (DateTimeParseException | IllegalArgumentException ignored) {
                // Do not echo malformed bearer URLs.
            }
        }
        throw new ApiException(503, "STORAGE_INVALID_LINK", "Storage returned an invalid download link",
                "لینک دانلود اعلام‌شده توسط سرویس ذخیره‌سازی نامعتبر است");
    }
}
