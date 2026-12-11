package ca.nordencapital.masterdb.consent;

import ca.nordencapital.masterdb.activity.ActivityAction;
import ca.nordencapital.masterdb.activity.ActivityLog;
import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.brands.BrandService;
import ca.nordencapital.masterdb.brands.BrandService.BrandRow;
import ca.nordencapital.masterdb.donotemail.Blocks;
import ca.nordencapital.masterdb.lists.ListRow;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import ca.nordencapital.masterdb.web.error.NotFoundException;
import ca.nordencapital.masterdb.workspace.CurrentWorkspace;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Consent (V27): versioned wordings per brand (a new version never changes an
 * old one) and opt-ins per contact and brand, with their proof (source, date,
 * IP and/or form, wording version). Nothing here is ever edited or deleted
 * (a database trigger refuses it), except by an erasure.
 *
 * <p>Status of a contact for a brand: NONE (no opt-in), VALID, EXPIRED
 * (implied consent past its end), WITHDRAWN (an unsubscribe of that brand or
 * its business is newer than the latest opt-in). Emailable = VALID and no
 * active Do Not Email block for that brand. Consent-checked imports and the
 * audience builder apply the same rule.
 */
@Service
public class ConsentService {

    public enum ConsentType { EXPRESS, IMPLIED }

    public enum Status { NONE, VALID, EXPIRED, WITHDRAWN }

    static final int TITLE_MAX = 120;
    static final int TEXT_MAX = 5000;
    static final int SOURCE_MAX = 120;
    static final int FORM_MAX = 500;
    static final int NOTE_MAX = 500;
    static final int DEFAULT_IMPLIED_MONTHS = 24;
    /** An opt-in may be dated a little ahead (clock drift between the form and us), not more. */
    static final Duration FUTURE_SLACK = Duration.ofMinutes(5);
    private static final Pattern IP_CHARS = Pattern.compile("[0-9A-Fa-f:.]{2,45}");

    private final JdbcTemplate jdbc;
    private final BrandService brands;
    private final ActivityLog activity;
    private final Clock clock;

    public ConsentService(JdbcTemplate jdbc, BrandService brands, ActivityLog activity, Clock clock) {
        this.jdbc = jdbc;
        this.brands = brands;
        this.activity = activity;
        this.clock = clock;
    }

    // ---- views -------------------------------------------------------------------

    public record BrandRef(UUID publicId, String name, boolean archived) {
    }

    public record WordingView(UUID publicId, BrandRef brand, int version, String title, String text,
            ConsentType consentType, Integer impliedMonths, Instant createdAt, String createdBy, boolean latest,
            long optIns) {
    }

    public record WordingRequest(UUID brandId, String title, String text, ConsentType consentType,
            Integer impliedMonths) {
    }

    public record RecordView(UUID publicId, BrandRef brand, UUID wordingId, int wordingVersion, String wordingTitle,
            ConsentType consentType, String source, String form, String ip, Instant optedInAt, Instant expiresAt,
            String note, Instant recordedAt, String recordedBy) {
    }

    public record RecordRequest(UUID wordingId, String source, String form, String ip, Instant optedInAt,
            String note) {
    }

    /** One brand of this workspace for a contact: its consent status, the latest opt-in, and whether it is blocked. */
    public record BrandConsent(BrandRef brand, Status status, RecordView latest, Instant withdrawnAt,
            boolean blocked, boolean emailable) {
    }

    /** {@code brands}: the contact's brands here and any brand with an opt-in; {@code history}: newest first. */
    public record ContactConsent(List<BrandConsent> brands, List<RecordView> history) {
    }

    // ---- wordings ------------------------------------------------------------------

    private static final String WORDING_SELECT = "select w.*, b.public_id as brand_public_id, b.name as brand_name, "
            + "b.archived_at as brand_archived, (w.version = (select max(x.version) from consent_wordings x where "
            + "x.brand_id = w.brand_id)) as latest, (select count(*) from consent_records r where r.wording_id = w.id) "
            + "as opt_ins from consent_wordings w join brands b on b.id = w.brand_id";

