package ca.nordencapital.masterdb.validation.bulk;

import ca.nordencapital.masterdb.activity.ActivityAction;
import ca.nordencapital.masterdb.activity.ActivityLog;
import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.auth.permission.Action;
import ca.nordencapital.masterdb.auth.permission.ForbiddenException;
import ca.nordencapital.masterdb.auth.permission.Module;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.lists.ListRow;
import ca.nordencapital.masterdb.lists.ListService;
import ca.nordencapital.masterdb.servers.ServerService.Server;
import ca.nordencapital.masterdb.validation.Category;
import ca.nordencapital.masterdb.validation.ValidationServers;
import ca.nordencapital.masterdb.validation.engine.EmailAddress;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import ca.nordencapital.masterdb.web.error.ConflictException;
import ca.nordencapital.masterdb.web.error.NotFoundException;
import ca.nordencapital.masterdb.web.paging.PageResponse;
import ca.nordencapital.masterdb.workspace.CurrentWorkspace;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Validation, job 2: bulk validation. A job checks a set of addresses through
 * one or more servers in the background ({@link BulkRunner}); the page only
 * starts it and polls. Stop and resume; "Retry unknown" puts the unknown
 * addresses back in the same job; totals always add up to the job's size.
 */
@Service
public class BulkJobService {

    public static final int MAX_EMAILS = 50_000;
    public static final int MAX_SERVERS = 10;

    private final JdbcTemplate jdbc;
    private final ValidationServers servers;
    private final BulkRunner runner;
    private final ActivityLog activity;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final ListService lists;
    private final ListValidation summaries;

    public BulkJobService(JdbcTemplate jdbc, ValidationServers servers, BulkRunner runner, ActivityLog activity,
            Clock clock, PlatformTransactionManager transactions, ListService lists, ListValidation summaries) {
        this.jdbc = jdbc;
        this.lists = lists;
        this.summaries = summaries;
        this.servers = servers;
        this.runner = runner;
        this.activity = activity;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
    }

    /** PREPARING: a job on a list while its addresses are copied from the list. */
    public enum Status { PREPARING, RUNNING, STOPPED, COMPLETED }

    /** One server of a job: how many it checked, and what it is doing now (only while the job runs). */
    public record JobServer(UUID publicId, String name, String ip, int checked, String state, String message) {
    }

    /** The list (or part) a job came from; {@code publicId} null once the list was deleted. */
    public record JobList(UUID publicId, String name, Integer part) {
    }

    public record JobView(UUID publicId, String name, String source, Status status, int total, int pending,
            int checked, int valid, int bounce, int softBounce, int reject, int catchAll, int unknown, int duplicates,
            int invalid, int retries, String message, List<JobServer> servers, Integer perMinute, String startedBy,
            Instant createdAt, Instant startedAt, Instant finishedAt, JobList list) {
    }

    /** {@code emails} (a paste) or {@code listId} (+ optional {@code part}), not both. */
    public record CreateRequest(String name, String emails, List<UUID> serverIds, UUID listId, Integer part) {
        public CreateRequest(String name, String emails, List<UUID> serverIds) {
            this(name, emails, serverIds, null, null);
        }
    }

    record Job(long id, UUID publicId, String name, String source, Status status, int total, int pending, int valid,
            int bounce, int softBounce, int reject, int catchAll, int unknown, int duplicates, int invalid,
            int retries, String message, String actorLabel, Instant createdAt, Instant startedAt,
            Instant finishedAt, Long listId, Integer listPart, long workspaceId) {
    }

    static final RowMapper<Job> JOB = (rs, n) -> new Job(rs.getLong("id"), rs.getObject("public_id", UUID.class),
            rs.getString("name"), rs.getString("source"), Status.valueOf(rs.getString("status")), rs.getInt("total"),
            rs.getInt("pending"), rs.getInt("valid"), rs.getInt("bounce"), rs.getInt("soft_bounce"),
            rs.getInt("reject"), rs.getInt("catch_all"), rs.getInt("unknown"), rs.getInt("duplicates"),
            rs.getInt("invalid"), rs.getInt("retries"), rs.getString("message"), rs.getString("actor_label"),
            ts(rs.getTimestamp("created_at")), ts(rs.getTimestamp("started_at")),
            ts(rs.getTimestamp("finished_at")), (Long) rs.getObject("list_id"), (Integer) rs.getObject("list_part"),
            rs.getLong("workspace_id"));

