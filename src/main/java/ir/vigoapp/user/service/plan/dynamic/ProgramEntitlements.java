package ir.vigoapp.user.service.plan.dynamic;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Allowed program kinds of a subscription. The purchase-time services snapshot
 * (plan_purchase_assessment_scopes) is authoritative; legacy purchases without a
 * snapshot fall back to the plan's current includes.
 */
@Service
public class ProgramEntitlements {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public ProgramEntitlements(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    public List<String> allowedKinds(long subscriptionId, long planId) {
        String snapshot = purchaseSnapshot(subscriptionId);
        if (snapshot == null) snapshot = assignmentSnapshot(subscriptionId);
        List<String> codes = snapshot != null ? parse(snapshot) : planIncludes(planId);
        var allowed = new ArrayList<String>();
        for (String kind : ProgramDocumentCodec.KIND_ORDER) {
            if (codes.contains(kind)) allowed.add(kind);
        }
        return allowed;
    }

    private String purchaseSnapshot(long subscriptionId) {
        return db.query("""
                SELECT scope.services::text
                  FROM plan_subscriptions s
                  JOIN plan_purchases p ON p.subscription_id = s.id AND p.order_id = s.order_id
                       AND p.athlete_id = s.athlete_id AND p.coach_id = s.coach_id AND p.plan_id = s.plan_id
                  JOIN plan_purchase_assessment_scopes scope ON scope.purchase_id = p.id
                 WHERE s.id = ? LIMIT 1
                """, (rs, i) -> rs.getString(1), subscriptionId).stream().findFirst().orElse(null);
    }

    private String assignmentSnapshot(long subscriptionId) {
        return db.query("""
                SELECT scope.services::text FROM plan_purchase_assessment_scopes scope
                 WHERE scope.subscription_id = ? LIMIT 1
                """, (rs, i) -> rs.getString(1), subscriptionId).stream().findFirst().orElse(null);
    }

    private List<String> planIncludes(long planId) {
        return db.query("""
                SELECT c.code FROM plan_include_catalog c
                  JOIN coach_plan_includes i ON i.include_id = c.id
                 WHERE i.plan_id = ? AND c.requires_program_file AND c.is_active
                 ORDER BY c.display_order, c.id
                """, (rs, i) -> rs.getString("code"), planId);
    }

    private List<String> parse(String servicesJson) {
        try {
            String[] values = json.readValue(servicesJson, String[].class);
            return values == null ? List.of() : Arrays.asList(values);
        } catch (RuntimeException malformed) {
            return List.of();
        }
    }
}