    private static final RowMapper<WordingView> WORDING = (rs, n) -> new WordingView(rs.getObject("public_id",
            UUID.class), new BrandRef(rs.getObject("brand_public_id", UUID.class), rs.getString("brand_name"),
            rs.getTimestamp("brand_archived") != null), rs.getInt("version"), rs.getString("title"),
            rs.getString("text"), ConsentType.valueOf(rs.getString("consent_type")),
            (Integer) rs.getObject("implied_months"), ts(rs.getTimestamp("created_at")), rs.getString("actor_label"),
            rs.getBoolean("latest"), rs.getLong("opt_ins"));

    /** The wordings of this workspace's brands (or one brand), by brand then newest version first. */
    @Transactional(readOnly = true)
    public List<WordingView> wordings(UUID brand) {
        long workspace = CurrentWorkspace.id();
        if (brand != null) {
            return jdbc.query(WORDING_SELECT + " where w.brand_id = ? order by w.version desc", WORDING,
                    brands.find(brand).id());
        }
        return jdbc.query(WORDING_SELECT + " where w.workspace_id = ? order by lower(b.name), w.version desc", WORDING,
                workspace);
    }

    /** A new version of a brand's wording (the next number for that brand). Older versions stay as they were. */
    @Transactional
    public WordingView addWording(AuthPrincipal caller, WordingRequest req) {
        if (req.brandId() == null) {
            throw BadRequestException.validation("brandId", "is required");
        }
        BrandRow brand = brands.usable("brandId", req.brandId());
        String title = text("title", req.title(), TITLE_MAX, true);
        String body = req.text() == null ? "" : req.text().strip();
        if (body.isEmpty()) {
            throw BadRequestException.validation("text", "is required: the exact words shown to the person");
        }
        if (body.length() > TEXT_MAX) {
            throw BadRequestException.validation("text", "is longer than " + TEXT_MAX + " characters");
        }
        ConsentType type = req.consentType() == null ? ConsentType.EXPRESS : req.consentType();
        Integer months = null;
        if (type == ConsentType.IMPLIED) {
            months = req.impliedMonths() == null ? DEFAULT_IMPLIED_MONTHS : req.impliedMonths();
            if (months < 1 || months > 120) {
                throw BadRequestException.validation("impliedMonths", "must be between 1 and 120");
            }
        } else if (req.impliedMonths() != null) {
            throw BadRequestException.validation("impliedMonths", "only for implied consent");
        }
        // One at a time per brand, so two people adding a version get 1 and 2, not a clash.
        jdbc.queryForObject("select id from brands where id = ? for update", Long.class, brand.id());
        Integer last = jdbc.queryForObject("select max(version) from consent_wordings where brand_id = ?",
                Integer.class, brand.id());
        int version = last == null ? 1 : last + 1;
        Party actor = Party.of(caller);
        Long id = jdbc.queryForObject("insert into consent_wordings (brand_id, workspace_id, version, title, text, "
                + "consent_type, implied_months, created_at, actor_public_id, actor_label) values (?,?,?,?,?,?,?,?,?,?) "
                + "returning id", Long.class, brand.id(), brand.workspaceId(), version, title, body, type.name(), months,
                Timestamp.from(clock.instant()), actor.publicId(), cut(actor.label(), 254));
        WordingView w = jdbc.query(WORDING_SELECT + " where w.id = ?", WORDING, id).getFirst();
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("brand", brand.name());
        d.put("version", version);
        d.put("consentType", type.name());
        activity.record(ActivityAction.CONSENT_WORDING_ADDED, actor, new Party(w.publicId(), brand.name() + " v"
                + version), d);
        return w;
    }

    // ---- per contact ---------------------------------------------------------------

    private record Contact(long id, UUID publicId, String email) {
    }

    private Contact contact(UUID publicId) {
        return jdbc.query("select c.id, c.public_id, c.email from contacts c where c.public_id = ? and exists (select 1 "
                + "from contact_brands cb where cb.contact_id = c.id and cb.workspace_id = ?)", (rs, n) -> new Contact(
                rs.getLong(1), rs.getObject(2, UUID.class), rs.getString(3)), publicId, CurrentWorkspace.id()).stream()
                .findFirst().orElseThrow(() -> new NotFoundException("This contact is not in this workspace."));
    }

    private static final String RECORD_SELECT = "select r.*, host(r.ip) as ip_text, w.public_id as wording_public_id, "
            + "w.version, w.title, b.public_id as brand_public_id, b.name as brand_name, b.archived_at as brand_archived "
            + "from consent_records r join consent_wordings w on w.id = r.wording_id join brands b on b.id = r.brand_id";