    // ---- start -------------------------------------------------------------------

    /** What a paste holds: the addresses to check, and what was dropped. */
    record Parsed(List<String> emails, int duplicates, int invalid) {
    }

    /**
     * One address per line. A line may be a CSV row: its first field with an
     * {@code @} is taken. Blank lines are skipped; duplicates (case ignored) and
     * malformed addresses are counted and dropped.
     */
    static Parsed parse(String text) {
        Set<String> seen = new HashSet<>();
        List<String> out = new ArrayList<>();
        int duplicates = 0;
        int invalid = 0;
        for (String line : (text == null ? "" : text).split("\\r?\\n|\\r")) {
            if (line.isBlank()) {
                continue;
            }
            String candidate = null;
            for (String field : line.split("[,;\\t]")) {
                String f = field.trim();
                if (f.length() >= 2 && f.startsWith("\"") && f.endsWith("\"")) {
                    f = f.substring(1, f.length() - 1).trim();
                }
                if (f.contains("@")) {
                    candidate = f;
                    break;
                }
            }
            var email = EmailAddress.parse(candidate);
            if (email.isEmpty()) {
                invalid++;
            } else if (!seen.add(email.get().normalized())) {
                duplicates++;
            } else {
                out.add(email.get().address());
            }
        }
        return new Parsed(out, duplicates, invalid);
    }

    public JobView create(AuthPrincipal caller, CreateRequest req) {
        if (req.listId() != null) {
            return createFromList(caller, req);
        }
        if (req.part() != null) {
            throw BadRequestException.validation("part", "a part needs a list");
        }
        List<Server> chosen = chosenServers(req.serverIds());
        Parsed p = parse(req.emails());
        if (p.emails().isEmpty()) {
            throw BadRequestException.validation("emails", p.invalid() > 0 ? "has no valid email address"
                    : "is empty: paste one email address per line");
        }
        if (p.emails().size() > MAX_EMAILS) {
            throw BadRequestException.validation("emails", "has " + p.emails().size() + " addresses; at most "
                    + MAX_EMAILS + " per job");
        }
        String name = req.name() == null || req.name().isBlank()
                ? "Pasted list · " + p.emails().size() + " emails" : req.name().trim();
        if (name.length() > 120) {
            throw BadRequestException.validation("name", "is longer than 120 characters");
        }
        Instant now = clock.instant();
        Timestamp t = Timestamp.from(now);
        UUID publicId = UUID.randomUUID();
        long workspaceId = CurrentWorkspace.id();
        long jobId = tx.execute(s -> {
            Long id = jdbc.queryForObject("insert into validation_jobs (public_id, name, source, status, total, "
                            + "pending, duplicates, invalid, actor_public_id, actor_label, created_at, started_at, "
                            + "updated_at, workspace_id) values (?,?,'PASTE','RUNNING',?,?,?,?,?,?,?,?,?,?) returning id",
                    Long.class, publicId, name, p.emails().size(), p.emails().size(), p.duplicates(), p.invalid(),
                    caller.userPublicId(), cut(caller.email(), 254), t, t, t, workspaceId);
            saveServers(id, chosen);
            List<Object[]> rows = new ArrayList<>(p.emails().size());
            for (int i = 0; i < p.emails().size(); i++) {
                rows.add(new Object[] {id, i + 1, p.emails().get(i)});
            }
            jdbc.batchUpdate("insert into validation_job_emails (job_id, seq, email) values (?,?,?)", rows);
            activity.record(ActivityAction.VALIDATION_JOB_STARTED, Party.of(caller), Party.label(name),
                    details(publicId, p.emails().size(), chosen));
            return id;
        });
        runner.start(jobId);
        return get(publicId);
    }

