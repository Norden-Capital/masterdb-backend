package ca.nordencapital.masterdb.dashboard;

import ca.nordencapital.masterdb.auth.permission.Action;
import ca.nordencapital.masterdb.auth.permission.Module;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.segments.SegmentSql;
import ca.nordencapital.masterdb.validation.Freshness;
import ca.nordencapital.masterdb.workspace.WorkspaceRef;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * The module cards of the dashboard, for the current workspace (one business):
 * contacts, data health, Do Not Email, consent, imports, validation, audiences
 * and a weekly trend. For the Owner also a total over every business.
 *
 * <p>Every number is one set-based statement over the workspace's rows (no
 * loop per contact), run in one read-only transaction with
 * {@code SET LOCAL enable_nestloop = off}: right after a big import the
 * planner's statistics are stale and would pick a nested loop per contact
 * (see SegmentSql.setBased). {@code SET LOCAL} ends with the transaction; no
 * global setting is changed.
 *
 * <p>The whole summary of a workspace is cached for {@code app.dashboard.cache-ttl}
 * (2 minutes) and then cut down per caller: a card is only sent to someone
 * who may see that module. Past the TTL the old copy is still sent while a
 * background thread recounts; {@code refresh} recounts at once unless the
 * cached copy is younger than 5 seconds.
 *
 * <p>No sending numbers (sent, opens, clicks, revenue): MasterDB doesn't send.
 */
@Service
public class DashboardOverviewService {

