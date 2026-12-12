package ca.nordencapital.masterdb.audiences;

import ca.nordencapital.masterdb.activity.ActivityAction;
import ca.nordencapital.masterdb.activity.ActivityLog;
import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.brands.BrandService;
import ca.nordencapital.masterdb.brands.BrandService.BrandRow;
import ca.nordencapital.masterdb.consent.ConsentSql;
import ca.nordencapital.masterdb.contacts.ErasedEmails;
import ca.nordencapital.masterdb.segments.SegmentService;
import ca.nordencapital.masterdb.segments.SegmentService.Pinned;
import ca.nordencapital.masterdb.segments.SegmentSql;
import ca.nordencapital.masterdb.segments.SegmentSql.Built;
import ca.nordencapital.masterdb.sendingrules.SendingRulesService;
import ca.nordencapital.masterdb.sendingrules.SendingRulesService.Effective;
import ca.nordencapital.masterdb.sendingrules.SendingRulesService.Rules;
import ca.nordencapital.masterdb.web.error.ApiException;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import ca.nordencapital.masterdb.web.error.ErrorCode;
import ca.nordencapital.masterdb.web.error.NotFoundException;
import ca.nordencapital.masterdb.workspace.CurrentWorkspace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Audience Builder (V33): a brand + segments to include and exclude, with the
 * brand's Sending Rules applied in a fixed order, counted and exported as a
 * CSV in single set-based statements (no loop per contact). Nobody can skip
 * a rule: the request has no switch for it. NOTHING IS SENT; there is no
 * connection to any sending software. An export keeps only contact ids, so it
 * can be downloaded again for {@code app.audiences.keep-days} days.
 */
@Service
public class AudienceService {