    /**
     * A job on a list (or one part): PREPARING while {@link BulkRunner#prepare}
     * copies the addresses from the list inside the database, in chunks, each
     * address once (repeats a list kept are counted as duplicates), in list
     * order; then it runs. No size limit, nothing in memory.
     */
    private JobView createFromList(AuthPrincipal caller, CreateRequest req) {
        if (!caller.can(Module.LISTS, Action.RUN)) {
            throw new ForbiddenException("Validating a list needs the Lists run permission.");
        }
        if (req.emails() != null && !req.emails().isBlank()) {
            throw BadRequestException.validation("emails", "paste addresses or choose a list, not both");
        }
        ListRow l = lists.find(req.listId());
        if (l.status() != ListRow.Status.READY) {
            throw new ConflictException("This list is not imported yet.");
        }
        Integer part = req.part();
        if (part != null) {
            lists.part(l, part);
        }
        List<Server> chosen = chosenServers(req.serverIds());
        String name = req.name() == null || req.name().isBlank()
                ? cut(l.name(), part == null ? 120 : 105) + (part == null ? "" : " · part " + part) : req.name().trim();
        if (name.length() > 120) {
            throw BadRequestException.validation("name", "is longer than 120 characters");
        }
        Timestamp t = Timestamp.from(clock.instant());
        UUID publicId = UUID.randomUUID();
        // The list was found in the current workspace (lists.find), so the job goes there too.
        long workspaceId = l.workspaceId();
        long jobId = tx.execute(s -> {
            Long id = jdbc.queryForObject("insert into validation_jobs (public_id, name, source, status, total, "
                            + "pending, list_id, list_part, message, actor_public_id, actor_label, created_at, "
                            + "started_at, updated_at, workspace_id) values (?,?,'LIST','PREPARING',0,0,?,?,?,?,?,?,?,?,?) "
                            + "returning id",
                    Long.class, publicId, name, l.id(), part, "Copying the list's addresses.", caller.userPublicId(),
                    cut(caller.email(), 254), t, t, t, workspaceId);
            saveServers(id, chosen);
            Integer members = part == null ? Integer.valueOf(l.records())
                    : jdbc.queryForObject("select records from list_parts where list_id = ? and part_no = ?",
                            Integer.class, l.id(), part);
            Map<String, Object> d = details(publicId, members == null ? 0 : members, chosen);
            d.put("list", l.publicId().toString());
            if (part != null) {
                d.put("part", part);
            }
            activity.record(ActivityAction.VALIDATION_JOB_STARTED, Party.of(caller), Party.label(name), d);
            return id;
        });
        runner.prepare(jobId);
        return get(publicId);
    }