    private static final Logger log = LoggerFactory.getLogger(DashboardOverviewService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Weeks in the trend chart (the current week included). */
    static final int WEEKS = 12;
    static final int RECENT = 5;
    private static final Duration MIN_REFRESH = Duration.ofSeconds(5);
    /** The first words of the import refusal for a file already imported (ListImporter.sameFile). */
    private static final String SAME_FILE = "This file was already imported%";

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Freshness freshness;
    private final TransactionTemplate tx;
    private final Duration ttl;
    private final String recheckCron;
    private final Map<Long, Overview> cache = new ConcurrentHashMap<>();
    private final Map<Long, Object> locks = new ConcurrentHashMap<>();
    private volatile AllBusinesses allCache;
    /** Key of the all-businesses summary among the workspace ids being recounted. */
    private static final long ALL = -1;
    private final Set<Long> recounting = ConcurrentHashMap.newKeySet();
    private final ExecutorService background = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "dashboard-recount");
        t.setDaemon(true);
        return t;
    });

    public DashboardOverviewService(JdbcTemplate jdbc, Clock clock, Freshness freshness,
            PlatformTransactionManager transactions, @Value("${app.dashboard.cache-ttl:2m}") Duration ttl,
            @Value("${app.validation.recheck-cron:0 30 1 * * *}") String recheckCron) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.freshness = freshness;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setReadOnly(true);
        this.ttl = ttl;
        this.recheckCron = recheckCron;
    }

    // ---------------------------------------------------------------- views

    /**
     * Cards left out (null) are modules the caller may not see. {@code computedAt}: when the numbers were counted
     * (cached up to {@code cacheSeconds}).
     */
    public record Overview(UUID workspacePublicId, String workspaceName, Instant computedAt, long cacheSeconds,
            Contacts contacts, Health health, DoNotEmail doNotEmail, List<BrandConsent> consent, Imports imports,
            Validation validation, Audiences audiences, Trend trend, AllBusinesses allBusinesses) {

        Overview only(AuthPrincipal p, AllBusinesses all) {
            boolean contactsOk = p.can(Module.CONTACTS, Action.VIEW);
            boolean dneOk = p.can(Module.DO_NOT_EMAIL, Action.VIEW);
            Trend t = trend == null ? null : new Trend(trend.weeks().stream().map(w -> new TrendPoint(w.weekStart(),
                    contactsOk ? w.contacts() : null, dneOk ? w.blocks() : null)).toList());
            Imports i = imports;
            return new Overview(workspacePublicId, workspaceName, computedAt, cacheSeconds,
                    contactsOk ? contacts : null, contactsOk ? health : null, dneOk ? doNotEmail : null,
                    p.can(Module.CONSENT, Action.VIEW) ? consent : null,
                    p.can(Module.CONTACTS, Action.IMPORT) ? i : null,
                    p.can(Module.VALIDATION, Action.VIEW) ? validation : null,
                    p.can(Module.AUDIENCES, Action.VIEW) ? audiences : null,
                    contactsOk || dneOk ? t : null, p.owner() ? all : null);
        }
    }

    /** Contacts linked to a brand of this business. New = first linked to this business in the last 7 / 30 days. */
    public record Contacts(long total, long newLast7Days, long newLast30Days, List<BrandCount> byBrand,
            List<SourceCount> bySourceType, List<SourceCount> topSources) {
    }

    public record BrandCount(UUID publicId, String name, boolean archived, long contacts) {
    }

    /**
     * {@code type}: CONTACT_IMPORT, LIST_IMPORT (lists before V34) or MANUAL; {@code label}: the file or list name,
     * or "Added by hand" (null in bySourceType).
     */
    public record SourceCount(String type, String label, long contacts) {
    }

    /**
     * This business's contacts by the age of their last conclusive validation result (fresh for
     * {@code freshMonths}) and by that result; {@code categories} keys: VALID, CATCH_ALL, BOUNCE, SOFT_BOUNCE,
     * REJECT, NONE (never checked).
     */
    public record Health(long fresh, long stale, long never, int freshMonths, Map<String, Long> categories) {
    }

    /**
     * Active blocks: {@code global} (every business), {@code business} = this business's own blocks (business and
     * brand scope), of which {@code unsubscribes}. {@code addedLast7Days}: blocks that apply here, added in the last
     * 7 days. {@code recent}: the newest that apply here.
     */
    public record DoNotEmail(long global, long business, long unsubscribes, long addedLast7Days, List<Block> recent) {
    }

    public record Block(String email, String scope, String reason, String brandName, Instant createdAt) {
    }

    /**
     * Consent of the contacts linked to a brand, by the rule of ConsentService: latest opt-in per contact and
     * brand; WITHDRAWN if a brand or business unsubscribe came on or after it, EXPIRED if implied and past its
     * end, else VALID; NONE = no opt-in.
     */
    public record BrandConsent(UUID publicId, String name, boolean consentRequired, long contacts, long valid,
            long expired, long withdrawn, long none) {
    }

    /**
     * Contacts imports (Contacts → Import; shown with CONTACTS:IMPORT, so {@code canReview} is always true now).
     * {@code recent}: the newest imports. Held rows waiting for a decision (HELD) on imports of this business, and
     * the imports that have them ({@code listsInReview}, {@code reviewLists}: names kept for the API). Duplicate
     * files: imports refused because the same file was already imported.
     */
    public record Imports(List<ListItem> recent, long listsInReview, long heldRows, List<ReviewList> reviewLists,
            long duplicatesRefused30Days, long duplicatesRefused, boolean canReview) {
    }

    public record ListItem(UUID publicId, String name, String status, long records, long held, Instant createdAt) {
    }

    public record ReviewList(UUID publicId, String name, String status, long held) {
    }

    /** Jobs of this business; the nightly re-check is one setting for every business. */
    public record Validation(List<Job> running, List<Job> recent, long jobsLast7Days, Recheck recheck) {
    }

    public record Job(UUID publicId, String name, String source, String status, long total, long pending,
            Instant createdAt, Instant finishedAt) {
    }

    public record Recheck(boolean enabled, int dailyCap, Instant lastRunAt, Integer lastQueued, String lastMessage,
            Instant nextRunAt) {
    }

    /** Exports of this business: last 7 days (count and addresses) and the newest. */
    public record Audiences(long exportsLast7Days, long eligibleLast7Days, List<Export> recent) {
    }

    public record Export(UUID publicId, String brandName, long eligible, int downloads, boolean expired,
            Instant createdAt) {
    }

    /**
     * One point per week (Monday, UTC), oldest first: contacts linked to this business by the end of that week,
     * and blocks that applied here (global + this business) at the end of that week. A series the caller may not
     * see is null.
     */
    public record Trend(List<TrendPoint> weeks) {
    }

    public record TrendPoint(LocalDate weekStart, Long contacts, Long blocks) {
    }

    /** Owner only: distinct contacts over every business (one contact in two businesses counts once). */
    public record AllBusinesses(long contacts, long globalBlocks, List<WorkspaceCount> workspaces, Instant computedAt) {
    }

    public record WorkspaceCount(UUID publicId, String name, long contacts, long businessBlocks) {
    }

    // ---------------------------------------------------------------- entry

    public Overview overview(AuthPrincipal caller, WorkspaceRef workspace, boolean refresh) {
        Overview full = cached(workspace, refresh);
        AllBusinesses all = caller.owner() ? allBusinesses(refresh) : null;
        return full.only(caller, all);
    }

    /** Drops every cached summary (tests, and after big changes if ever needed). */
    public void evictAll() {
        cache.clear();
        allCache = null;
    }

    private boolean usable(Instant at, boolean refresh) {
        Instant now = clock.instant();
        if (refresh) {
            return at.plus(MIN_REFRESH).isAfter(now);
        }
        return at.plus(ttl).isAfter(now);
    }

    /**
     * Within the TTL: the cached copy. Past it: still the cached copy at once, and a recount in the background
     * (the next load gets it), so nobody waits for the count except on the very first load or a refresh.
     */
    private Overview cached(WorkspaceRef w, boolean refresh) {
        Overview hit = cache.get(w.id());
        if (hit != null && usable(hit.computedAt(), refresh)) {
            return hit;
        }
        if (hit != null && !refresh) {
            later(w.id(), () -> count(w));
            return hit;
        }
        return count(w);
    }

    private Overview count(WorkspaceRef w) {
        synchronized (locks.computeIfAbsent(w.id(), k -> new Object())) {
            Overview hit = cache.get(w.id());
            if (hit != null && usable(hit.computedAt(), true)) {
                return hit; // counted by someone else a moment ago
            }
            Overview fresh = tx.execute(s -> compute(w));
            cache.put(w.id(), fresh);
            return fresh;
        }
    }

    private AllBusinesses allBusinesses(boolean refresh) {
        AllBusinesses hit = allCache;
        if (hit != null && usable(hit.computedAt(), refresh)) {
            return hit;
        }
        if (hit != null && !refresh) {
            later(ALL, this::countAllCached);
            return hit;
        }
        return countAllCached();
    }

    private synchronized AllBusinesses countAllCached() {
        AllBusinesses hit = allCache;
        if (hit != null && usable(hit.computedAt(), true)) {
            return hit;
        }
        AllBusinesses fresh = tx.execute(s -> {
            setBased();
            return countAll();
        });
        allCache = fresh;
        return fresh;
    }

    /** One background recount per key at a time. */
    private void later(long key, Runnable recount) {
        if (!recounting.add(key)) {
            return;
        }
        try {
            background.execute(() -> {
                try {
                    recount.run();
                } catch (RuntimeException e) {
                    log.warn("Dashboard recount failed: {}", e.getMessage());
                } finally {
                    recounting.remove(key);
                }
            });
        } catch (RejectedExecutionException e) {
            recounting.remove(key);
        }
    }

    @PreDestroy
    void stop() {
        background.shutdownNow();
    }

    private void setBased() {
        SegmentSql.setBased(jdbc);
        jdbc.execute("set local work_mem = '64MB'");
    }

    // ---------------------------------------------------------------- counting

    private Overview compute(WorkspaceRef w) {
        setBased();
        Instant now = clock.instant();
        long ws = w.id();
        List<LocalDate> weeks = weekStarts(now);

        Laps lap = new Laps();
        // 1. One pass over the business's contacts: totals, new, first source type, freshness, result, trend.
        Timestamp cutoff = freshness.cutoffTs();
        // Materialized: the first-link pass is done once for the counts and the top sources.
        StringBuilder sql = new StringBuilder("with firsts as materialized (select distinct on (cb.contact_id) "
                + "cb.contact_id, cb.first_seen_at, cb.source_type, cb.source_label from contact_brands cb where "
                + "cb.workspace_id = ? order by cb.contact_id, cb.first_seen_at, cb.brand_id) select count(*), "
                + "count(*) filter (where f.first_seen_at >= ?), count(*) filter (where f.first_seen_at >= ?), "
                + "count(*) filter (where f.source_type = 'LIST_IMPORT'), count(*) filter (where f.source_type = "
                + "'MANUAL'), count(*) filter (where c.validated_at >= ?), count(*) filter (where c.validated_at < ?), "
                + "count(*) filter (where c.validated_at is null), count(*) filter (where c.validation_category = "
                + "'VALID'), count(*) filter (where c.validation_category = 'CATCH_ALL'), count(*) filter (where "
                + "c.validation_category = 'BOUNCE'), count(*) filter (where c.validation_category = 'SOFT_BOUNCE'), "
                + "count(*) filter (where c.validation_category = 'REJECT'), count(*) filter (where "
                + "c.validation_category is null)");
        List<Object> args = new ArrayList<>(List.of(ws, Timestamp.from(now.minus(Duration.ofDays(7))),
                Timestamp.from(now.minus(Duration.ofDays(30))), cutoff, cutoff));
        for (LocalDate week : weeks) {
            sql.append(", count(*) filter (where f.first_seen_at < ?)");
            args.add(end(week));
        }
        sql.append(", (select json_agg(json_build_array(t.source_type, t.source_label, t.n)) from (select "
                + "source_type, source_label, count(*) as n from firsts group by source_type, source_label order by "
                + "3 desc, 2 limit " + RECENT + ") t) from firsts f join contacts c on c.id = f.contact_id");
        int cols = 14 + weeks.size();
        List<SourceCount> top = new ArrayList<>();
        long[] row = jdbc.queryForObject(sql.toString(), (rs, n) -> {
            String json = rs.getString(cols + 1);
            if (json != null) {
                for (JsonNode t : JSON.readTree(json)) {
                    top.add(new SourceCount(t.get(0).asString(), t.get(1).asString(), t.get(2).asLong()));
                }
            }
            return longs(rs, cols);
        }, args.toArray());

        lap.mark("firsts");
        List<BrandCount> byBrand = jdbc.query("select b.public_id, b.name, b.archived_at is not null, coalesce(x.n, 0) "
                + "from brands b left join (select brand_id, count(*) as n from contact_brands where workspace_id = ? "
                + "group by brand_id) x on x.brand_id = b.id where b.workspace_id = ? and (b.archived_at is null or "
                + "x.n > 0) order by coalesce(x.n, 0) desc, lower(b.name)", (rs, n) -> new BrandCount(
                rs.getObject(1, UUID.class), rs.getString(2), rs.getBoolean(3), rs.getLong(4)), ws, ws);
        lap.mark("brands");
        Contacts contacts = new Contacts(row[0], row[1], row[2], byBrand, List.of(
                new SourceCount("CONTACT_IMPORT", null, row[0] - row[3] - row[4]), new SourceCount("LIST_IMPORT", null,
                row[3]), new SourceCount("MANUAL", null, row[4])), top);
        Map<String, Long> categories = new LinkedHashMap<>();
        categories.put("VALID", row[8]);
        categories.put("CATCH_ALL", row[9]);
        categories.put("BOUNCE", row[10]);
        categories.put("SOFT_BOUNCE", row[11]);
        categories.put("REJECT", row[12]);
        categories.put("NONE", row[13]);
        Health health = new Health(row[5], row[6], row[7], freshness.months(), categories);

        lap.mark("health");
        // 2. Do Not Email + its trend (blocks that applied here at the end of each week).
        String applies = "(s.scope = 'GLOBAL' or s.workspace_id = " + ws + ")";
        StringBuilder dsql = new StringBuilder("select count(*) filter (where s.removed_at is null and s.scope = "
                + "'GLOBAL'), count(*) filter (where s.removed_at is null and s.scope <> 'GLOBAL'), count(*) filter "
                + "(where s.removed_at is null and s.scope <> 'GLOBAL' and s.reason = 'UNSUBSCRIBE'), count(*) filter "
                + "(where s.removed_at is null and s.created_at >= ?)");
        List<Object> dargs = new ArrayList<>(List.of(Timestamp.from(now.minus(Duration.ofDays(7)))));
        for (LocalDate week : weeks) {
            dsql.append(", count(*) filter (where s.created_at < ? and (s.removed_at is null or s.removed_at >= ?))");
            Timestamp e = end(week);
            dargs.add(e);
            dargs.add(e);
        }
        dsql.append(" from suppressions s where ").append(applies);
        long[] d = jdbc.queryForObject(dsql.toString(), (rs, n) -> longs(rs, 4 + weeks.size()), dargs.toArray());
        List<Block> recentBlocks = jdbc.query("select s.email, s.scope, s.reason, b.name, s.created_at from "
                + "suppressions s left join brands b on b.id = s.brand_id where s.removed_at is null and " + applies
                + " order by s.created_at desc, s.id desc limit " + RECENT, (rs, n) -> new Block(rs.getString(1),
                rs.getString(2), rs.getString(3), rs.getString(4), rs.getTimestamp(5).toInstant()));
        DoNotEmail dne = new DoNotEmail(d[0], d[1], d[2], d[3], recentBlocks);

        List<TrendPoint> points = new ArrayList<>();
        for (int i = 0; i < weeks.size(); i++) {
            points.add(new TrendPoint(weeks.get(i), row[14 + i], d[4 + i]));
        }

        lap.mark("dne");
        // 3. Consent per brand, the ConsentService rule as joins.
        List<BrandConsent> consent = jdbc.query("""
                with lc as (select distinct on (cr.contact_id, cr.brand_id) cr.contact_id, cr.brand_id, cr.opted_in_at,
                                   cr.expires_at
                            from consent_records cr where cr.workspace_id = ?
                            order by cr.contact_id, cr.brand_id, cr.opted_in_at desc, cr.id desc),
                     u as (select c.id as contact_id, s.brand_id, max(s.created_at) as at
                           from suppressions s join contacts c on c.email = s.email
                           where s.reason = 'UNSUBSCRIBE' and s.scope in ('BRAND', 'WORKSPACE') and s.workspace_id = ?
                           group by c.id, s.brand_id),
                     st as (select cb.brand_id,
                                   case when lc.contact_id is null then 'N'
                                        when ub.at >= lc.opted_in_at or uw.at >= lc.opted_in_at then 'W'
                                        when lc.expires_at is not null and lc.expires_at <= ? then 'E'
                                        else 'V' end as s
                            from contact_brands cb
                            left join lc on lc.contact_id = cb.contact_id and lc.brand_id = cb.brand_id
                            left join u ub on ub.contact_id = cb.contact_id and ub.brand_id = cb.brand_id
                            left join u uw on uw.contact_id = cb.contact_id and uw.brand_id is null
                            where cb.workspace_id = ?)
                select b.public_id, b.name, b.consent_required, count(st.s), count(*) filter (where st.s = 'V'),
                       count(*) filter (where st.s = 'E'), count(*) filter (where st.s = 'W'),
                       count(*) filter (where st.s = 'N')
                from brands b left join st on st.brand_id = b.id
                where b.workspace_id = ? and b.archived_at is null
                group by b.id, b.public_id, b.name, b.consent_required
                order by b.consent_required desc, lower(b.name)
                """, (rs, n) -> new BrandConsent(rs.getObject(1, UUID.class), rs.getString(2), rs.getBoolean(3),
                rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8)),
                ws, ws, Timestamp.from(now), ws, ws);

        lap.mark("consent");
        // 4. Imports.
        List<ListItem> recentLists = jdbc.query("select l.public_id, l.name, l.status, l.records, (select count(*) "
                + "from list_held_rows h where h.list_id = l.id and h.status = 'HELD'), l.created_at from lists l where "
                + "l.workspace_id = ? and l.kind = 'IMPORT' order by l.created_at desc, l.id desc limit " + RECENT,
                (rs, n) -> new ListItem(
                rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getLong(5),
                rs.getTimestamp(6).toInstant()), ws);
        List<ReviewList> review = jdbc.query("select l.public_id, l.name, l.status, count(*) from list_held_rows h "
                + "join lists l on l.id = h.list_id where l.workspace_id = ? and l.kind = 'IMPORT' and h.status = 'HELD' "
                + "and l.status in "
                + "('REVIEW', 'READY') group by l.id, l.public_id, l.name, l.status order by (l.status = 'REVIEW') "
                + "desc, l.created_at desc", (rs, n) -> new ReviewList(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getString(3), rs.getLong(4)), ws);
        long held = review.stream().mapToLong(ReviewList::held).sum();
        long inReview = review.stream().filter(r -> "REVIEW".equals(r.status())).count();
        long[] dup = jdbc.queryForObject("select count(*) filter (where created_at >= ?), count(*) from lists where "
                + "workspace_id = ? and kind = 'IMPORT' and status = 'FAILED' and message like ?", (rs, n) -> longs(rs, 2),
                Timestamp.from(now.minus(Duration.ofDays(30))), ws, SAME_FILE);
        Imports imports = new Imports(recentLists, inReview, held, review.stream().limit(RECENT).toList(), dup[0],
                dup[1], true);

        lap.mark("imports");
        // 5. Validation.
        String jobCols = "select public_id, name, source, status, total, pending, created_at, finished_at from "
                + "validation_jobs where workspace_id = ? ";
        List<Job> running = jdbc.query(jobCols + "and status = 'RUNNING' order by created_at desc limit " + RECENT,
                (rs, n) -> job(rs), ws);
        List<Job> recentJobs = jdbc.query(jobCols + "and status <> 'RUNNING' order by created_at desc, id desc limit "
                + RECENT, (rs, n) -> job(rs), ws);
        Long jobs7 = jdbc.queryForObject("select count(*) from validation_jobs where workspace_id = ? and created_at >= "
                + "?", Long.class, ws, Timestamp.from(now.minus(Duration.ofDays(7))));
        Recheck recheck = jdbc.queryForObject("select enabled, daily_cap, last_run_at, last_queued, last_message from "
                + "validation_recheck where id = 1", (rs, n) -> new Recheck(rs.getBoolean(1), rs.getInt(2),
                ts(rs.getTimestamp(3)), (Integer) rs.getObject(4), rs.getString(5), null));
        if (recheck != null && recheck.enabled()) {
            recheck = new Recheck(true, recheck.dailyCap(), recheck.lastRunAt(), recheck.lastQueued(),
                    recheck.lastMessage(), nextRun(now));
        }
        Validation validation = new Validation(running, recentJobs, jobs7 == null ? 0 : jobs7, recheck);

        lap.mark("validation");
        // 6. Audiences (no segment counts or previews here: those take seconds on a big business).
        long[] ex = jdbc.queryForObject("select count(*), coalesce(sum(eligible), 0) from audience_exports where "
                + "workspace_id = ? and created_at >= ?", (rs, n) -> longs(rs, 2), ws,
                Timestamp.from(now.minus(Duration.ofDays(7))));
        List<Export> exports = jdbc.query("select e.public_id, b.name, e.eligible, e.downloads, (e.purged_at is not "
                + "null or e.expires_at <= ?), e.created_at from audience_exports e join brands b on b.id = e.brand_id "
                + "where e.workspace_id = ? order by e.created_at desc, e.id desc limit " + RECENT,
                (rs, n) -> new Export(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3), rs.getInt(4),
                        rs.getBoolean(5), rs.getTimestamp(6).toInstant()), Timestamp.from(now), ws);
        Audiences audiences = new Audiences(ex[0], ex[1], exports);

        lap.mark("audiences");
        if (lap.millis() > 1000) {
            log.info("Dashboard counted for workspace {} in {}", w.id(), lap);
        } else {
            log.debug("Dashboard counted for workspace {} in {}", w.id(), lap);
        }
        return new Overview(w.publicId(), w.name(), now, ttl.toSeconds(), contacts, health, dne, consent, imports,
                validation, audiences, new Trend(points), null);
    }

    private AllBusinesses countAll() {
        Instant now = clock.instant();
        Long distinct = jdbc.queryForObject("select count(distinct contact_id) from contact_brands", Long.class);
        Long global = jdbc.queryForObject("select count(*) from suppressions where scope = 'GLOBAL' and removed_at is "
                + "null", Long.class);
        List<WorkspaceCount> per = jdbc.query("select w.public_id, w.name, coalesce(c.n, 0), coalesce(s.n, 0) from "
                + "workspaces w left join (select workspace_id, count(distinct contact_id) as n from contact_brands "
                + "group by workspace_id) c on c.workspace_id = w.id left join (select workspace_id, count(*) as n from "
                + "suppressions where scope <> 'GLOBAL' and removed_at is null group by workspace_id) s on "
                + "s.workspace_id = w.id order by w.sort_order, lower(w.name)", (rs, n) -> new WorkspaceCount(
                rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3), rs.getLong(4)));
        return new AllBusinesses(distinct == null ? 0 : distinct, global == null ? 0 : global, per, now);
    }

    // ---------------------------------------------------------------- helpers

    /** Milliseconds per part, for the log line (which part of a slow count was slow). */
    private static final class Laps {
        private final long start = System.nanoTime();
        private long last = start;
        private final StringBuilder parts = new StringBuilder();

        void mark(String part) {
            long t = System.nanoTime();
            parts.append(part).append(' ').append((t - last) / 1_000_000).append(" ms, ");
            last = t;
        }

        long millis() {
            return (System.nanoTime() - start) / 1_000_000;
        }

        @Override
        public String toString() {
            return millis() + " ms (" + parts.substring(0, Math.max(0,
                    parts.length() - 2)) + ")";
        }
    }

    /** Mondays (UTC) of the last {@link #WEEKS} weeks, oldest first, this week last. */
    static List<LocalDate> weekStarts(Instant now) {
        LocalDate monday = now.atOffset(ZoneOffset.UTC).toLocalDate().with(TemporalAdjusters.previousOrSame(
                DayOfWeek.MONDAY));
        List<LocalDate> out = new ArrayList<>();
        for (int i = WEEKS - 1; i >= 0; i--) {
            out.add(monday.minusWeeks(i));
        }
        return out;
    }

    /** End of a week: the next Monday 00:00 UTC (for the current week: later than anything stored). */
    private static Timestamp end(LocalDate weekStart) {
        return Timestamp.from(weekStart.plusWeeks(1).atStartOfDay(ZoneOffset.UTC).toInstant());
    }

    private Instant nextRun(Instant now) {
        try {
            ZonedDateTime next = CronExpression.parse(recheckCron).next(now.atZone(ZoneOffset.UTC));
            return next == null ? null : next.toInstant();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Job job(ResultSet rs) throws SQLException {
        return new Job(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5),
                rs.getLong(6), rs.getTimestamp(7).toInstant(), ts(rs.getTimestamp(8)));
    }

    private static long[] longs(ResultSet rs, int n) throws SQLException {
        long[] out = new long[n];
        for (int i = 0; i < n; i++) {
            out[i] = rs.getLong(i + 1);
        }
        return out;
    }

    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
