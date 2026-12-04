package ir.vigoapp.user.api;

import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.service.ProfileService;
import ir.vigoapp.user.service.storage.FileAccessService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Coach card and file access for the coach's own documents.
 *
 * <p>The public card is the only anonymous route here. It resolves the profile
 * image through Storage so the frontend never talks to Storage directly, and it
 * never exposes certificates, storage keys or internal metadata.
 */
@RestController
@RequestMapping("/api/v1")
public class CoachCardController {
    private final ProfileService profiles;
    private final FileAccessService files;

    public CoachCardController(ProfileService profiles, FileAccessService files) {
        this.profiles = profiles; this.files = files;
    }

    private static long id(Authentication a) { return Long.parseLong(a.getName()); }

    /** Public coach card: same visibility rules as the public profile, plus the image URL. */
    @GetMapping("/coaches/{coach_id}/card")
    public Envelope<?> card(@PathVariable @jakarta.validation.constraints.Positive long coach_id) {
        Map<String, Object> profile = new LinkedHashMap<>(profiles.publicCoach(coach_id));
        profile.put("profile_image_url", files.publicProfileImageUrl(coach_id));
        return Envelope.ok(profile);
    }

    /**
     * Uploads a profile image and links it to the caller's coach profile.
     *
     * <p>This is the browser-facing upload path. The bytes are forwarded to Storage
     * over the internal gRPC contract as PUBLIC/PROFILE_IMAGE, and only the returned
     * file reference is kept.
     */
    @PostMapping(value = "/coaches/me/profile-image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Envelope<?> uploadProfileImage(Authentication a,
                                          @RequestPart("file") MultipartFile file) {
        return Envelope.ok(files.uploadProfileImage(id(a), file));
    }

    /** Links an uploaded PUBLIC image to the caller's coach profile. */
    @PutMapping("/coaches/me/profile-image")
    public Envelope<?> setProfileImage(Authentication a, @Valid @RequestBody ProfileImage body) {
        files.setProfileImage(id(a), body.file_id());
        return Envelope.ok(Map.of("coach_id", id(a), "profile_image_file_id", body.file_id().toString()));
    }

    /**
     * Temporary link to one of the caller's own certificates. An arbitrary file id
     * is rejected: it must match a certificate of the caller's application.
     */
    @GetMapping("/coaches/me/certificates/{file_id}/download-url")
    public Envelope<?> certificateDownloadUrl(Authentication a, @PathVariable UUID file_id) {
        long caller = id(a);
        var role = Role.valueOf(currentRole(a));
        var link = files.ownCertificateLink(caller, role, file_id);
        return Envelope.ok(Map.of("file_id", file_id.toString(), "url", link.url(), "expires_at", link.expiresAt()));
    }

    private static String currentRole(Authentication a) {
        return a.getAuthorities().stream()
                .map(x -> x.getAuthority())
                .filter(x -> x.startsWith("ROLE_"))
                .map(x -> x.substring("ROLE_".length()))
                .findFirst().orElse("ATHLETE");
    }

    public record ProfileImage(@NotNull UUID file_id) { }
}
