package ca.nordencapital.masterdb.sendingrules;

import ca.nordencapital.masterdb.activity.ActivityAction;
import ca.nordencapital.masterdb.activity.ActivityLog;
import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.brands.BrandService;
import ca.nordencapital.masterdb.brands.BrandService.BrandRow;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import ca.nordencapital.masterdb.workspace.CurrentWorkspace;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Sending Rules (V32): who may be in an audience. One rule set per business
 * (workspace) and, optionally, per brand; every change is a new version, the
 * old ones are kept. The Audience Builder always applies the rules in force,
 * plus the checks nobody can turn off ({@link #ALWAYS}).
 */
@Service
public class SendingRulesService {

    /** When nothing was ever saved. */
    public static final Rules DEFAULTS = new Rules(false, true, 6, false, true, null);

    /** Applied to every audience whatever the rules say; shown on the page. */
    public static final List<String> ALWAYS = List.of(
            "Erased addresses are never exported.",
            "Do Not Email: global blocks, this business's and this brand's blocks.",
            "An invalid last validation result (bounce, soft bounce, reject).",
            "Valid consent when the brand is marked \"consent required\".");

    private final JdbcTemplate jdbc;
    private final BrandService brands;
    private final ActivityLog activity;
    private final Clock clock;

    public SendingRulesService(JdbcTemplate jdbc, BrandService brands, ActivityLog activity, Clock clock) {
        this.jdbc = jdbc;
        this.brands = brands;
        this.activity = activity;
        this.clock = clock;
    }

    /**
     * The adjustable rules. {@code maxEmailsPerWeek} is stored for the future sending software only (nothing sends
     * from MasterDB).
     */
    public record Rules(boolean requireConsent, boolean requireFresh, int freshMonths, boolean excludeCatchAll,
            boolean excludeUnknown, Integer maxEmailsPerWeek) {
    }

    /** One saved version. {@code inherit} (brand only): this brand follows the business rules again. */
    public record RuleSet(UUID publicId, int version, boolean inherit, Rules rules, String note, Instant createdAt,
            String createdBy) {
    }

    public record BrandRef(UUID publicId, String name, boolean archived, boolean consentRequired) {
    }

    /** The rules in force and where they come from: BRAND, BUSINESS or DEFAULT. */
    public record Effective(Long rulesId, UUID rulesPublicId, String from, Rules rules) {
    }

    public record BrandRules(BrandRef brand, RuleSet own, Effective effective) {
    }

    public record Overview(RuleSet business, Effective businessEffective, List<BrandRules> brands,
            List<String> always) {
    }

    /** {@code brandId} null = the business rules. */
    public record SaveRequest(UUID brandId, Boolean inherit, Boolean requireConsent, Boolean requireFresh,
            Integer freshMonths, Boolean excludeCatchAll, Boolean excludeUnknown, Integer maxEmailsPerWeek,
            String note) {
    }

    record Row(long id, RuleSet set) {
    }

    private static final RowMapper<Row> ROW = (rs, n) -> new Row(rs.getLong("id"), new RuleSet(
            rs.getObject("public_id", UUID.class), rs.getInt("version"), rs.getBoolean("inherit"), new Rules(
            rs.getBoolean("require_consent"), rs.getBoolean("require_fresh"), rs.getInt("fresh_months"),
            rs.getBoolean("exclude_catch_all"), rs.getBoolean("exclude_unknown"),
            (Integer) rs.getObject("max_emails_per_week")), rs.getString("note"),
            rs.getTimestamp("created_at").toInstant(), rs.getString("actor_label")));

    // ---- read --------------------------------------------------------------------

    @Transactional(readOnly = true)
    public Overview overview() {
        long workspace = CurrentWorkspace.id();
        Row business = latest(workspace, null);
        Effective be = business == null ? new Effective(null, null, "DEFAULT", DEFAULTS)
                : new Effective(business.id(), business.set().publicId(), "BUSINESS", business.set().rules());
        List<BrandRules> list = jdbc.query("select * from brands where workspace_id = ? order by archived_at is not "
                + "null, lower(name)", BrandService.MAPPER, workspace).stream().map(b -> {
                    Row own = latest(workspace, b.id());
                    return new BrandRules(ref(b), own == null ? null : own.set(), effective(own, be));
                }).toList();
        return new Overview(business == null ? null : business.set(), be, list, ALWAYS);
    }

    /** Every version, newest first: of the business rules ({@code brandId} null) or of one brand. */
    @Transactional(readOnly = true)
    public List<RuleSet> history(UUID brandId) {
        long workspace = CurrentWorkspace.id();
        Long brand = brandId == null ? null : brands.find(brandId).id();
        return jdbc.query("select * from sending_rules where workspace_id = ? and coalesce(brand_id, 0) = ? order by "
                + "version desc", ROW, workspace, brand == null ? 0L : brand).stream().map(Row::set).toList();
    }

    /** The rules in force for a brand of the current workspace (the Audience Builder). */
    public Effective effectiveFor(BrandRow brand) {
        Row business = latest(brand.workspaceId(), null);
        Effective be = business == null ? new Effective(null, null, "DEFAULT", DEFAULTS)
                : new Effective(business.id(), business.set().publicId(), "BUSINESS", business.set().rules());
        return effective(latest(brand.workspaceId(), brand.id()), be);
    }

    // ---- change ------------------------------------------------------------------

    /**
     * A new version for the business or one brand. Fields left out keep the values in force; {@code inherit} true
     * (brand only) makes the brand follow the business rules again.
     */
    @Transactional
    public Overview save(AuthPrincipal caller, SaveRequest req) {
        long workspace = CurrentWorkspace.id();
        BrandRow brand = req.brandId() == null ? null : brands.find(req.brandId());
        boolean inherit = Boolean.TRUE.equals(req.inherit());
        if (inherit && brand == null) {
            throw BadRequestException.validation("inherit", "only a brand can follow the business rules");
        }
        // One writer at a time per business (version numbers).
        jdbc.queryForObject("select id from workspaces where id = ? for update", Long.class, workspace);
        Effective before = brand == null ? overview().businessEffective() : effectiveFor(brand);
        Rules base = before.rules();
        Rules r = new Rules(or(req.requireConsent(), base.requireConsent()), or(req.requireFresh(),
                base.requireFresh()), req.freshMonths() == null ? base.freshMonths() : req.freshMonths(),
                or(req.excludeCatchAll(), base.excludeCatchAll()), or(req.excludeUnknown(), base.excludeUnknown()),
                req.maxEmailsPerWeek() == null ? base.maxEmailsPerWeek() : req.maxEmailsPerWeek() == 0 ? null
                        : req.maxEmailsPerWeek());
        if (r.freshMonths() < 1 || r.freshMonths() > 24) {
            throw BadRequestException.validation("freshMonths", "must be 1 to 24");
        }
        if (r.maxEmailsPerWeek() != null && (r.maxEmailsPerWeek() < 1 || r.maxEmailsPerWeek() > 50)) {
            throw BadRequestException.validation("maxEmailsPerWeek", "must be 1 to 50 (0 or empty = no cap)");
        }
        String note = req.note() == null || req.note().isBlank() ? null : req.note().strip();
        if (note != null && note.length() > 300) {
            throw BadRequestException.validation("note", "is longer than 300 characters");
        }
        Integer last = jdbc.queryForObject("select max(version) from sending_rules where workspace_id = ? and "
                + "coalesce(brand_id, 0) = ?", Integer.class, workspace, brand == null ? 0L : brand.id());
        int version = last == null ? 1 : last + 1;
        jdbc.update("insert into sending_rules (workspace_id, brand_id, version, inherit, require_consent, "
                + "require_fresh, fresh_months, exclude_catch_all, exclude_unknown, max_emails_per_week, note, "
                + "created_at, actor_public_id, actor_label) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)", workspace,
                brand == null ? null : brand.id(), version, inherit, r.requireConsent(), r.requireFresh(),
                r.freshMonths(), r.excludeCatchAll(), r.excludeUnknown(), r.maxEmailsPerWeek(), note,
                Timestamp.from(clock.instant()), caller.userPublicId(), cut(caller.email()));
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("brand", brand == null ? "Business default" : brand.name());
        d.put("version", version);
        d.put("before", describe(before.rules()));
        d.put("after", inherit ? "follows the business rules" : describe(r));
        if (note != null) {
            d.put("note", note);
        }
        activity.record(ActivityAction.SENDING_RULES_CHANGED, Party.of(caller), Party.label(brand == null
                ? "Sending rules" : "Sending rules: " + brand.name()), d);
        return overview();
    }

    // ---- helpers -------------------------------------------------------------------

    private Row latest(long workspace, Long brandId) {
        return jdbc.query("select * from sending_rules where workspace_id = ? and coalesce(brand_id, 0) = ? order by "
                + "version desc limit 1", ROW, workspace, brandId == null ? 0L : brandId).stream().findFirst()
                .orElse(null);
    }

    private static Effective effective(Row own, Effective business) {
        if (own == null || own.set().inherit()) {
            return business;
        }
        return new Effective(own.id(), own.set().publicId(), "BRAND", own.set().rules());
    }

    private static BrandRef ref(BrandRow b) {
        return new BrandRef(b.publicId(), b.name(), b.archived(), b.consentRequired());
    }

    static String describe(Rules r) {
        return "consent " + (r.requireConsent() ? "always" : "where required") + ", fresh "
                + (r.requireFresh() ? r.freshMonths() + " months" : "off") + ", catch-all "
                + (r.excludeCatchAll() ? "out" : "in") + ", unknown " + (r.excludeUnknown() ? "out" : "in")
                + ", cap " + (r.maxEmailsPerWeek() == null ? "none" : r.maxEmailsPerWeek() + "/week");
    }

    private static boolean or(Boolean v, boolean dflt) {
        return v == null ? dflt : v;
    }

    private static String cut(String v) {
        return v == null ? null : v.length() <= 254 ? v : v.substring(0, 254);
    }
}