    private List<Server> chosenServers(List<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            throw BadRequestException.validation("serverIds", "choose at least one server");
        }
        Set<UUID> distinct = new LinkedHashSet<>(ids);
        if (distinct.size() > MAX_SERVERS) {
            throw BadRequestException.validation("serverIds", "at most " + MAX_SERVERS + " servers per job");
        }
        List<Server> out = new ArrayList<>();
        for (UUID id : distinct) {
            out.add(servers.ready(id));
        }
        return out;
    }

    private void saveServers(long jobId, List<Server> chosen) {
        jdbc.update("delete from validation_job_servers where job_id = ?", jobId);
        for (Server s : chosen) {
            jdbc.update("insert into validation_job_servers (job_id, server_id) values (?,?)", jobId, s.id());
        }
    }

    // ---- control -----------------------------------------------------------------

    public JobView stop(AuthPrincipal caller, UUID publicId) {
        Job j = find(publicId);
        if (j.status() == Status.PREPARING) {
            throw new ConflictException("This job is still copying the list's addresses. Stop it once it runs.");
        }
        if (j.status() != Status.RUNNING) {
            throw new ConflictException("This job is not running.");
        }
        tx.executeWithoutResult(s -> {
            jdbc.update("update validation_jobs set status = 'STOPPED', message = ?, updated_at = ? where id = ? "
                    + "and status = 'RUNNING'", "Stopped by " + caller.email() + ".", Timestamp.from(clock.instant()),
                    j.id());
            activity.record(ActivityAction.VALIDATION_JOB_STOPPED, Party.of(caller), Party.label(j.name()),
                    Map.of("job", j.publicId().toString(), "pending", j.pending()));
        });
        runner.stop(j.id());
        summaries.refreshLater(j.listId());
        return get(publicId);
    }

    /** Goes on with the addresses still to check; {@code serverIds} (optional) changes the servers. */
    public JobView resume(AuthPrincipal caller, UUID publicId, List<UUID> serverIds) {
        Job j = find(publicId);
        if (j.status() != Status.STOPPED) {
            throw new ConflictException(j.status() == Status.RUNNING || j.status() == Status.PREPARING
                    ? "This job is already running."
                    : "This job is finished. Retry unknown checks its unknown addresses again.");
        }
        if (j.pending() == 0) {
            throw new ConflictException("Nothing is left to check in this job.");
        }
        List<Server> chosen = serverIds == null || serverIds.isEmpty() ? currentServers(j.id())
                : chosenServers(serverIds);
        tx.executeWithoutResult(s -> {
            saveServers(j.id(), chosen);
            jdbc.update("update validation_jobs set status = 'RUNNING', message = null, finished_at = null, "
                    + "updated_at = ? where id = ?", Timestamp.from(clock.instant()), j.id());
            activity.record(ActivityAction.VALIDATION_JOB_RESUMED, Party.of(caller), Party.label(j.name()),
                    details(j.publicId(), j.pending(), chosen));
        });
        runner.start(j.id());
        return get(publicId);
    }

    /** The unknown addresses go back to "to check", in the same job (counted once, never twice). */
    public JobView retryUnknown(AuthPrincipal caller, UUID publicId, List<UUID> serverIds) {
        Job j = find(publicId);
        if (j.status() == Status.RUNNING || j.status() == Status.PREPARING) {
            throw new ConflictException("Wait for the job to finish (or stop it) before retrying unknown.");
        }
        if (j.unknown() == 0) {
            throw new ConflictException("This job has no unknown addresses.");
        }
        List<Server> chosen = serverIds == null || serverIds.isEmpty() ? currentServers(j.id())
                : chosenServers(serverIds);
        tx.executeWithoutResult(s -> {
            saveServers(j.id(), chosen);
            int n = jdbc.update("update validation_job_emails set category = null, claimed_by = null, attempts = 0 "
                    + "where job_id = ? and category = 'UNKNOWN'", j.id());
            jdbc.update("update validation_jobs set unknown = unknown - ?, pending = pending + ?, retries = retries "
                    + "+ 1, status = 'RUNNING', message = null, finished_at = null, updated_at = ? where id = ?", n, n,
                    Timestamp.from(clock.instant()), j.id());
            activity.record(ActivityAction.VALIDATION_JOB_RETRIED, Party.of(caller), Party.label(j.name()),
                    details(j.publicId(), n, chosen));
        });
        runner.start(j.id());
        return get(publicId);
    }

    public void delete(AuthPrincipal caller, UUID publicId) {
        Job j = find(publicId);
        if (j.status() == Status.RUNNING || j.status() == Status.PREPARING || runner.isRunning(j.id())) {
            throw new ConflictException("Stop the job and wait for it to stop before deleting it.");
        }
        tx.executeWithoutResult(s -> {
            jdbc.update("delete from validation_jobs where id = ?", j.id());
            activity.record(ActivityAction.VALIDATION_JOB_DELETED, Party.of(caller), Party.label(j.name()),
                    Map.of("job", j.publicId().toString(), "total", j.total()));
        });
        summaries.refreshLater(j.listId());
    }

    /** A job left out of a bulk delete, and why. */
    public record Skipped(UUID publicId, String name, String reason) {
    }

    /** What a bulk delete did: how many went, which were skipped (running), which ids don't exist. */
    public record DeleteResult(int deleted, List<Skipped> skipped, List<UUID> notFound) {
    }

    /**
     * Deletes several jobs with their results (exports are made from them, so
     * they go too). Running or preparing jobs are skipped and reported, never
     * deleted. Each deleted job is logged.
     */
    public DeleteResult deleteMany(AuthPrincipal caller, List<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            throw BadRequestException.validation("ids", "choose at least one job");
        }
        Set<UUID> distinct = new LinkedHashSet<>(ids);
        if (distinct.size() > 100) {
            throw BadRequestException.validation("ids", "at most 100 jobs at a time");
        }
        List<Skipped> skipped = new ArrayList<>();
        List<UUID> notFound = new ArrayList<>();
        List<Job> gone = new ArrayList<>();
        long workspaceId = CurrentWorkspace.id();
        for (UUID id : distinct) {
            // Jobs of other workspaces count as unknown here: a bulk delete never reaches past the current one.
            List<Job> found = jdbc.query("select * from validation_jobs where public_id = ? and workspace_id = ?", JOB,
                    id, workspaceId);
            if (found.isEmpty()) {
                notFound.add(id);
                continue;
            }
            Job j = found.getFirst();
            if (j.status() == Status.RUNNING || j.status() == Status.PREPARING || runner.isRunning(j.id())) {
                skipped.add(new Skipped(j.publicId(), j.name(), j.status() == Status.PREPARING
                        ? "It is still preparing." : "It is running: stop it first."));
                continue;
            }
            gone.add(j);
        }
        int[] deleted = {0};
        tx.executeWithoutResult(s -> {
            for (Job j : gone) {
                // Only if it is still not running (it may have been resumed meanwhile).
                int n = jdbc.update("delete from validation_jobs where id = ? and status not in ('RUNNING', 'PREPARING')",
                        j.id());
                if (n == 1) {
                    deleted[0]++;
                    activity.record(ActivityAction.VALIDATION_JOB_DELETED, Party.of(caller), Party.label(j.name()),
                            Map.of("job", j.publicId().toString(), "total", j.total(), "bulk", true));
                } else {
                    skipped.add(new Skipped(j.publicId(), j.name(), "It was started again meanwhile."));
                }
            }
        });
        gone.stream().map(Job::listId).filter(java.util.Objects::nonNull).distinct().forEach(summaries::refreshLater);
        return new DeleteResult(deleted[0], skipped, notFound);
    }

    private List<Server> currentServers(long jobId) {
        List<UUID> ids = jdbc.queryForList("select s.public_id from validation_job_servers js join servers s on "
                + "s.id = js.server_id where js.job_id = ? order by s.id", UUID.class, jobId);
        if (ids.isEmpty()) {
            throw BadRequestException.validation("serverIds", "the job's servers were deleted: choose a server");
        }
        return chosenServers(ids);
    }

    // ---- read --------------------------------------------------------------------

    /**
     * A job by its public id, for a request: it must be in the caller's current
     * workspace (404 if in another one the caller may use, 403 if the caller may
     * not use that workspace).
     */
    Job find(UUID publicId) {
        List<Job> found = jdbc.query("select * from validation_jobs where public_id = ?", JOB, publicId);
        if (found.isEmpty()) {
            throw new NotFoundException("This validation job is not in MasterDB.");
        }
        CurrentWorkspace.check(found.getFirst().workspaceId(), "This validation job is not in this workspace.");
        return found.getFirst();
    }

    public JobView get(UUID publicId) {
        return view(find(publicId), true);
    }

    public PageResponse<JobView> list(Status status, Pageable pageable) {
        return list(status, null, pageable);
    }

    /**
     * Jobs, newest first. {@code q} (any case) matches the job name, the name of
     * the list it validates, or its id.
     */
    public PageResponse<JobView> list(Status status, String q, Pageable pageable) {
        List<Object> args = new ArrayList<>();
        List<String> parts = new ArrayList<>();
        parts.add("j.workspace_id = ?");
        args.add(CurrentWorkspace.id());
        if (status != null) {
            parts.add("j.status = ?");
            args.add(status.name());
        }
        if (q != null && !q.isBlank()) {
            String like = "%" + q.trim().toLowerCase(java.util.Locale.ROOT).replace("\\", "\\\\")
                    .replace("%", "\\%").replace("_", "\\_") + "%";
            parts.add("(lower(j.name) like ? escape '\\' or lower(coalesce(l.name, '')) like ? escape '\\' "
                    + "or j.public_id::text like ? escape '\\')");
            args.add(like);
            args.add(like);
            args.add(like);
        }
        String from = " from validation_jobs j left join lists l on l.id = j.list_id where "
                + String.join(" and ", parts);
        Long total = jdbc.queryForObject("select count(*)" + from, Long.class, args.toArray());
        args.add(pageable.getPageSize());
        args.add(pageable.getOffset());
        List<JobView> items = jdbc.query("select j.*" + from + " order by j.created_at desc, j.id desc limit ? offset ?",
                JOB, args.toArray()).stream().map(j -> view(j, false)).toList();
        long count = total == null ? 0 : total;
        int pages = (int) ((count + pageable.getPageSize() - 1) / pageable.getPageSize());
        return new PageResponse<>(items, pageable.getPageNumber(), pageable.getPageSize(), count, pages);
    }

    private JobView view(Job j, boolean live) {
        Map<Long, Integer> checked = new LinkedHashMap<>();
        if (live) {
            jdbc.query("select server_id, count(*) from validation_job_emails where job_id = ? and category is not "
                    + "null and server_id is not null group by server_id", rs -> {
                        checked.put(rs.getLong(1), rs.getInt(2));
                    }, j.id());
        }
        List<JobServer> list = new ArrayList<>();
        jdbc.query("select s.id, s.public_id, s.name, s.ip from validation_job_servers js join servers s on s.id = "
                + "js.server_id where js.job_id = ? order by s.name", rs -> {
                    long sid = rs.getLong(1);
                    BulkRunner.WorkerState w = live && j.status() == Status.RUNNING ? runner.state(j.id(), sid) : null;
                    list.add(new JobServer(rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4),
                            checked.getOrDefault(sid, 0), w == null ? null : w.state(),
                            w == null ? null : w.message()));
                }, j.id());
        Integer perMinute = null;
        if (live && j.status() == Status.RUNNING) {
            Integer recent = jdbc.queryForObject("select count(*) from validation_job_emails where job_id = ? and "
                    + "checked_at > ?", Integer.class, j.id(), Timestamp.from(clock.instant().minusSeconds(300)));
            perMinute = recent == null ? 0 : Math.round(recent / 5f);
        }
        int done = j.total() - j.pending();
        JobList from = null;
        if ("LIST".equals(j.source())) {
            List<JobList> found = j.listId() == null ? List.of() : jdbc.query("select public_id, name from lists where "
                    + "id = ?", (rs, n) -> new JobList(rs.getObject(1, UUID.class), rs.getString(2), j.listPart()),
                    j.listId());
            from = found.isEmpty() ? new JobList(null, null, j.listPart()) : found.getFirst();
        }
        return new JobView(j.publicId(), j.name(), j.source(), j.status(), j.total(), j.pending(), done, j.valid(),
                j.bounce(), j.softBounce(), j.reject(), j.catchAll(), j.unknown(), j.duplicates(), j.invalid(),
                j.retries(), j.message(), list, perMinute, j.actorLabel(), j.createdAt(), j.startedAt(),
                j.finishedAt(), from);
    }

    /** The job's counter column for a category (fixed names, never user input). */
    static String column(Category c) {
        return switch (c) {
            case VALID -> "valid";
            case BOUNCE -> "bounce";
            case SOFT_BOUNCE -> "soft_bounce";
            case REJECT -> "reject";
            case CATCH_ALL -> "catch_all";
            case UNKNOWN -> "unknown";
        };
    }

    private static Map<String, Object> details(UUID job, int emails, List<Server> chosen) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("job", job.toString());
        d.put("emails", emails);
        d.put("servers", String.join(", ", chosen.stream().map(s -> s.item().name()).toList()));
        return d;
    }

    private static String cut(String v, int max) {
        return v == null ? null : v.length() <= max ? v : v.substring(0, max);
    }

    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
