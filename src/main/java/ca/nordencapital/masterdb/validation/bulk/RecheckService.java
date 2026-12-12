package ca.nordencapital.masterdb.validation.bulk;

import ca.nordencapital.masterdb.activity.ActivityAction;
import ca.nordencapital.masterdb.activity.ActivityLog;
import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.servers.ServerService.Server;
import ca.nordencapital.masterdb.validation.Freshness;
import ca.nordencapital.masterdb.validation.ValidationServers;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The nightly re-check: addresses whose validation is stale (older than 6
 * months) and that are contacts of a business (linked to one of its brands)
 * or members of a ready list are checked again with MasterDB's own SMTP
 * checker, as normal bulk jobs (source RECHECK, one per workspace) on
 * every ready server, so the usual pacing and pauses apply, and a completed
 * job feeds the contacts' freshness and the Do Not Email blocks like any bulk
 * job. OFF by default; at most {@code daily_cap} addresses per UTC day over
 * all workspaces. Addresses blocked for every brand are not checked again
 * (nothing a result could change), nor those already in a running re-check.
 */
@Service
public class RecheckService {

    private static final Logger log = LoggerFactory.getLogger(RecheckService.class);
    public static final int MAX_CAP = BulkJobService.MAX_EMAILS;

    private final JdbcTemplate jdbc;
    private final ValidationServers servers;
    private final BulkRunner runner;
    private final Freshness freshness;
    private final ActivityLog activity;
    private final Clock clock;
    private final TransactionTemplate tx;

    public RecheckService(JdbcTemplate jdbc, ValidationServers servers, BulkRunner runner, Freshness freshness,
            ActivityLog activity, Clock clock, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.servers = servers;
        this.runner = runner;
        this.freshness = freshness;
        this.activity = activity;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
    }

    /**
     * The settings and how things stand: {@code queuedToday} = addresses the re-check queued since 00:00 UTC,
     * {@code staleInLists} = stale addresses in ready lists now (all workspaces), {@code freshMonths} = how long a
     * result stays good.
     */
    public record Settings(boolean enabled, int dailyCap, int freshMonths, int queuedToday, long staleInLists,
            Instant lastRunAt, Integer lastQueued, String lastMessage, Instant updatedAt, String updatedBy) {
    }

    /** What one run did: addresses queued, and the jobs started (one per workspace). */
    public record RunResult(int queued, List<UUID> jobs, String message) {
    }

    public Settings settings() {
        Timestamp cutoff = freshness.cutoffTs();
        Long stale = jdbc.queryForObject("select count(*) from contacts c where c.validated_at < ? and (exists (select "
                + "1 from contact_brands cb where cb.contact_id = c.id) or exists (select 1 from list_members m join "
                + "lists l on l.id = m.list_id where m.contact_id = c.id and l.status = 'READY'))", Long.class, cutoff);
        int today = queuedToday();
        return jdbc.queryForObject("select * from validation_recheck where id = 1", (rs, n) -> new Settings(
                rs.getBoolean("enabled"), rs.getInt("daily_cap"), freshness.months(), today, stale == null ? 0 : stale,
                ts(rs.getTimestamp("last_run_at")), (Integer) rs.getObject("last_queued"),
                rs.getString("last_message"), ts(rs.getTimestamp("updated_at")), rs.getString("updated_by")));
    }

    /** Turns it on or off and sets the daily cap (1 to 50,000). Logged. */
    public Settings update(AuthPrincipal caller, Boolean enabled, Integer dailyCap) {
        Settings before = settings();
        boolean on = enabled == null ? before.enabled() : enabled;
        int cap = dailyCap == null ? before.dailyCap() : dailyCap;
        if (cap < 1 || cap > MAX_CAP) {
            throw BadRequestException.validation("dailyCap", "must be 1 to " + MAX_CAP);
        }
        tx.executeWithoutResult(s -> {
            jdbc.update("update validation_recheck set enabled = ?, daily_cap = ?, updated_at = ?, updated_by = ? "
                    + "where id = 1", on, cap, Timestamp.from(clock.instant()), cut(caller.email(), 254));
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("enabled", before.enabled() == on ? String.valueOf(on) : before.enabled() + " → " + on);
            d.put("dailyCap", before.dailyCap() == cap ? String.valueOf(cap) : before.dailyCap() + " → " + cap);
            activity.record(ActivityAction.VALIDATION_RECHECK_CHANGED, Party.of(caller),
                    Party.label("Nightly re-check"), d);
        });
        return settings();
    }

    @Scheduled(cron = "${app.validation.recheck-cron:0 30 1 * * *}", zone = "UTC")
    public void nightly() {
        try {
            RunResult r = run();
            if (r.queued() > 0 || r.message() != null) {
                log.info("nightly re-check: {} addresses queued in {} jobs{}", r.queued(), r.jobs().size(),
                        r.message() == null ? "" : " (" + r.message() + ")");
            }
        } catch (RuntimeException e) {
            log.error("nightly re-check failed", e);
        }
    }