    private static final Logger log = LoggerFactory.getLogger(AudienceService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** The rules in the order they are applied; each removes from what the ones before left. */
    public static final List<String> ORDER = List.of("ERASED", "BLOCKED", "INVALID", "NO_CONSENT", "NOT_FRESH",
            "UNKNOWN", "CATCH_ALL");

    private final JdbcTemplate jdbc;
    private final BrandService brands;
    private final SegmentService segments;
    private final SegmentSql segmentSql;
    private final SendingRulesService rules;
    private final ActivityLog activity;
    private final Clock clock;
    private final int keepDays;

    public AudienceService(JdbcTemplate jdbc, BrandService brands, SegmentService segments, SegmentSql segmentSql,
            SendingRulesService rules, ActivityLog activity, Clock clock,
            @Value("${app.audiences.keep-days:7}") int keepDays) {
        this.jdbc = jdbc;
        this.brands = brands;
        this.segments = segments;
        this.segmentSql = segmentSql;
        this.rules = rules;
        this.activity = activity;
        this.clock = clock;
        this.keepDays = keepDays;
    }

    public record AudienceRequest(UUID brandId, List<UUID> include, List<UUID> exclude) {
    }

    public record BrandRef(UUID publicId, String name) {
    }

    public record SegmentRef(UUID publicId, String name, int version) {
    }

    /** One rule: {@code applied} false when the rules in force turn it off (it then removes nobody). */
    public record Step(String rule, String label, boolean applied, long removed, long remaining) {
    }

    /** {@code matched}: linked to the brand and picked by the segments; {@code eligible}: what is left. */
    public record Preview(BrandRef brand, List<SegmentRef> include, List<SegmentRef> exclude, long matched,
            List<Step> steps, long eligible, Effective rules, boolean brandConsentRequired) {
    }

    public record ExportView(UUID publicId, BrandRef brand, List<SegmentRef> include, List<SegmentRef> exclude,
            long matched, List<Step> steps, long eligible, Map<String, Object> rules, Instant createdAt,
            String createdBy, Instant expiresAt, boolean available, int downloads) {
    }

    /** 410 {@code EXPORT_EXPIRED}: the export's rows were purged after its download time. */
    public static class ExpiredException extends ApiException {
        public ExpiredException() {
            super(HttpStatus.GONE, ErrorCode.EXPORT_EXPIRED, "This export can no longer be downloaded (kept for a "
                    + "limited time). Build it again.", null);
        }
    }

    private record Plan(BrandRow brand, List<Pinned> include, List<Pinned> exclude, Effective rules,
            boolean consent, String sql, List<Object> args) {
    }

    // ---- preview / export ------------------------------------------------------------

    @Transactional(readOnly = true)
    public Preview preview(AudienceRequest req) {
        Plan p = plan(req);
        SegmentSql.setBased(jdbc);
        Map<String, Long> counts = new LinkedHashMap<>();
        jdbc.query(p.sql() + " select reason, count(*) from judged group by reason", rs -> {
            counts.put(rs.getString(1) == null ? "OK" : rs.getString(1), rs.getLong(2));
        }, p.args().toArray());
        return toPreview(p, counts);
    }

    /**
     * Builds the audience and keeps its contact ids for the download: one statement fills the export's rows and
     * counts every reason. Logged with the counts and segment versions, never an address.
     */
    @Transactional
    public ExportView export(AuthPrincipal caller, AudienceRequest req) {
        Plan p = plan(req);
        SegmentSql.setBased(jdbc);
        Instant now = clock.instant();
        long id = jdbc.queryForObject("insert into audience_exports (workspace_id, brand_id, include, exclude, "
                + "rules_id, rules, counts, eligible, created_at, expires_at, actor_public_id, actor_label) values "
                + "(?,?,?::jsonb,?::jsonb,?,?::jsonb,'{}'::jsonb,0,?,?,?,?) returning id", Long.class,
                p.brand().workspaceId(), p.brand().id(), json(refs(p.include())), json(refs(p.exclude())),
                p.rules().rulesId(), json(rulesJson(p)), Timestamp.from(now),
                Timestamp.from(now.plus(Duration.ofDays(keepDays))), caller.userPublicId(), cut(caller.email()));
        Map<String, Long> counts = new LinkedHashMap<>();
        jdbc.query(p.sql() + ", kept as (insert into audience_export_members (export_id, contact_id) select " + id
                + ", id from judged where reason is null) select reason, count(*) from judged group by reason", rs -> {
                    counts.put(rs.getString(1) == null ? "OK" : rs.getString(1), rs.getLong(2));
                }, p.args().toArray());
        Preview pv = toPreview(p, counts);
        Map<String, Object> c = countsJson(pv);
        jdbc.update("update audience_exports set counts = ?::jsonb, eligible = ? where id = ?", json(c), pv.eligible(),
                id);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("brand", p.brand().name());
        d.put("include", refs(p.include()));
        d.put("exclude", refs(p.exclude()));
        d.put("rules", rulesJson(p));
        d.put("counts", c);
        UUID publicId = jdbc.queryForObject("select public_id from audience_exports where id = ?", UUID.class, id);
        d.put("export", publicId.toString());
        activity.record(ActivityAction.AUDIENCE_EXPORTED, Party.of(caller), new Party(publicId, "Audience: "
                + p.brand().name()), d);
        return view(id);
    }

    /**
     * Streams the export's CSV (email, first_name, last_name): its kept contacts that still exist and are not on
     * Do Not Email now (a block added since the export is respected). {@code start} runs once the export is found.
     * Returns how many rows went out. Logged.
     */
    @Transactional
    public int download(AuthPrincipal caller, UUID publicId, Consumer<ExportView> start, Consumer<String[]> sink) {
        ExportView v = viewOf(publicId);
        if (!v.available()) {
            throw new ExpiredException();
        }
        long id = jdbc.queryForObject("select id from audience_exports where public_id = ?", Long.class, publicId);
        BrandRow brand = brands.find(v.brand().publicId());
        start.accept(v);
        SegmentSql.setBased(jdbc);
        int[] n = {0};
        jdbc.query(con -> {
            var ps = con.prepareStatement("select c.email, c.first_name, c.last_name from audience_export_members m "
                    + "join contacts c on c.id = m.contact_id where m.export_id = " + id + " and not exists (select 1 "
                    + "from suppressions bs where bs.email = c.email and " + SegmentSql.blockedFor("bs",
                    brand.workspaceId(), String.valueOf(brand.id())) + ") order by c.email");
            ps.setFetchSize(5000);
            return ps;
        }, rs -> {
            sink.accept(new String[] {rs.getString(1), rs.getString(2), rs.getString(3)});
            n[0]++;
        });
        jdbc.update("update audience_exports set downloads = downloads + 1 where id = ?", id);
        activity.record(ActivityAction.AUDIENCE_DOWNLOADED, Party.of(caller), new Party(publicId, "Audience: "
                + brand.name()), Map.of("export", publicId.toString(), "rows", n[0]));
        return n[0];
    }

    @Transactional(readOnly = true)
    public List<ExportView> exports() {
        return jdbc.queryForList("select id from audience_exports where workspace_id = ? order by created_at desc, id "
                + "desc limit 100", Long.class, CurrentWorkspace.id()).stream().map(this::view).toList();
    }

    @Transactional(readOnly = true)
    public ExportView one(UUID publicId) {
        return viewOf(publicId);
    }

    /** Hourly: the rows of exports past their download time are deleted (counts and log entries stay). */
    @Scheduled(cron = "${app.audiences.purge-cron:0 10 * * * *}", zone = "UTC")
    @Transactional
    public int purgeExpired() {
        Timestamp now = Timestamp.from(clock.instant());
        List<Long> ids = jdbc.queryForList("select id from audience_exports where purged_at is null and expires_at <= "
                + "?", Long.class, now);
        for (Long id : ids) {
            jdbc.update("delete from audience_export_members where export_id = ?", id);
            jdbc.update("update audience_exports set purged_at = ? where id = ?", now, id);
        }
        if (!ids.isEmpty()) {
            log.info("Purged the rows of {} expired audience export(s)", ids.size());
        }
        return ids.size();
    }

    // ---- the query -------------------------------------------------------------------

    /**
     * {@code with cand as (…), judged as (…)}: cand = contacts linked to the brand, in any included segment and in
     * no excluded one; judged = each with the first rule it fails (null = eligible). Joins only: erased hashes, the
     * brand's active blocks and the valid-consent set are joined as whole sets, so the planner can hash them.
     */
    private Plan plan(AudienceRequest req) {
        if (req.brandId() == null) {
            throw BadRequestException.validation("brandId", "is required");
        }
        BrandRow brand = brands.usable("brandId", req.brandId());
        List<UUID> inc = req.include() == null ? List.of() : req.include().stream().distinct().toList();
        List<UUID> exc = req.exclude() == null ? List.of() : req.exclude().stream().distinct().toList();
        if (inc.isEmpty()) {
            throw BadRequestException.validation("include", "pick at least one segment");
        }
        Set<UUID> both = new HashSet<>(inc);
        both.retainAll(exc);
        if (!both.isEmpty()) {
            throw BadRequestException.validation("exclude", "a segment can't be included and excluded");
        }
        if (inc.size() + exc.size() > 20) {
            throw BadRequestException.validation("include", "at most 20 segments in all");
        }
        List<Pinned> include = segments.pinned("include", inc);
        List<Pinned> exclude = segments.pinned("exclude", exc);
        long workspace = brand.workspaceId();
        Effective eff = rules.effectiveFor(brand);
        Rules r = eff.rules();
        boolean consent = brand.consentRequired() || r.requireConsent();

        List<Object> args = new ArrayList<>();
        List<String> inSql = new ArrayList<>();
        for (Pinned p : include) {
            Built b = segmentSql.build(p.definition(), workspace, false);
            inSql.add(b.sql());
            args.addAll(b.args());
        }
        StringBuilder cand = new StringBuilder("with cand as materialized (select c.id, c.email, c.validated_at, "
                + "c.validation_category from contacts c where exists (select 1 from contact_brands cb where "
                + "cb.contact_id = c.id and cb.brand_id = " + brand.id() + ") and c.id in (" + String.join(" union ",
                inSql) + ")");
        if (!exclude.isEmpty()) {
            List<String> exSql = new ArrayList<>();
            for (Pinned p : exclude) {
                Built b = segmentSql.build(p.definition(), workspace, false);
                exSql.add(b.sql());
                args.addAll(b.args());
            }
            cand.append(" and not exists (select 1 from (").append(String.join(" union ", exSql))
                    .append(") xs where xs.id = c.id)");
        }
        cand.append(")");

        StringBuilder cases = new StringBuilder("case when er.email_hash is not null then 'ERASED' when bl.email is "
                + "not null then 'BLOCKED' when cand.validation_category in ('BOUNCE', 'SOFT_BOUNCE', 'REJECT') then "
                + "'INVALID'");
        if (consent) {
            cases.append(" when cv.contact_id is null then 'NO_CONSENT'");
        }
        if (r.requireFresh()) {
            cases.append(" when cand.validated_at is null or cand.validated_at < ? then 'NOT_FRESH'");
            args.add(Timestamp.from(clock.instant().atOffset(ZoneOffset.UTC).minusMonths(r.freshMonths())
                    .toInstant()));
        }
        if (r.excludeUnknown()) {
            cases.append(" when cand.validation_category is null then 'UNKNOWN'");
        }
        if (r.excludeCatchAll()) {
            cases.append(" when cand.validation_category = 'CATCH_ALL' then 'CATCH_ALL'");
        }
        cases.append(" end as reason");
        StringBuilder judged = new StringBuilder(", judged as (select cand.id, " + cases + " from cand left join "
                + "erased_emails er on er.email_hash = " + ErasedEmails.sql("cand.email") + " left join (select "
                + "distinct bs.email from suppressions bs where " + SegmentSql.blockedFor("bs", workspace,
                String.valueOf(brand.id())) + ") bl on bl.email = cand.email");
        if (consent) {
            judged.append(" left join (").append(ConsentSql.validContactIds(workspace, String.valueOf(brand.id())))
                    .append(") cv on cv.contact_id = cand.id");
            args.add(Timestamp.from(clock.instant()));
        }
        judged.append(")");
        return new Plan(brand, include, exclude, eff, consent, cand + judged.toString(), args);
    }

    private Preview toPreview(Plan p, Map<String, Long> counts) {
        long matched = counts.values().stream().mapToLong(Long::longValue).sum();
        Rules r = p.rules().rules();
        List<Step> steps = new ArrayList<>();
        long remaining = matched;
        for (String rule : ORDER) {
            boolean applied = switch (rule) {
                case "NO_CONSENT" -> p.consent();
                case "NOT_FRESH" -> r.requireFresh();
                case "UNKNOWN" -> r.excludeUnknown();
                case "CATCH_ALL" -> r.excludeCatchAll();
                default -> true;
            };
            long removed = counts.getOrDefault(rule, 0L);
            remaining -= removed;
            steps.add(new Step(rule, label(rule, r, p.brand()), applied, removed, remaining));
        }
        return new Preview(new BrandRef(p.brand().publicId(), p.brand().name()), segRefs(p.include()),
                segRefs(p.exclude()), matched, steps, counts.getOrDefault("OK", 0L), p.rules(),
                p.brand().consentRequired());
    }

    static String label(String rule, Rules r, BrandRow brand) {
        return switch (rule) {
            case "ERASED" -> "Erased (right to be forgotten)";
            case "BLOCKED" -> "Do Not Email (global, business or " + brand.name() + ")";
            case "INVALID" -> "Invalid last result (bounce, soft bounce, reject)";
            case "NO_CONSENT" -> "No valid consent for " + brand.name();
            case "NOT_FRESH" -> "Not validated in the last " + r.freshMonths() + " months";
            case "UNKNOWN" -> "No conclusive validation result";
            case "CATCH_ALL" -> "Catch-all domain";
            default -> rule;
        };
    }

    // ---- views -------------------------------------------------------------------

    private ExportView viewOf(UUID publicId) {
        List<Long> ids = jdbc.queryForList("select id from audience_exports where public_id = ?", Long.class,
                publicId);
        if (ids.isEmpty()) {
            throw new NotFoundException("This export is not in MasterDB.");
        }
        Long ws = jdbc.queryForObject("select workspace_id from audience_exports where id = ?", Long.class,
                ids.getFirst());
        CurrentWorkspace.check(ws, "This export is not in this workspace.");
        return view(ids.getFirst());
    }

    @SuppressWarnings("unchecked")
    private ExportView view(long id) {
        return jdbc.queryForObject("select e.*, b.public_id as brand_public_id, b.name as brand_name from "
                + "audience_exports e join brands b on b.id = e.brand_id where e.id = ?", (rs, n) -> {
                    Map<String, Object> counts = map(rs.getString("counts"));
                    List<Step> steps = new ArrayList<>();
                    Object raw = counts.get("steps");
                    if (raw instanceof List<?> list) {
                        for (Object o : list) {
                            Map<String, Object> s = (Map<String, Object>) o;
                            steps.add(new Step((String) s.get("rule"), (String) s.get("label"),
                                    Boolean.TRUE.equals(s.get("applied")), num(s.get("removed")),
                                    num(s.get("remaining"))));
                        }
                    }
                    Instant expires = rs.getTimestamp("expires_at").toInstant();
                    boolean available = rs.getTimestamp("purged_at") == null && expires.isAfter(clock.instant());
                    return new ExportView(rs.getObject("public_id", UUID.class), new BrandRef(
                            rs.getObject("brand_public_id", UUID.class), rs.getString("brand_name")),
                            segs(rs.getString("include")), segs(rs.getString("exclude")), num(counts.get("matched")),
                            steps, rs.getLong("eligible"), map(rs.getString("rules")),
                            rs.getTimestamp("created_at").toInstant(), rs.getString("actor_label"), expires, available,
                            rs.getInt("downloads"));
                }, id);
    }

    private static Map<String, Object> countsJson(Preview pv) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("matched", pv.matched());
        Map<String, Object> removed = new LinkedHashMap<>();
        List<Map<String, Object>> steps = new ArrayList<>();
        for (Step s : pv.steps()) {
            removed.put(s.rule(), s.removed());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("rule", s.rule());
            m.put("label", s.label());
            m.put("applied", s.applied());
            m.put("removed", s.removed());
            m.put("remaining", s.remaining());
            steps.add(m);
        }
        c.put("removed", removed);
        c.put("eligible", pv.eligible());
        c.put("steps", steps);
        return c;
    }

