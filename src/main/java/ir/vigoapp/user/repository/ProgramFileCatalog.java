package ir.vigoapp.user.repository;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.dto.Views;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.FileStatus;
import ir.vigoapp.user.dto.plan.SubscriptionProgram.ProgramFile;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class ProgramFileCatalog {
    private static final String OWNED = """
             from subscription_program_files where coach_id = ? and subscription_id = ?
            """;
    private final JdbcTemplate db;
    private final PlanSubscriptionRepository subscriptions;

    public Views.Paged<ProgramFile> list(long coachId, long subscriptionId, int page, int size) {
        long count = db.queryForObject("select count(*)" + OWNED, Long.class, coachId, subscriptionId);
        var files = db.query("select *" + OWNED + """
                 order by coalesce(assigned_at, uploaded_at) desc, file_id desc limit ? offset ?
                """, (rs, i) -> new ProgramFile(rs.getObject("file_id", UUID.class),
                FileStatus.valueOf(rs.getString("file_status")), rs.getString("original_filename"),
                rs.getString("content_type"), rs.getObject("size_bytes", Long.class), instant(rs, "uploaded_at"),
                rs.getObject("revision", Integer.class), instant(rs, "assigned_at"), rs.getString("service_code")),
                coachId, subscriptionId, size, (long) page * size);
        return new Views.Paged<>(page, size, count, (int) Math.ceil((double) count / size), files);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var stamp = rs.getTimestamp(column);
        return stamp == null ? null : stamp.toInstant();
    }

    /** Called under the subscription write lock. Legacy files have no upload row. */
    public boolean isManagedDraft(long coachId, long subscriptionId, UUID fileId, String service) {
        var rows = db.queryForList("""
                select u.state, u.subscription_id, u.coach_id, f.revision, f.service_code
                from subscription_program_uploads u left join plan_file_assignments f on f.file_id = u.file_id
                where u.file_id = ?
                """, fileId);
        if (rows.isEmpty()) return false;
        var row = rows.getFirst();
        if (!"READY".equals(row.get("state")) || !Long.valueOf(subscriptionId).equals(row.get("subscription_id"))
                || !Long.valueOf(coachId).equals(row.get("coach_id")) || row.get("revision") != null) {
            throw ApiException.conflict("PROGRAM_FILE_ALREADY_ASSIGNED");
        }
        if (!service.equals(row.get("service_code")) && !"PROGRAM".equals(row.get("service_code"))) {
            throw new ApiException(409, "PROGRAM_SERVICE_MISMATCH", "Draft belongs to another service",
                    "فایل انتخاب‌شده برای خدمت دیگری بارگذاری شده است");
        }
        return true;
    }

    public void requireVisible(long coachId, long subscriptionId, UUID fileId) {
        if (db.queryForObject("select count(*)" + OWNED + "and file_id = ? and file_status <> 'DELETING'",
                Long.class, coachId, subscriptionId, fileId) != 1L) throw ApiException.notFound();
    }

    // Serialize with publication. Commit the tombstone before the RPC so an uncertain
    // Storage outcome can never leave a publishable draft. The same DELETE can resume.
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public boolean beginDelete(long coachId, long subscriptionId, UUID fileId) {
        subscriptions.findByIdAndCoachId(subscriptionId, coachId).orElseThrow(ApiException::notFound);
        var rows = db.queryForList("""
                select u.state, f.revision from subscription_program_uploads u
                join plan_file_assignments f on f.file_id = u.file_id and f.upload_subscription_id = u.subscription_id
                where u.coach_id = ? and u.subscription_id = ? and u.file_id = ?
                  and u.state in ('READY','DELETING','DELETED')
                """, coachId, subscriptionId, fileId);
        if (rows.isEmpty()) throw ApiException.notFound();
        var row = rows.getFirst();
        if (row.get("revision") != null) throw ApiException.conflict("PROGRAM_FILE_ALREADY_ASSIGNED");
        if ("DELETED".equals(row.get("state"))) return false;
        db.update("""
                update subscription_program_uploads set state = 'DELETING'
                where file_id = ? and state = 'READY'
                """, fileId);
        return true;
    }

    public void finishDelete(UUID fileId) {
        db.update("""
                update subscription_program_uploads set state = 'DELETED', original_filename = null, content_type = null
                where file_id = ? and state = 'DELETING'
                """, fileId);
    }
}
