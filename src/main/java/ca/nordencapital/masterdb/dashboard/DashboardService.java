package ca.nordencapital.masterdb.dashboard;

import ca.nordencapital.masterdb.auth.AuthProperties;
import ca.nordencapital.masterdb.backups.BackupStatusReader;
import ca.nordencapital.masterdb.backups.BackupViews;
import ca.nordencapital.masterdb.workspace.WorkspaceRef;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Counts for the dashboard, straight from the database. Users, sessions and
 * activity are shared; lists and validation are counted for the current
 * workspace only.
 *
 * The last backup comes from the status file the VPS writes (mounted
 * read-only, see backups/BackupStatusReader) and is only shown to the Owner:
 * backups are Administration. Unknown (no file yet) = left out.
 */
@Service
public class DashboardService {

    /** Every user status, so a status nobody has still shows as 0. */
    private static final String[] STATUSES = {"ACTIVE", "INVITED", "DISABLED"};

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Duration idleTimeout;
    private final BackupStatusReader backups;

    public DashboardService(JdbcTemplate jdbc, Clock clock, AuthProperties auth, BackupStatusReader backups) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.idleTimeout = auth.session().idleTimeout();
        this.backups = backups;
    }

    /** {@code lastBackup}: Owner only, and only once the VPS has written a backup state. */
    public record Summary(Instant generatedAt, Users users, long openSessions, Activity activity,
            LastBackup lastBackup, WorkspaceNumbers workspace) {
    }

    /**
     * The current workspace's own numbers (null, so left out, when the sign-in has no
     * workspace): its lists and their addresses, its validation jobs (running
     * now), and the addresses its jobs and single checks checked in the last 7 days.
     */
    public record WorkspaceNumbers(UUID publicId, String name, long lists, long listAddresses, long validationJobs,
            long runningJobs, long checkedLast7Days, long singleChecksLast7Days) {
    }

    /** The newest backup run: when it finished, whether it worked, its size. */
    public record LastBackup(Instant at, Boolean ok, Long sizeBytes) {
    }

    /** People with an account; the Owner counts as active. */
    public record Users(long total, long active, long invited, long disabled) {
    }

    /** Activity log entries (sign-ins, account changes, exports…). */
    public record Activity(long last24Hours, long last7Days) {
    }

    /** One read-only transaction, so the numbers belong together. */
    @Transactional(readOnly = true)
    public Summary summary(boolean owner) {
        return summary(owner, null);
    }

    @Transactional(readOnly = true)
    public Summary summary(boolean owner, WorkspaceRef workspace) {
        Instant now = clock.instant();

        Map<String, Long> byStatus = new HashMap<>();
        jdbc.query("select status, count(*) from users group by status",
                (RowCallbackHandler) rs -> byStatus.put(rs.getString(1), rs.getLong(2)));
        long total = 0;
        for (String s : STATUSES) {
            total += byStatus.getOrDefault(s, 0L);
        }
        Users users = new Users(total, byStatus.getOrDefault("ACTIVE", 0L), byStatus.getOrDefault("INVITED", 0L),
                byStatus.getOrDefault("DISABLED", 0L));

        // Same rule as SessionService: not revoked, before the absolute end,
        // seen within the idle limit, and the account may still sign in.
        Long open = jdbc.queryForObject("""
                select count(*) from user_sessions s join users u on u.id = s.user_id
                where s.revoked_at is null and s.expires_at > ? and s.last_seen_at > ? and u.status = 'ACTIVE'
                """, Long.class, Timestamp.from(now), Timestamp.from(now.minus(idleTimeout)));

        Instant dayAgo = now.minus(Duration.ofHours(24));
        Instant weekAgo = now.minus(Duration.ofDays(7));
        Activity activity = jdbc.queryForObject("""
                select count(*) filter (where occurred_at >= ?), count(*)
                from activity_log where occurred_at >= ?
                """, (rs, i) -> new Activity(rs.getLong(1), rs.getLong(2)),
                Timestamp.from(dayAgo), Timestamp.from(weekAgo));

        LastBackup lastBackup = null;
        if (owner) {
            BackupViews.Status status = backups.read().status();
            if (status.lastRunAt() != null) {
                lastBackup = new LastBackup(status.lastRunAt(), status.lastOk(), status.lastSizeBytes());
            }
        }
        return new Summary(now, users, open == null ? 0 : open, activity, lastBackup,
                workspace == null ? null : numbers(workspace, weekAgo));
    }

    private WorkspaceNumbers numbers(WorkspaceRef w, Instant weekAgo) {
        Timestamp since = Timestamp.from(weekAgo);
        return jdbc.queryForObject("select (select count(*) from lists where workspace_id = ? and kind = 'CHECK'), "
                        + "(select coalesce(sum(records), 0) from lists where workspace_id = ? and kind = 'CHECK' and "
                        + "status = 'READY'), "
                        + "(select count(*) from validation_jobs where workspace_id = ?), "
                        + "(select count(*) from validation_jobs where workspace_id = ? "
                        + "and status in ('RUNNING', 'PREPARING')), "
                        + "(select count(*) from validation_job_emails e join validation_jobs j on j.id = e.job_id "
                        + "where j.workspace_id = ? and e.checked_at >= ?), "
                        + "(select count(*) from validation_checks where workspace_id = ? and created_at >= ?)",
                (rs, i) -> new WorkspaceNumbers(w.publicId(), w.name(), rs.getLong(1), rs.getLong(2), rs.getLong(3),
                        rs.getLong(4), rs.getLong(5), rs.getLong(6)),
                w.id(), w.id(), w.id(), w.id(), w.id(), since, w.id(), since);
    }
}
