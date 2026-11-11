package ca.nordencapital.masterdb.backups;

import ca.nordencapital.masterdb.activity.ActivityAction;
import ca.nordencapital.masterdb.activity.ActivityLog;
import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.auth.account.AccountService.CodeIncorrect;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.auth.twofactor.TwoFactorService;
import ca.nordencapital.masterdb.auth.user.User;
import ca.nordencapital.masterdb.auth.user.UserRepository;
import ca.nordencapital.masterdb.backups.BackupStatusReader.Snapshot;
import ca.nordencapital.masterdb.backups.BackupViews.Item;
import ca.nordencapital.masterdb.backups.BackupViews.Overview;
import ca.nordencapital.masterdb.backups.BackupViews.Request;
import ca.nordencapital.masterdb.web.error.ApiException;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import ca.nordencapital.masterdb.web.error.ConflictException;
import ca.nordencapital.masterdb.web.error.NotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The Backups page. Reading comes from the VPS's status file; every action is
 * only a row in {@code backup_requests}, carried out by the root-side helper on
 * the VPS (deploy/backup/masterdb-backup-control.py). Nothing here touches the
 * host. One action at a time; each one is in the activity log.
 */
@Service
public class BackupService {

    private static final Logger log = LoggerFactory.getLogger(BackupService.class);

    /** A backup id: the dump's file name without ".dump". Same rule in V23 and in the helper. */
    public static final Pattern ID = Pattern.compile("^masterdb-[0-9]{8}-[0-9]{6}(-manual|-safety)?$");
    static final Pattern TIME = Pattern.compile("^([01][0-9]|2[0-3]):[0-5][0-9]$");
    static final Pattern CODE = Pattern.compile("^[0-9]{6}$");
    static final Set<String> WEEKDAYS = Set.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN");
    static final int RECENT_REQUESTS = 20;

    private static final RowMapper<Request> ROW = (rs, n) -> new Request(rs.getLong("id"), rs.getString("action"),
            rs.getString("backup_id"), rs.getString("status"), rs.getString("message"),
            instant(rs.getTimestamp("created_at")), instant(rs.getTimestamp("finished_at")),
            rs.getString("requested_by_label"));

    private final BackupStatusReader reader;
    private final JdbcTemplate jdbc;
    private final ActivityLog activity;
    private final UserRepository users;
    private final TwoFactorService twoFactor;

    public BackupService(BackupStatusReader reader, JdbcTemplate jdbc, ActivityLog activity, UserRepository users,
            TwoFactorService twoFactor) {
        this.reader = reader;
        this.jdbc = jdbc;
        this.activity = activity;
        this.users = users;
        this.twoFactor = twoFactor;
    }

    public record Settings(String schedule, String time, String weekday, Integer retentionDays) {
    }

    @Transactional(readOnly = true)
    public Overview overview() {
        Snapshot snapshot = reader.read();
        List<Request> requests = jdbc.query("select * from backup_requests order by id desc limit ?", ROW,
                RECENT_REQUESTS);
        return new Overview(snapshot.status(), snapshot.items(), requests);
    }

    @Transactional
    public Request run(AuthPrincipal me) {
        return queue(me, "RUN", null, null);
    }

    @Transactional
    public Request pause(AuthPrincipal me) {
        return queue(me, "PAUSE", null, null);
    }

    @Transactional
    public Request resume(AuthPrincipal me) {
        return queue(me, "RESUME", null, null);
    }

    @Transactional
    public Request settings(AuthPrincipal me, Settings wanted) {
        return queue(me, "SETTINGS", null, validate(wanted));
    }

    @Transactional
    public Request delete(AuthPrincipal me, String id) {
        List<Item> items = reader.read().items();
        Item item = find(items, id);
        if (items.size() <= 1) {
            throw new ConflictException("This is the only backup. Keep at least one.");
        }
        return queue(me, "DELETE", item.id(), null);
    }

    @Transactional
    public Request restoreTest(AuthPrincipal me, String id) {
        return queue(me, "RESTORE_TEST", find(reader.read().items(), id).id(), null);
    }

