package ca.nordencapital.masterdb.brands;

import ca.nordencapital.masterdb.activity.ActivityAction;
import ca.nordencapital.masterdb.activity.ActivityLog;
import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.web.error.ApiException;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import ca.nordencapital.masterdb.web.error.ErrorCode;
import ca.nordencapital.masterdb.web.error.NotFoundException;
import ca.nordencapital.masterdb.workspace.CurrentWorkspace;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.IDN;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Brands of the current workspace (V25): list, add, edit (rename, domains,
 * time zone, language), archive and restore. Never deleted.
 */
@Service
public class BrandService {

    static final int NAME_MAX = 80;
    static final Set<String> LANGUAGES = Set.of("en", "fr");
    private static final Pattern DOMAIN = Pattern.compile("(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}");

    private final JdbcTemplate jdbc;
    private final ActivityLog activity;
    private final Clock clock;

    public BrandService(JdbcTemplate jdbc, ActivityLog activity, Clock clock) {
        this.jdbc = jdbc;
        this.activity = activity;
        this.clock = clock;
    }

    /** One row of {@code brands} (internal ids never leave the API). */
    public record BrandRow(long id, UUID publicId, long workspaceId, String name, String domain, String sendingDomain,
            String timeZone, String language, Instant archivedAt, Instant createdAt, boolean consentRequired) {
        public boolean archived() {
            return archivedAt != null;
        }
    }

    public static final RowMapper<BrandRow> MAPPER = (rs, n) -> new BrandRow(rs.getLong("id"),
            rs.getObject("public_id", UUID.class), rs.getLong("workspace_id"), rs.getString("name"),
            rs.getString("domain"), rs.getString("sending_domain"), rs.getString("time_zone"),
            rs.getString("language"), ts(rs.getTimestamp("archived_at")), ts(rs.getTimestamp("created_at")),
            rs.getBoolean("consent_required"));

    /**
     * A brand as the API shows it, with how many contacts and lists use it.
     * {@code consentRequired}: imports hold the rows without valid consent for this brand.
     */
    public record BrandView(UUID publicId, String name, String domain, String sendingDomain, String timeZone,
            String language, boolean archived, Instant archivedAt, long contacts, long lists, Instant createdAt,
            boolean consentRequired) {
    }

    /** Just enough to pick a brand (any user working in the workspace). */
    public record BrandOption(UUID publicId, String name, boolean archived) {
    }

    /** {@code consentRequired} null = off for a new brand, unchanged on an edit. */
    public record BrandRequest(String name, String domain, String sendingDomain, String timeZone, String language,
            Boolean consentRequired) {
        public BrandRequest(String name, String domain, String sendingDomain, String timeZone, String language) {
            this(name, domain, sendingDomain, timeZone, language, null);
        }
    }

    /** 409 {@code BRAND_ARCHIVED}: an archived brand can't take new lists or contacts. */
    public static class ArchivedException extends ApiException {
        public ArchivedException(String name) {
            super(HttpStatus.CONFLICT, ErrorCode.BRAND_ARCHIVED, "\"" + name + "\" is archived. Restore it first, "
                    + "or pick another brand.", null);
        }
    }

    // ---- read --------------------------------------------------------------------

    /** The current workspace's brands, active first, then by name. {@code archived} false = active only. */
    @Transactional(readOnly = true)
    public List<BrandView> list(boolean archived) {
        return jdbc.query("select b.*, (select count(*) from contact_brands cb where cb.brand_id = b.id) as contacts, "
                + "(select count(*) from lists l where l.brand_id = b.id) as lists from brands b where b.workspace_id = ?"
                + (archived ? "" : " and b.archived_at is null") + " order by b.archived_at is not null, lower(b.name)",
                (rs, n) -> view(MAPPER.mapRow(rs, n), rs.getLong("contacts"), rs.getLong("lists")),
                CurrentWorkspace.id());
    }

    @Transactional(readOnly = true)
    public List<BrandOption> options() {
        return jdbc.query("select public_id, name, archived_at from brands where workspace_id = ? order by "
                + "archived_at is not null, lower(name)", (rs, n) -> new BrandOption(rs.getObject(1, UUID.class),
                rs.getString(2), rs.getTimestamp(3) != null), CurrentWorkspace.id());
    }

