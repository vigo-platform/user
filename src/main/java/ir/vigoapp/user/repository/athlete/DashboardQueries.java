package ir.vigoapp.user.repository.athlete;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.athlete.*;
import ir.vigoapp.user.dto.Views.Paged;
import ir.vigoapp.user.dto.athlete.Athletes.Athlete;
import ir.vigoapp.user.dto.athlete.Athletes.Invitation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Project the same identity and effective status for detail, search, counts and lists. */
@Repository
public class DashboardQueries {
    private static final String IDENTITY = """
            CASE WHEN a.user_id IS NULL THEN a.first_name ELSE coalesce(u.first_name, u.display_name) END AS first_name,
            CASE WHEN a.user_id IS NULL THEN a.last_name ELSE u.last_name END AS last_name,
            CASE WHEN a.user_id IS NULL THEN a.phone_number WHEN u.phone_verified THEN u.phone END AS phone_number,
            """;

    private static final String ROSTER = """
            SELECT a.id, a.id AS athlete_id, a.user_id, a.description, a.source, a.created_at,
                   (a.archived_at IS NOT NULL) AS archived,
            """ + IDENTITY + """
                   CASE WHEN a.user_id IS NULL THEN a.email WHEN u.email_verified THEN u.email END AS email,
                   CASE WHEN a.user_id IS NOT NULL THEN 'CONNECTED'
                        WHEN i.status = 'PENDING' AND i.expires_at > CURRENT_TIMESTAMP THEN 'INVITED'
                        WHEN i.status IN ('EXPIRED', 'PENDING') THEN 'INVITATION_EXPIRED'
                        WHEN i.status = 'REVOKED' THEN 'INVITATION_REVOKED'
                        ELSE 'MANUAL' END AS status
            FROM coach_athletes a
            LEFT JOIN users u ON u.id = a.user_id
            LEFT JOIN athlete_invitations i ON i.id = (
                SELECT max(h.id) FROM athlete_invitations h WHERE h.athlete_id = a.id)
            WHERE a.coach_id = :coach
            """;

    private static final String INVITATIONS = """
            SELECT i.id, i.athlete_id, i.email, i.expires_at, i.created_at,
            """ + IDENTITY + """
                   CASE WHEN i.status = 'PENDING' AND i.expires_at <= CURRENT_TIMESTAMP THEN 'EXPIRED'
                        ELSE i.status END AS status
            FROM athlete_invitations i JOIN coach_athletes a ON a.id = i.athlete_id
            LEFT JOIN users u ON u.id = a.user_id
            WHERE a.coach_id = :coach
            """;

    private final JdbcClient jdbc;

    public DashboardQueries(JdbcTemplate jdbc) {
        this.jdbc = JdbcClient.create(jdbc);
    }

    public Athlete athlete(long coach, long id) {
        return jdbc.sql(ROSTER + " AND a.id = :id").param("coach", coach).param("id", id)
                .query(DashboardQueries::athleteRow).optional().orElseThrow(ApiException::notFound);
    }

    public Invitation invitation(long coach, long id, String issuedCode) {
        return jdbc.sql(INVITATIONS + " AND i.id = :id").param("coach", coach).param("id", id)
                .query((rs, n) -> invitationRow(rs, issuedCode)).optional().orElseThrow(ApiException::notFound);
    }

    public Paged<Athlete> athletes(long coach, Page page, AthleteSource source, AthleteStatus status, boolean archived) {
        var filters = new HashMap<String, Object>();
        filters.put("archived", archived);
        if (source != null) filters.put("source", source.name());
        if (status != null) filters.put("status", status.name());
        return list(ROSTER, coach, page, filters, DashboardQueries::athleteRow);
    }

    public Paged<Invitation> invitations(long coach, Page page, Long athleteId, InvitationStatus status) {
        var filters = new HashMap<String, Object>();
        if (athleteId != null) filters.put("athlete_id", athleteId);
        if (status != null) filters.put("status", status.name());
        return list(INVITATIONS, coach, page, filters, (rs, n) -> invitationRow(rs, null));
    }

    public record Page(int page, int size, String sort, String q) {
        public Page {
            if (page < 0 || size < 1 || size > 100 || q != null && q.length() > 254)
                throw new IllegalArgumentException();
        }

        String order() {
            return switch (sort) {
                case "createdAt,desc" -> "created_at DESC, id DESC";
                case "createdAt,asc" -> "created_at ASC, id ASC";
                case "id,desc" -> "id DESC";
                case "id,asc" -> "id ASC";
                default -> throw new IllegalArgumentException();
            };
        }
    }

    private <T> Paged<T> list(String projection, long coach, Page page, Map<String, Object> filters, RowMapper<T> mapper) {
        String order = page.order();
        var sql = new StringBuilder(" FROM (").append(projection).append(") d WHERE 1=1");
        filters.keySet().forEach(key -> sql.append(" AND ").append(key).append(" = :").append(key));
        filters.put("coach", coach);
        if (page.q() != null && !page.q().isBlank()) {
            String term = page.q().strip().toLowerCase(Locale.ROOT);
            sql.append("""
                     AND (lower(concat(first_name, ' ', last_name)) LIKE :term ESCAPE '!'
                          OR lower(email) LIKE :term ESCAPE '!' OR phone_number LIKE :term ESCAPE '!'
                          OR athlete_id = :exactId)
                    """);
            filters.put("term", "%" + term.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
            filters.put("exactId", exactId(term));
        }
        long count = jdbc.sql("SELECT count(*)" + sql).params(filters).query(Long.class).single();
        var result = jdbc.sql("SELECT *" + sql + " ORDER BY " + order + " LIMIT :limit OFFSET :offset")
                .params(filters).param("limit", page.size()).param("offset", (long) page.page() * page.size())
                .query(mapper).list();
        return new Paged<>(page.page(), page.size(), count, (int) Math.ceilDiv(count, page.size()), result);
    }

    private static long exactId(String term) {
        if (!term.matches("[0-9]{1,19}")) return -1;
        try { return Long.parseLong(term); }
        catch (NumberFormatException ignored) { return -1; }
    }

    private static Athlete athleteRow(ResultSet rs, int index) throws SQLException {
        return new Athlete(rs.getLong("id"), rs.getObject("user_id", Long.class), rs.getString("first_name"),
                rs.getString("last_name"), rs.getString("email"), rs.getString("phone_number"),
                rs.getString("description"), AthleteSource.valueOf(rs.getString("source")),
                AthleteStatus.valueOf(rs.getString("status")), rs.getBoolean("archived"),
                rs.getTimestamp("created_at").toInstant());
    }

    private static Invitation invitationRow(ResultSet rs, String code) throws SQLException {
        return new Invitation(rs.getLong("id"), rs.getLong("athlete_id"), rs.getString("first_name"),
                rs.getString("last_name"), rs.getString("email"), rs.getString("phone_number"),
                InvitationStatus.valueOf(rs.getString("status")), rs.getTimestamp("expires_at").toInstant(),
                rs.getTimestamp("created_at").toInstant(), code);
    }
}
