package ir.vigoapp.user.service.plan;

import ir.vigoapp.user.domain.plan.subscription.SubscriptionStatus;
import ir.vigoapp.user.repository.PlanSubscriptionRepository.Delivery;
import java.time.Instant;
import java.util.List;

/** Shared by the two dashboards. Drafts are visible only to the coach. */
final class ProgramProgress {
    static final String LEGACY = "PROGRAM";

    private ProgramProgress() {}

    static List<String> codes(String csv) {
        return csv == null || csv.isBlank() ? List.of() : List.of(csv.split(","));
    }

    static List<String> required(String csv) {
        return csv == null || csv.isBlank() ? List.of(LEGACY) : codes(csv);
    }

    static String workflow(Delivery row, Instant now) {
        if (row.getStatus() != SubscriptionStatus.ACTIVE) return row.getStatus().name();
        if (row.getEndsAt() == null || !row.getEndsAt().isAfter(now)) return "EXPIRED";
        if (row.getStartsAt() == null || row.getStartsAt().isAfter(now)) return "SCHEDULED";
        if (row.getDelivered()) return "DELIVERED";
        if ("REQUIRED".equals(row.getBasicInfoStatus())) return "WAITING_FOR_BASIC_INFO";
        return switch (row.getAssessmentStatus()) {
            case "SCOPE_UNAVAILABLE" -> "ASSESSMENT_SCOPE_UNAVAILABLE";
            case "REQUIRED" -> "WAITING_FOR_ASSESSMENT";
            default -> "WAITING_FOR_PROGRAM";
        };
    }
}
