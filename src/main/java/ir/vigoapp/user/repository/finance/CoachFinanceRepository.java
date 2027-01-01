package ir.vigoapp.user.repository.finance;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.dto.finance.CoachFinance.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Repository
public class CoachFinanceRepository {
    private final NamedParameterJdbcTemplate jdbc;

    public CoachFinanceRepository(JdbcTemplate template) {
        jdbc = new NamedParameterJdbcTemplate(template);
    }

    private static final String AGGREGATES = """
            coalesce(sum(amount) FILTER (WHERE manual_type = 'MANUAL_ENTRY' AND status = 'RECORDED'), 0)
                + coalesce(sum(amount) FILTER (WHERE settlement_kind = 'REAL'), 0) AS received,
            coalesce(sum(amount) FILTER (WHERE manual_type = 'MANUAL_ENTRY'), 0) AS manual_gross,
            coalesce(sum(amount) FILTER (WHERE manual_type = 'MANUAL_ENTRY' AND status = 'REVERSED'), 0) AS manual_reversed,
            coalesce(sum(amount) FILTER (WHERE manual_type = 'MANUAL_ENTRY' AND status = 'RECORDED'), 0) AS manual_net,
            coalesce(sum(amount) FILTER (WHERE settlement_kind = 'REAL'), 0) AS vigo_real,
            coalesce(sum(amount) FILTER (WHERE settlement_kind = 'TEST'), 0) AS vigo_test,
            coalesce(sum(amount) FILTER (WHERE settlement_kind = 'UNKNOWN'), 0) AS vigo_unknown,
            count(*) AS payment_count,
            coalesce(sum(amount) FILTER (WHERE manual_type = 'PLAN_ASSIGNMENT'), 0) AS assignment_amount,
            coalesce(sum(amount) FILTER (WHERE manual_type = 'PLAN_ASSIGNMENT' OR
                (manual_type = 'MANUAL_ENTRY' AND status = 'RECORDED')), 0) AS manual_accounting,
            count(*) FILTER (WHERE manual_type = 'PLAN_ASSIGNMENT') AS assignment_count,
            count(*) FILTER (WHERE manual_type = 'MANUAL_ENTRY') AS manual_entry_count
            """;

    public void requireCoach(long coach, boolean lock) {
        // Serialize receipt writes per coach. NO KEY UPDATE is compatible with foreign-key references.
        var ids = jdbc.queryForList("""
                SELECT user_id FROM coach_profiles WHERE user_id = :coach AND status = 'APPROVED'
                """ + (lock ? " FOR NO KEY UPDATE" : ""), Map.of("coach", coach), Long.class);
        if (ids.isEmpty()) throw ApiException.forbidden();
    }

    public void requireRoster(long coach, long roster, boolean active) {
        var ids = jdbc.queryForList("""
                SELECT id FROM coach_athletes WHERE coach_id = :coach AND id = :roster
                """ + (active ? " AND archived_at IS NULL FOR NO KEY UPDATE" : ""),
                Map.of("coach", coach, "roster", roster), Long.class);
        if (ids.isEmpty()) throw ApiException.notFound();
    }