    private static final RowMapper<RecordView> RECORD = (rs, n) -> new RecordView(rs.getObject("public_id",
            UUID.class), new BrandRef(rs.getObject("brand_public_id", UUID.class), rs.getString("brand_name"),
            rs.getTimestamp("brand_archived") != null), rs.getObject("wording_public_id", UUID.class),
            rs.getInt("version"), rs.getString("title"), ConsentType.valueOf(rs.getString("consent_type")),
            rs.getString("source"), rs.getString("form"), rs.getString("ip_text"), ts(rs.getTimestamp("opted_in_at")),
            ts(rs.getTimestamp("expires_at")), rs.getString("note"), ts(rs.getTimestamp("recorded_at")),
            rs.getString("actor_label"));

    /** The contact's consent in this workspace: status per brand, and every opt-in here (newest first). */
    @Transactional(readOnly = true)
    public ContactConsent ofContact(UUID contactId) {
        Contact c = contact(contactId);
        long workspace = CurrentWorkspace.id();
        List<RecordView> history = jdbc.query(RECORD_SELECT + " where r.contact_id = ? and r.workspace_id = ? order by "
                + "r.opted_in_at desc, r.id desc", RECORD, c.id(), workspace);
        record B(long id, BrandRef ref) {
        }
        List<B> relevant = jdbc.query("select b.id, b.public_id, b.name, b.archived_at from brands b where "
                + "b.workspace_id = ? and (exists (select 1 from contact_brands cb where cb.contact_id = ? and "
                + "cb.brand_id = b.id) or exists (select 1 from consent_records r where r.contact_id = ? and r.brand_id "
                + "= b.id)) order by lower(b.name)", (rs, n) -> new B(rs.getLong(1), new BrandRef(rs.getObject(2,
                UUID.class), rs.getString(3), rs.getTimestamp(4) != null)), workspace, c.id(), c.id());
        Instant now = clock.instant();
        List<BrandConsent> out = new ArrayList<>();
        for (B b : relevant) {
            RecordView latest = history.stream().filter(r -> r.brand().publicId().equals(b.ref().publicId()))
                    .findFirst().orElse(null);
            Timestamp unsub = jdbc.queryForObject("select max(created_at) from suppressions where email = ? and reason "
                    + "= 'UNSUBSCRIBE' and ((scope = 'BRAND' and brand_id = ?) or (scope = 'WORKSPACE' and workspace_id "
                    + "= ?))", Timestamp.class, c.email(), b.id(), workspace);
            Status status;
            Instant withdrawnAt = null;
            if (latest == null) {
                status = Status.NONE;
            } else if (unsub != null && !unsub.toInstant().isBefore(latest.optedInAt())) {
                status = Status.WITHDRAWN;
                withdrawnAt = unsub.toInstant();
            } else if (latest.expiresAt() != null && !latest.expiresAt().isAfter(now)) {
                status = Status.EXPIRED;
            } else {
                status = Status.VALID;
            }
            Boolean blocked = jdbc.queryForObject("select " + Blocks.blocked("?", workspace, b.id()), Boolean.class,
                    c.email());
            boolean isBlocked = Boolean.TRUE.equals(blocked);
            out.add(new BrandConsent(b.ref(), status, latest, withdrawnAt, isBlocked,
                    status == Status.VALID && !isBlocked));
        }
        return new ContactConsent(out, history);
    }