    /** One run (the nightly job; tests call it directly). Does nothing while it is off. */
    public synchronized RunResult run() {
        Settings s = settings();
        if (!s.enabled()) {
            return new RunResult(0, List.of(), null);
        }
        int remaining = s.dailyCap() - s.queuedToday();
        if (remaining <= 0) {
            return finish(0, List.of(), "Today's cap of " + s.dailyCap() + " addresses is reached.");
        }
        List<Server> ready = servers.allReady();
        if (ready.isEmpty()) {
            return finish(0, List.of(), "No server is ready to validate (connected, with a linked domain).");
        }
        Timestamp cutoff = freshness.cutoffTs();
        List<Long> workspaces = jdbc.queryForList("select workspace_id from lists where status = 'READY' union select "
                + "workspace_id from contact_brands order by 1", Long.class);
        int queued = 0;
        List<UUID> jobs = new ArrayList<>();
        for (long ws : workspaces) {
            if (remaining <= 0) {
                break;
            }
            if (Boolean.TRUE.equals(jdbc.queryForObject("select exists (select 1 from validation_jobs where source = "
                    + "'RECHECK' and workspace_id = ? and status in ('PREPARING', 'RUNNING'))", Boolean.class, ws))) {
                continue;
            }
            List<String> emails = jdbc.queryForList("select c.email from contacts c where c.validated_at < ? and "
                    + "(exists (select 1 from contact_brands cb where cb.contact_id = c.id and cb.workspace_id = ?) or "
                    + "exists (select 1 from list_members m join lists l on l.id = m.list_id where m.contact_id = c.id "
                    + "and l.status = 'READY' and l.workspace_id = ?)) and not exists (select 1 from suppressions s where "
                    + "s.email = c.email and s.scope = 'GLOBAL' and s.removed_at is null) and not exists (select 1 from "
                    + "validation_job_emails e join validation_jobs j on j.id = e.job_id where j.source = 'RECHECK' and "
                    + "j.status in ('PREPARING', 'RUNNING') and lower(e.email) = c.email) order by c.validated_at, c.id "
                    + "limit ?", String.class, cutoff, ws, ws, remaining);
            if (emails.isEmpty()) {
                continue;
            }
            jobs.add(start(ws, emails, ready));
            queued += emails.size();
            remaining -= emails.size();
        }
        return finish(queued, jobs, queued == 0 ? "No stale address in a ready list." : null);
    }

    private UUID start(long workspaceId, List<String> emails, List<Server> ready) {
        Timestamp t = Timestamp.from(clock.instant());
        UUID publicId = UUID.randomUUID();
        String name = "Nightly re-check · " + clock.instant().toString().substring(0, 10);
        long jobId = tx.execute(s -> {
            Long id = jdbc.queryForObject("insert into validation_jobs (public_id, name, source, status, total, pending, "
                    + "actor_label, created_at, started_at, updated_at, workspace_id) values (?,?,'RECHECK','RUNNING',"
                    + "?,?,'MasterDB',?,?,?,?) returning id", Long.class, publicId, name, emails.size(), emails.size(),
                    t, t, t, workspaceId);
            for (Server server : ready) {
                jdbc.update("insert into validation_job_servers (job_id, server_id) values (?,?)", id, server.id());
            }
            List<Object[]> rows = new ArrayList<>(emails.size());
            for (int i = 0; i < emails.size(); i++) {
                rows.add(new Object[] {id, i + 1, emails.get(i)});
            }
            jdbc.batchUpdate("insert into validation_job_emails (job_id, seq, email) values (?,?,?)", rows);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("job", publicId.toString());
            d.put("addresses", emails.size());
            d.put("servers", ready.size());
            activity.recordIn(workspaceId, ActivityAction.VALIDATION_RECHECK_STARTED, Party.label("MasterDB"),
                    Party.label(name), d);
            return id;
        });
        runner.start(jobId);
        return publicId;
    }

    private RunResult finish(int queued, List<UUID> jobs, String message) {
        jdbc.update("update validation_recheck set last_run_at = ?, last_queued = ?, last_message = ? where id = 1",
                Timestamp.from(clock.instant()), queued, message);
        return new RunResult(queued, jobs, message);
    }

    /** Addresses the re-check queued since 00:00 UTC today. */
    int queuedToday() {
        Instant day = clock.instant().truncatedTo(ChronoUnit.DAYS);
        Integer n = jdbc.queryForObject("select coalesce(sum(total), 0) from validation_jobs where source = 'RECHECK' "
                + "and created_at >= ?", Integer.class, Timestamp.from(day));
        return n == null ? 0 : n;
    }

    private static String cut(String v, int max) {
        return v == null ? null : v.length() <= max ? v : v.substring(0, max);
    }

    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