    public boolean supportsTimezone(String timezone) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM pg_timezone_names WHERE name = :timezone)",
                Map.of("timezone", timezone), Boolean.class));
    }

    private record Selection(String from, MapSqlParameterSource parameters) {}

    private static Selection select(long coach, Filter filter) {
        var params = new MapSqlParameterSource("coach", coach)
                .addValue("from", Timestamp.from(ceilMicros(filter.from()))).addValue("to", Timestamp.from(ceilMicros(filter.to())));
        var sql = new StringBuilder(" FROM coach_finance_records WHERE coach_id = :coach AND paid_at >= :from AND paid_at < :to");
        if (filter.source() != Source.ALL) condition(sql, params, "source", filter.source().name());
        if (filter.manualType() != null) condition(sql, params, "manual_type", filter.manualType().name());
        if (filter.planId() != null) condition(sql, params, "plan_id", filter.planId());
        if (filter.coachAthleteId() != null) condition(sql, params, "coach_athlete_id", filter.coachAthleteId());
        if (filter.method() != null) condition(sql, params, "method", filter.method().name());
        if (filter.status() != null) condition(sql, params, "status", filter.status().name());
        if (filter.settlementKind() != null) condition(sql, params, "settlement_kind", filter.settlementKind().name());
        return new Selection(sql.toString(), params);
    }

    // PostgreSQL timestamptz stores microseconds. Ceil both half-open bounds
    // so sub-microsecond request instants cannot admit/exclude a row by rounding.
    private static Instant ceilMicros(Instant value) {
        Instant floor = value.truncatedTo(ChronoUnit.MICROS);
        return floor.equals(value) ? floor : floor.plus(1, ChronoUnit.MICROS);
    }

    private static void condition(StringBuilder sql, MapSqlParameterSource params, String column, Object value) {
        sql.append(" AND ").append(column).append(" = :").append(column);
        params.addValue(column, value);
    }

    public Measures summary(long coach, Filter filter) {
        var query = select(coach, filter);
        return jdbc.queryForObject("SELECT " + AGGREGATES + query.from(), query.parameters(), (r, n) -> measures(r));
    }

    public Map<LocalDate, Measures> timeline(long coach, Filter filter) {
        var query = select(coach, filter);
        query.parameters().addValue("timezone", filter.timezone());
        String local = "timezone(:timezone, paid_at)";
        String bucket = switch (filter.granularity()) {
            case DAY -> "date_trunc('day', " + local + ")";
            case WEEK -> {
                query.parameters().addValue("weekShift", filter.weekStartsOn().getValue() - 1);
                String shift = "(CAST(:weekShift AS integer) * interval '1 day')";
                yield "date_trunc('week', " + local + " - " + shift + ") + " + shift;
            }
            case MONTH -> "date_trunc('month', " + local + ")";
            case QUARTER -> "date_trunc('quarter', " + local + ")";
        };
        return jdbc.query("SELECT (" + bucket + ")::date AS bucket, " + AGGREGATES + query.from()
                + " GROUP BY 1 ORDER BY 1", query.parameters(), rs -> {
            Map<LocalDate, Measures> result = new HashMap<>();
            while (rs.next()) result.put(rs.getObject("bucket", LocalDate.class), measures(rs));
            return result;
        });
    }

    public Page<Payment> payments(long coach, Filter filter, long count) {
        var query = select(coach, filter);
        var page = page(filter.page(), filter.size(), count);
        String sort = switch (filter.paymentSort()) {
            case NEWEST -> "paid_at DESC";
            case OLDEST -> "paid_at ASC";
            case AMOUNT_DESC -> "amount DESC, paid_at DESC";
            case AMOUNT_ASC -> "amount ASC, paid_at DESC";
        };
        var rows = jdbc.query("SELECT *" + query.from() + " ORDER BY " + sort
                        + ", source ASC, id DESC, manual_type ASC NULLS LAST LIMIT :limit OFFSET :offset",
                pagination(query.parameters(), page), (r, n) -> payment(r));
        return new Page<>(rows, page.page(), page.size(), count, page.totalPages());
    }

    public Page<AthleteGroup> athletes(long coach, Filter filter) {
        var query = select(coach, filter);
        // Roster and user IDs are separate namespaces; a linked roster is the canonical identity.
        String grouping = " GROUP BY coach_athlete_id, athlete_id, athlete_name";
        long count = jdbc.queryForObject("SELECT count(*) FROM (SELECT 1" + query.from()
                + grouping + ") athlete_groups", query.parameters(), Long.class);
        var page = page(filter.athletePage(), filter.athleteSize(), count);
        String sort = switch (filter.athleteSort()) {
            case RECEIVED_DESC -> "received DESC";
            case RECEIVED_ASC -> "received ASC";
            case MANUAL_ACCOUNTING_DESC -> "manual_accounting DESC";
            case COUNT_DESC -> "payment_count DESC";
        };
        var rows = jdbc.query("SELECT coach_athlete_id, athlete_id, athlete_name, " + AGGREGATES + query.from() + grouping
                        + " ORDER BY " + sort + ", coach_athlete_id ASC NULLS LAST, athlete_id ASC NULLS LAST LIMIT :limit OFFSET :offset",
                pagination(query.parameters(), page), (r, n) -> new AthleteGroup(r.getObject("coach_athlete_id", Long.class),
                        r.getObject("athlete_id", Long.class), r.getString("athlete_name"), measures(r)));
        return new Page<>(rows, page.page(), page.size(), count, page.totalPages());
    }

    private static Page<Void> page(int requested, int size, long count) {
        long totalPages = count / size + (count % size == 0 ? 0 : 1);
        int page = (int) Math.min(requested, Math.max(0, totalPages - 1));
        return new Page<>(List.of(), page, size, count, totalPages);
    }

    private static MapSqlParameterSource pagination(MapSqlParameterSource params, Page<?> page) {
        return params.addValue("limit", page.size()).addValue("offset", (long) page.page() * page.size());
    }

    private static Measures measures(ResultSet r) throws SQLException {
        return new Measures(amount(r, "received"), amount(r, "manual_gross"), amount(r, "manual_reversed"),
                amount(r, "manual_net"), amount(r, "vigo_real"), amount(r, "vigo_test"),
                amount(r, "vigo_unknown"), r.getLong("payment_count"), amount(r, "assignment_amount"),
                amount(r, "manual_accounting"), r.getLong("assignment_count"), r.getLong("manual_entry_count"));
    }

    private static String amount(ResultSet r, String field) throws SQLException {
        return r.getBigDecimal(field).toBigIntegerExact().toString();
    }

    private static Instant instant(ResultSet r, String field) throws SQLException {
        var timestamp = r.getTimestamp(field);
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static Payment payment(ResultSet r) throws SQLException {
        var source = Source.valueOf(r.getString("source"));
        var method = Method.valueOf(r.getString("method"));
        var status = Status.valueOf(r.getString("status"));
        long id = r.getLong("id");
        var roster = r.getObject("coach_athlete_id", Long.class);
        var athlete = r.getObject("athlete_id", Long.class);
        String name = r.getString("athlete_name"), amount = amount(r, "amount"), currency = r.getString("currency");
        var paid = instant(r, "paid_at");
        if (source == Source.MANUAL) {
            if (ManualType.PLAN_ASSIGNMENT.name().equals(r.getString("manual_type"))) {
                return new AssignmentPayment(id, source, roster, athlete, name, amount, currency, method, status, paid,
                        r.getLong("subscription_id"), new Plan(r.getLong("plan_id"), r.getString("plan_title")), r.getString("note"));
            }
            return new ManualPayment(id, source, roster, athlete, name, amount, currency, method, paid,
                    instant(r, "created_at"), status, r.getString("note"), instant(r, "reversed_at"), r.getString("reversal_reason"));
        }
        return new VigoPayment(id, source, roster, athlete, name, amount, currency, method, paid, status,
                SettlementKind.valueOf(r.getString("settlement_kind")), new Plan(r.getLong("plan_id"), r.getString("plan_title")),
                r.getString("activation_status"));
    }

    public record ReceiptKeys(long id, UUID reversalKey) {}

    public Optional<ReceiptKeys> byCreateKey(long coach, UUID key) {
        return receiptKeys("idempotency_key", coach, key);
    }

    public Optional<ReceiptKeys> byReverseKey(long coach, UUID key) {
        return receiptKeys("reversal_key", coach, key);
    }

    private Optional<ReceiptKeys> receiptKeys(String column, long coach, UUID key) {
        return jdbc.query("SELECT id, reversal_key FROM coach_manual_receipts WHERE coach_id = :coach AND " + column + " = :key",
                Map.of("coach", coach, "key", key), (r, n) -> new ReceiptKeys(r.getLong("id"), r.getObject("reversal_key", UUID.class)))
                .stream().findFirst();
    }

    public ManualPayment manual(long coach, long id) {
        return jdbc.query("SELECT * FROM coach_finance_records WHERE coach_id = :coach AND manual_type = 'MANUAL_ENTRY' AND id = :id",
                Map.of("coach", coach, "id", id), (r, n) -> (ManualPayment) payment(r))
                .stream().findFirst().orElseThrow(ApiException::notFound);
    }

    public long insert(long coach, CreateManual request, Instant paidAt, Instant now, String note) {
        return jdbc.queryForObject("""
                INSERT INTO coach_manual_receipts(coach_id, coach_athlete_id, amount, currency, method,
                    paid_at, created_at, note, idempotency_key)
                VALUES (:coach, :roster, :amount, :currency, :method, :paid, :now, :note, :key)
                RETURNING id
                """, new MapSqlParameterSource("coach", coach).addValue("roster", request.coachAthleteId())
                .addValue("amount", request.amount().longValueExact()).addValue("currency", request.currency())
                .addValue("method", request.method().name()).addValue("paid", Timestamp.from(paidAt))
                .addValue("now", Timestamp.from(now)).addValue("note", note).addValue("key", request.idempotencyKey()), Long.class);
    }

    public void reverse(long coach, long id, Instant now, String reason, UUID key) {
        int changed = jdbc.update("""
                UPDATE coach_manual_receipts SET reversed_at = :now, reversal_reason = :reason,
                    reversal_key = :key, reversed_by = :coach
                WHERE coach_id = :coach AND id = :id AND reversed_at IS NULL
                """, Map.of("coach", coach, "id", id, "now", Timestamp.from(now), "reason", reason, "key", key));
        if (changed != 1) throw ApiException.conflict("PAYMENT_ALREADY_REVERSED");
    }
}