    /**
     * Records an opt-in for the wording's brand. Needs the wording (a version
     * of a brand of this workspace), a source, and the IP or the form/page.
     * Implied consent ends {@code impliedMonths} after the opt-in.
     */
    @Transactional
    public RecordView record(AuthPrincipal caller, UUID contactId, RecordRequest req) {
        Contact c = contact(contactId);
        long workspace = CurrentWorkspace.id();
        if (req.wordingId() == null) {
            throw BadRequestException.validation("wordingId", "is required: which wording the person agreed to");
        }
        record W(long id, long brandId, String brandName, int version, String title, ConsentType type,
                Integer months) {
        }
        W w = jdbc.query("select w.id, w.brand_id, b.name, w.version, w.title, w.consent_type, w.implied_months from "
                + "consent_wordings w join brands b on b.id = w.brand_id where w.public_id = ? and w.workspace_id = ?",
                (rs, n) -> new W(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getInt(4), rs.getString(5),
                        ConsentType.valueOf(rs.getString(6)), (Integer) rs.getObject(7)), req.wordingId(), workspace)
                .stream().findFirst()
                .orElseThrow(() -> BadRequestException.validation("wordingId", "is not a wording of this workspace"));
        String source = text("source", req.source(), SOURCE_MAX, true);
        String form = text("form", req.form(), FORM_MAX, false);
        String ip = ip(req.ip());
        if (ip == null && form == null) {
            throw BadRequestException.validation("form", "give the IP address or the form/page the person used");
        }
        String note = text("note", req.note(), NOTE_MAX, false);
        Instant now = clock.instant();
        Instant optedIn = req.optedInAt() == null ? now : req.optedInAt();
        if (optedIn.isAfter(now.plus(FUTURE_SLACK))) {
            throw BadRequestException.validation("optedInAt", "is in the future");
        }
        Instant expires = w.type() == ConsentType.IMPLIED
                ? optedIn.atOffset(ZoneOffset.UTC).plusMonths(w.months()).toInstant() : null;
        Party actor = Party.of(caller);
        Long id = jdbc.queryForObject("insert into consent_records (contact_id, brand_id, workspace_id, wording_id, "
                + "consent_type, source, form, ip, opted_in_at, expires_at, note, recorded_at, actor_public_id, "
                + "actor_label) values (?,?,?,?,?,?,?,?::inet,?,?,?,?,?,?) returning id", Long.class, c.id(), w.brandId(),
                workspace, w.id(), w.type().name(), source, form, ip, Timestamp.from(optedIn),
                expires == null ? null : Timestamp.from(expires), note, Timestamp.from(now), actor.publicId(),
                cut(actor.label(), 254));
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("brandName", w.brandName());
        d.put("version", w.version());
        d.put("title", w.title());
        d.put("consentType", w.type().name());
        d.put("source", source);
        if (form != null) {
            d.put("form", form);
        }
        if (ip != null) {
            d.put("ip", ip);
        }
        d.put("optedInAt", optedIn.toString());
        if (expires != null) {
            d.put("expiresAt", expires.toString());
        }
        jdbc.update("insert into contact_events (contact_id, workspace_id, brand_id, type, details, actor_public_id, "
                + "actor_label, occurred_at) values (?,?,?,'CONSENT_GIVEN',?::jsonb,?,?,?)", c.id(), workspace,
                w.brandId(), ListRow.json(d), actor.publicId(), cut(actor.label(), 254), Timestamp.from(optedIn));
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("contact", c.publicId().toString());
        a.put("brand", w.brandName());
        a.put("version", w.version());
        a.put("source", source);
        activity.record(ActivityAction.CONSENT_RECORDED, actor, new Party(c.publicId(), c.email()), a);
        return jdbc.query(RECORD_SELECT + " where r.id = ?", RECORD, id).getFirst();
    }

    // ---- helpers -------------------------------------------------------------------

    /** An IP literal (v4 or v6), normalized; null when blank. Never looks anything up. */
    static String ip(String raw) {
        String v = raw == null ? "" : raw.trim();
        if (v.isEmpty()) {
            return null;
        }
        if (!IP_CHARS.matcher(v).matches() || !(v.contains(".") || v.contains(":"))) {
            throw BadRequestException.validation("ip", "is not an IP address");
        }
        if (!v.contains(":") && (!v.matches("\\d{1,3}(\\.\\d{1,3}){3}")
                || java.util.Arrays.stream(v.split("\\.")).anyMatch(o -> Integer.parseInt(o) > 255))) {
            throw BadRequestException.validation("ip", "is not an IP address");
        }
        try {
            // Only literals reach here (checked above), so this parses and never does a DNS lookup.
            return InetAddress.getByName(v).getHostAddress().toLowerCase(Locale.ROOT);
        } catch (UnknownHostException e) {
            throw BadRequestException.validation("ip", "is not an IP address");
        }
    }

    static String text(String field, String value, int max, boolean required) {
        String v = value == null ? "" : value.strip().replaceAll("\\s+", " ");
        if (v.isEmpty()) {
            if (required) {
                throw BadRequestException.validation(field, "is required");
            }
            return null;
        }
        if (v.length() > max) {
            throw BadRequestException.validation(field, "is longer than " + max + " characters");
        }
        return v;
    }

    private static String cut(String v, int max) {
        return v == null ? null : v.length() <= max ? v : v.substring(0, max);
    }

    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