    private static Map<String, Object> rulesJson(Plan p) {
        Map<String, Object> m = new LinkedHashMap<>();
        Rules r = p.rules().rules();
        m.put("from", p.rules().from());
        m.put("rulesId", p.rules().rulesPublicId() == null ? null : p.rules().rulesPublicId().toString());
        m.put("brandConsentRequired", p.brand().consentRequired());
        m.put("requireConsent", r.requireConsent());
        m.put("requireFresh", r.requireFresh());
        m.put("freshMonths", r.freshMonths());
        m.put("excludeCatchAll", r.excludeCatchAll());
        m.put("excludeUnknown", r.excludeUnknown());
        m.put("maxEmailsPerWeek", r.maxEmailsPerWeek());
        return m;
    }

    private static List<Map<String, Object>> refs(List<Pinned> pins) {
        return pins.stream().map(p -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("segment", p.publicId().toString());
            m.put("name", p.name());
            m.put("version", p.version());
            return m;
        }).toList();
    }

    private static List<SegmentRef> segRefs(List<Pinned> pins) {
        return pins.stream().map(p -> new SegmentRef(p.publicId(), p.name(), p.version())).toList();
    }

    private static List<SegmentRef> segs(String json) {
        List<Map<String, Object>> raw = JSON.readValue(json, new TypeReference<List<Map<String, Object>>>() { });
        return raw.stream().map(m -> new SegmentRef(UUID.fromString((String) m.get("segment")), (String) m.get("name"),
                (int) num(m.get("version")))).toList();
    }

    private static Map<String, Object> map(String json) {
        return JSON.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() { });
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    private static String json(Object o) {
        return JSON.writeValueAsString(o);
    }

    private static String cut(String v) {
        return v == null ? null : v.length() <= 254 ? v : v.substring(0, 254);
    }
}