    @Transactional(readOnly = true)
    public BrandView get(UUID publicId) {
        return view(find(publicId));
    }

    /**
     * A brand of the current workspace by public id: 404 when it is unknown or
     * in another workspace the caller may use, 403 when the caller may not use
     * that workspace.
     */
    public BrandRow find(UUID publicId) {
        BrandRow b = jdbc.query("select * from brands where public_id = ?", MAPPER, publicId).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("This brand is not in MasterDB."));
        CurrentWorkspace.check(b.workspaceId(), "This brand is not in this workspace.");
        return b;
    }

    /** For a new list or contact: a brand of the current workspace that is not archived (400 for another one). */
    public BrandRow usable(String field, UUID publicId) {
        BrandRow b = jdbc.query("select * from brands where public_id = ? and workspace_id = ?", MAPPER, publicId,
                CurrentWorkspace.id()).stream().findFirst()
                .orElseThrow(() -> BadRequestException.validation(field, "is not a brand of this workspace"));
        if (b.archived()) {
            throw new ArchivedException(b.name());
        }
        return b;
    }

    /** By internal id, any workspace (background work and views). */
    public BrandRow byId(long id) {
        return jdbc.query("select * from brands where id = ?", MAPPER, id).stream().findFirst().orElse(null);
    }

    // ---- change ------------------------------------------------------------------

    @Transactional
    public BrandView create(AuthPrincipal caller, BrandRequest req) {
        long workspace = CurrentWorkspace.id();
        Clean c = clean(req, null, workspace);
        Timestamp now = Timestamp.from(clock.instant());
        boolean consent = Boolean.TRUE.equals(req.consentRequired());
        UUID publicId = jdbc.queryForObject("insert into brands (workspace_id, name, domain, sending_domain, time_zone, "
                + "language, consent_required, created_at, updated_at) values (?,?,?,?,?,?,?,?,?) returning public_id",
                UUID.class, workspace, c.name, c.domain, c.sendingDomain, c.timeZone, c.language, consent, now, now);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("brand", String.valueOf(publicId));
        if (c.domain != null) {
            d.put("domain", c.domain);
        }
        if (consent) {
            d.put("consentRequired", true);
        }
        activity.record(ActivityAction.BRAND_CREATED, Party.of(caller), Party.label(c.name), d);
        return get(publicId);
    }

    @Transactional
    public BrandView update(AuthPrincipal caller, UUID publicId, BrandRequest req) {
        BrandRow b = find(publicId);
        Clean c = clean(req, b, b.workspaceId());
        boolean consent = req.consentRequired() == null ? b.consentRequired() : req.consentRequired();
        jdbc.update("update brands set name = ?, domain = ?, sending_domain = ?, time_zone = ?, language = ?, "
                + "consent_required = ?, updated_at = ? where id = ?", c.name, c.domain, c.sendingDomain, c.timeZone,
                c.language, consent, Timestamp.from(clock.instant()), b.id());
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("brand", publicId.toString());
        changed(d, "name", b.name(), c.name);
        changed(d, "domain", b.domain(), c.domain);
        changed(d, "sendingDomain", b.sendingDomain(), c.sendingDomain);
        changed(d, "timeZone", b.timeZone(), c.timeZone);
        changed(d, "language", b.language(), c.language);
        if (consent != b.consentRequired()) {
            d.put("consentRequired", b.consentRequired() + " → " + consent);
        }
        if (d.size() > 1) {
            activity.record(ActivityAction.BRAND_UPDATED, Party.of(caller), Party.label(c.name), d);
        }
        return get(publicId);
    }

    /** Archive ({@code archived} true) or restore. Contacts and lists keep their link either way. */
    @Transactional
    public BrandView archive(AuthPrincipal caller, UUID publicId, boolean archived) {
        BrandRow b = find(publicId);
        if (b.archived() != archived) {
            Timestamp now = Timestamp.from(clock.instant());
            jdbc.update("update brands set archived_at = ?, updated_at = ? where id = ?", archived ? now : null, now,
                    b.id());
            activity.record(archived ? ActivityAction.BRAND_ARCHIVED : ActivityAction.BRAND_RESTORED, Party.of(caller),
                    Party.label(b.name()), Map.of("brand", publicId.toString()));
        }
        return get(publicId);
    }

    // ---- helpers -------------------------------------------------------------------

    private record Clean(String name, String domain, String sendingDomain, String timeZone, String language) {
    }

    /** Checks and tidies a request; {@code before} null for a new brand (missing fields get the defaults). */
    private Clean clean(BrandRequest req, BrandRow before, long workspace) {
        String name = req.name() == null ? "" : req.name().strip().replaceAll("\\s+", " ");
        if (name.isEmpty()) {
            throw BadRequestException.validation("name", "is required");
        }
        if (name.length() > NAME_MAX) {
            throw BadRequestException.validation("name", "is longer than " + NAME_MAX + " characters");
        }
        Long self = before == null ? -1L : before.id();
        Integer clash = jdbc.queryForObject("select count(*) from brands where workspace_id = ? and lower(btrim(name)) "
                + "= ? and id <> ?", Integer.class, workspace, name.toLowerCase(Locale.ROOT), self);
        if (clash != null && clash > 0) {
            throw BadRequestException.validation("name", "another brand of this workspace already has this name");
        }
        String domain = domain("domain", req.domain());
        String sending = domain("sendingDomain", req.sendingDomain());
        if (domain != null && taken("domain", domain, self)) {
            throw BadRequestException.validation("domain", "another brand already uses this domain");
        }
        if (sending != null && taken("sending_domain", sending, self)) {
            throw BadRequestException.validation("sendingDomain", "another brand already sends from this domain");
        }
        String zone = req.timeZone() == null || req.timeZone().isBlank()
                ? (before == null ? "America/Toronto" : before.timeZone()) : req.timeZone().trim();
        try {
            zone = ZoneId.of(zone).getId();
        } catch (DateTimeException e) {
            throw BadRequestException.validation("timeZone", "must be a time zone such as America/Toronto");
        }
        String language = req.language() == null || req.language().isBlank()
                ? (before == null ? "en" : before.language()) : req.language().trim().toLowerCase(Locale.ROOT);
        if (!LANGUAGES.contains(language)) {
            throw BadRequestException.validation("language", "must be en or fr");
        }
        return new Clean(name, domain, sending, zone, language);
    }

    private boolean taken(String column, String value, long self) {
        Integer n = jdbc.queryForObject("select count(*) from brands where " + column + " = ? and id <> ?",
                Integer.class, value, self);
        return n != null && n > 0;
    }

    /** A bare domain (scheme, www. path and trailing dot dropped), lowercase ASCII; null when blank. */
    static String domain(String field, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        v = v.replaceFirst("^[a-z]+://", "");
        int slash = v.indexOf('/');
        if (slash >= 0) {
            v = v.substring(0, slash);
        }
        if (v.startsWith("www.")) {
            v = v.substring(4);
        }
        if (v.endsWith(".")) {
            v = v.substring(0, v.length() - 1);
        }
        try {
            v = IDN.toASCII(v);
        } catch (IllegalArgumentException e) {
            throw BadRequestException.validation(field, "is not a domain name");
        }
        if (v.length() > 253 || !DOMAIN.matcher(v).matches()) {
            throw BadRequestException.validation(field, "is not a domain name");
        }
        return v;
    }

    private static void changed(Map<String, Object> d, String key, String before, String after) {
        if (!Objects.equals(before, after)) {
            d.put(key, (before == null ? "—" : before) + " → " + (after == null ? "—" : after));
        }
    }

    BrandView view(BrandRow b) {
        Long contacts = jdbc.queryForObject("select count(*) from contact_brands where brand_id = ?", Long.class,
                b.id());
        Long lists = jdbc.queryForObject("select count(*) from lists where brand_id = ?", Long.class, b.id());
        return view(b, contacts == null ? 0 : contacts, lists == null ? 0 : lists);
    }

    private static BrandView view(BrandRow b, long contacts, long lists) {
        return new BrandView(b.publicId(), b.name(), b.domain(), b.sendingDomain(), b.timeZone(), b.language(),
                b.archived(), b.archivedAt(), contacts, lists, b.createdAt(), b.consentRequired());
    }

    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
