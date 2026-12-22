package ir.vigoapp.user.api;

import ir.vigoapp.user.dto.Envelope;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;

/** JSON file mutations share the same 415 response. Multipart errors come from the streaming parser. */
public interface FileRequestErrors {
    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)
    default ResponseEntity<Envelope<Void>> unsupported() {
        return ResponseEntity.status(415).cacheControl(CacheControl.noStore())
                .body(Envelope.error("UNSUPPORTED_MEDIA_TYPE", "Expected application/json", "درخواست باید از نوع JSON باشد", null));
    }
}