    /**
     * Restore over the live database: the typed file name must match exactly
     * and the Owner's current authenticator code is checked again. Refusals are
     * logged and committed (the used code stays used), hence no rollback for them.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public Request restore(AuthPrincipal me, String id, String confirm, String code) {
        Item item = find(reader.read().items(), id);
        if (confirm == null || !confirm.equals(item.fileName())) {
            refused(me, item, "file_name");
            throw BadRequestException.validation("confirm", "type the backup's file name exactly");
        }
        if (code == null || !CODE.matcher(code).matches()) {
            throw BadRequestException.validation("code", "must be the 6-digit code from your authenticator app");
        }
        requireNoneActive();
        User user = users.findByPublicIdForUpdate(me.userPublicId()).orElseThrow();
        if (!twoFactor.checkCurrentCode(user, code)) {
            refused(me, item, "2fa_code");
            throw new CodeIncorrect();
        }
        return queue(me, "RESTORE", item.id(), null);
    }

    // ---- helpers --------------------------------------------------------------------

    private Request queue(AuthPrincipal me, String action, String backupId, Settings settings) {
        requireNoneActive();
        Request request;
        try {
            request = jdbc.queryForObject("insert into backup_requests (action, backup_id, schedule, run_time, "
                            + "weekday, retention_days, requested_by_public_id, requested_by_label) "
                            + "values (?,?,?,?,?,?,?,?) returning *", ROW, action, backupId,
                    settings == null ? null : settings.schedule(), settings == null ? null : settings.time(),
                    settings == null ? null : settings.weekday(), settings == null ? null : settings.retentionDays(),
                    me.userPublicId(), me.email());
        } catch (DuplicateKeyException e) {
            throw busy();
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("action", action);
        details.put("request", request.id());
        if (backupId != null) {
            details.put("backup", backupId);
        }
        if (settings != null) {
            details.put("schedule", settings.schedule());
            details.put("time", settings.time());
            if (settings.weekday() != null) {
                details.put("weekday", settings.weekday());
            }
            details.put("retentionDays", settings.retentionDays());
        }
        activity.record(ActivityAction.BACKUP_REQUESTED, Party.of(me), null, details);
        log.info("backup action queued: {} request={} backup={} by={}", action, request.id(), backupId,
                me.userPublicId());
        return request;
    }

    private void requireNoneActive() {
        Boolean active = jdbc.queryForObject("select exists (select 1 from backup_requests "
                + "where status in ('QUEUED', 'RUNNING'))", Boolean.class);
        if (Boolean.TRUE.equals(active)) {
            throw busy();
        }
    }

    private static ConflictException busy() {
        return new ConflictException("Another backup action is still queued or running. Wait until it has finished.");
    }

    private void refused(AuthPrincipal me, Item item, String reason) {
        activity.record(ActivityAction.BACKUP_RESTORE_REFUSED, Party.of(me), null,
                Map.of("backup", item.id(), "reason", reason));
        log.info("restore refused ({}): backup={} by={}", reason, item.id(), me.userPublicId());
    }

    private static Item find(List<Item> items, String id) {
        if (id == null || !ID.matcher(id).matches()) {
            throw new NotFoundException("No such backup.");
        }
        return items.stream().filter(i -> i.id().equals(id)).findFirst()
                .orElseThrow(() -> new NotFoundException("No such backup."));
    }

    static Settings validate(Settings s) {
        if (s == null) {
            throw BadRequestException.validation("schedule", "is required");
        }
        if (!"DAILY".equals(s.schedule()) && !"WEEKLY".equals(s.schedule())) {
            throw BadRequestException.validation("schedule", "must be DAILY or WEEKLY");
        }
        if (s.time() == null || !TIME.matcher(s.time()).matches()) {
            throw BadRequestException.validation("time", "must be HH:mm (00:00 to 23:59)");
        }
        String weekday = s.weekday();
        if ("WEEKLY".equals(s.schedule())) {
            if (weekday == null || !WEEKDAYS.contains(weekday)) {
                throw BadRequestException.validation("weekday", "must be MON, TUE, WED, THU, FRI, SAT or SUN");
            }
        } else if (weekday != null) {
            throw BadRequestException.validation("weekday", "must be null for a daily schedule");
        }
        if (s.retentionDays() == null || s.retentionDays() < 1 || s.retentionDays() > 365) {
            throw BadRequestException.validation("retentionDays", "must be between 1 and 365");
        }
        return s;
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
