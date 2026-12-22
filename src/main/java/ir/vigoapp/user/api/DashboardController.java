package ir.vigoapp.user.api;

import ir.vigoapp.user.dto.Dashboards;
import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.service.plan.DashboardService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class DashboardController {
    private final DashboardService dashboards;

    @GetMapping("/coaches/me/dashboard")
    @PreAuthorize("hasRole('COACH')")
    public ResponseEntity<Envelope<Dashboards.Coach>> coach(Authentication actor) {
        return response(dashboards.coach(Long.parseLong(actor.getName())));
    }

    @GetMapping("/users/me/dashboard")
    @PreAuthorize("hasRole('ATHLETE')")
    public ResponseEntity<Envelope<Dashboards.Athlete>> athlete(Authentication actor) {
        return response(dashboards.athlete(Long.parseLong(actor.getName())));
    }

    @GetMapping("/admin/dashboard")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Envelope<Dashboards.Admin>> admin() {
        return response(dashboards.admin());
    }

    private static <T> ResponseEntity<Envelope<T>> response(T data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Envelope.ok(data));
    }
}
