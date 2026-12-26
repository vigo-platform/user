package ir.vigoapp.user.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Unified read access to program deliveries of both sources (FILE and DYNAMIC).
 * Backed by the V32 views: subscription_program_deliveries (every published
 * service revision) and subscription_current_program_deliveries (latest per service).
 */
@Repository
public class ProgramDeliveryRepository {
    private final JdbcTemplate db;

    public ProgramDeliveryRepository(JdbcTemplate db) {
        this.db = db;
    }

    public record LatestDelivery(int revision, String source, Instant publishedAt) { }

    public record ServiceDelivery(String service, String source, int revision, Instant publishedAt) { }

    /** Highest revision number across both sources, or empty when nothing was ever published. */
    public Optional<LatestDelivery> latest(long subscriptionId) {
        return db.query("""
                SELECT revision, source, published_at FROM subscription_program_deliveries
                 WHERE subscription_id = ? ORDER BY revision DESC LIMIT 1
                """, (rs, i) -> new LatestDelivery(rs.getInt("revision"), rs.getString("source"),
                instant(rs.getTimestamp("published_at"))), subscriptionId).stream().findFirst();
    }

    /** Current delivery per service across both sources. */
    public List<ServiceDelivery> current(long subscriptionId) {
        return db.query("""
                SELECT service_code, source, revision, published_at FROM subscription_current_program_deliveries
                 WHERE subscription_id = ? ORDER BY service_code
                """, (rs, i) -> new ServiceDelivery(rs.getString("service_code"), rs.getString("source"),
                rs.getInt("revision"), instant(rs.getTimestamp("published_at"))), subscriptionId);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
