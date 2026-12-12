package ca.nordencapital.masterdb.contacts;

import ca.nordencapital.masterdb.activity.ActivityAction;
import ca.nordencapital.masterdb.activity.ActivityLog;
import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.brands.BrandService;
import ca.nordencapital.masterdb.brands.BrandService.BrandRow;
import ca.nordencapital.masterdb.donotemail.DoNotEmailService;
import ca.nordencapital.masterdb.donotemail.DoNotEmailService.ActiveBlock;
import ca.nordencapital.masterdb.validation.engine.EmailAddress;
import ca.nordencapital.masterdb.web.error.ApiException;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import ca.nordencapital.masterdb.web.error.ErrorCode;
import ca.nordencapital.masterdb.web.error.NotFoundException;
import ca.nordencapital.masterdb.web.paging.PageResponse;
import ca.nordencapital.masterdb.validation.Freshness;
import ca.nordencapital.masterdb.workspace.CurrentWorkspace;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Contacts (V26): one shared record per address; a workspace sees the
 * contacts linked to its brands. Search, detail with brands, first sources
 * and lists, timeline, add by hand, edit, link to a brand, merge, erase.
 */
@Service
public class ContactService {

    static final int NAME_MAX = 100;
    static final int PHONE_MAX = 40;
    static final String MANUAL_LABEL = "Added by hand";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** API sort names → SQL (fixed strings, never user input). */
    static final Map<String, String> SORT_COLUMNS = Map.of("email", "c.email", "domain", "c.domain", "name",
            "lower(coalesce(c.last_name, '') || ' ' || coalesce(c.first_name, ''))", "createdAt", "c.created_at",
            "firstSeenAt", "first_seen");

    private final JdbcTemplate jdbc;
    private final BrandService brands;
    private final ActivityLog activity;
    private final Clock clock;
    private final DoNotEmailService doNotEmail;
    private final Freshness freshness;

    public ContactService(JdbcTemplate jdbc, BrandService brands, ActivityLog activity, Clock clock,
            DoNotEmailService doNotEmail, Freshness freshness) {
        this.freshness = freshness;
        this.jdbc = jdbc;
        this.brands = brands;
        this.activity = activity;
        this.clock = clock;
        this.doNotEmail = doNotEmail;
    }

    // ---- views -------------------------------------------------------------------

    record ContactRow(long id, UUID publicId, String email, String domain, String firstName, String lastName,
            String phone, Instant createdAt, Instant updatedAt, Instant validatedAt, String validationCategory) {
    }

    static final RowMapper<ContactRow> MAPPER = (rs, n) -> new ContactRow(rs.getLong("id"),
            rs.getObject("public_id", UUID.class), rs.getString("email"), rs.getString("domain"),
            rs.getString("first_name"), rs.getString("last_name"), rs.getString("phone"),
            ts(rs.getTimestamp("created_at")), ts(rs.getTimestamp("updated_at")), ts(rs.getTimestamp("validated_at")),
            rs.getString("validation_category"));

    public record BrandRef(UUID publicId, String name) {
    }

    /** A tag of this workspace on the contact (V30). */
    public record TagRef(UUID publicId, String name) {
    }

    /**
     * A row of the Contacts table: only this workspace's brands; {@code blocks}: active Do Not Email blocks seen
     * here; {@code freshness}: FRESH (validated less than 6 months ago), STALE or NEVER.
     */
    public record ContactSummary(UUID publicId, String email, String domain, String firstName, String lastName,
            List<BrandRef> brands, Instant firstSeenAt, Instant createdAt, List<ActiveBlock> blocks,
            Freshness.State freshness, Instant validatedAt, String validationCategory, List<TagRef> tags) {
    }

    /** A brand the contact belongs to, with where/when that brand first got it. */
    public record BrandLink(UUID publicId, String name, boolean archived, String sourceType, String sourceLabel,
            UUID sourceList, Instant firstSeenAt) {
    }

    public record ListLink(UUID publicId, String name, int rows) {
    }

    public record LatestValidation(String category, Instant checkedAt, String jobName) {
    }

    public record ContactDetail(UUID publicId, String email, String domain, String firstName, String lastName,
            String phone, Instant createdAt, Instant updatedAt, List<BrandLink> brands, List<ListLink> lists,
            LatestValidation validation, List<ActiveBlock> blocks, Freshness.State freshness, Instant validatedAt,
            String validationCategory, List<TagRef> tags) {
    }

    public record TimelineEntry(long id, ContactEventType type, Instant occurredAt, BrandRef brand,
            Map<String, Object> details, String actor, boolean shared) {
    }

    /**
     * {@code blocked}: ANY (an active block seen here), GLOBAL, BUSINESS (this business or one of its brands), NONE.
     * {@code freshness}: FRESH, STALE or NEVER.
     */
    public record Filter(String q, UUID brand, String domain, String source, String blocked, String freshness,
            UUID tag) {
        public Filter(String q, UUID brand, String domain, String source, String blocked) {
            this(q, brand, domain, source, blocked, null, null);
        }

        public Filter(String q, UUID brand, String domain, String source, String blocked, String freshness) {
            this(q, brand, domain, source, blocked, freshness, null);
        }
    }

    public record CreateRequest(String email, UUID brandId, String firstName, String lastName, String phone) {
    }

    public record Created(boolean created, ContactDetail contact) {
    }

    public record UpdateRequest(String firstName, String lastName, String phone) {
    }

    /** 409 {@code CONTACT_ERASED}: the address was erased and can never come back. */
    public static class ErasedException extends ApiException {
        public ErasedException() {
            super(HttpStatus.CONFLICT, ErrorCode.CONTACT_ERASED, "This address was erased (right to be forgotten) "
                    + "and can't be added again.", null);
        }
    }

    // ---- read --------------------------------------------------------------------

    /** A contact linked to a brand of the current workspace; 404 otherwise (another business's contact). */
    ContactRow find(UUID publicId) {
        return jdbc.query("select c.* from contacts c where c.public_id = ? and exists (select 1 from contact_brands "
                + "cb where cb.contact_id = c.id and cb.workspace_id = ?)", MAPPER, publicId, CurrentWorkspace.id())
                .stream().findFirst()
                .orElseThrow(() -> new NotFoundException("This contact is not in this workspace."));
    }

    @Transactional(readOnly = true)
    public PageResponse<ContactSummary> page(Filter f, Pageable pageable) {
        long workspace = CurrentWorkspace.id();
        List<Object> args = new ArrayList<>();
        String where = where(f, workspace, args);
        Long total = jdbc.queryForObject("select count(*) from contacts c" + where, Long.class, args.toArray());
        StringBuilder order = new StringBuilder(" order by ");
        for (Sort.Order o : pageable.getSort()) {
            order.append(SORT_COLUMNS.get(o.getProperty())).append(o.isAscending() ? " asc" : " desc")
                    .append(" nulls last, ");
        }
        order.append("c.created_at desc, c.id desc");
        List<Object> all = new ArrayList<>();
        all.add(workspace);
        all.addAll(args);
        all.add(pageable.getPageSize());
        all.add(pageable.getOffset());
        List<Object[]> rows = jdbc.query("select c.*, (select min(x.first_seen_at) from contact_brands x where "
                + "x.contact_id = c.id and x.workspace_id = ?) as first_seen from contacts c" + where + order
                + " limit ? offset ?", (rs, n) -> new Object[] {MAPPER.mapRow(rs, n),
                ts(rs.getTimestamp("first_seen"))}, all.toArray());
        Map<Long, List<BrandRef>> brandsOf = brandRefs(rows.stream().map(r -> ((ContactRow) r[0]).id()).toList(),
                workspace);
        Map<String, List<ActiveBlock>> blocksOf = doNotEmail.active(rows.stream().map(r -> ((ContactRow) r[0])
                .email()).toList(), workspace);
        Map<Long, List<TagRef>> tagsOf = tagRefs(rows.stream().map(r -> ((ContactRow) r[0]).id()).toList(),
                workspace);
        List<ContactSummary> items = rows.stream().map(r -> {
            ContactRow c = (ContactRow) r[0];
            return new ContactSummary(c.publicId(), c.email(), c.domain(), c.firstName(), c.lastName(),
                    brandsOf.getOrDefault(c.id(), List.of()), (Instant) r[1], c.createdAt(),
                    blocksOf.getOrDefault(c.email(), List.of()), freshness.of(c.validatedAt()), c.validatedAt(),
                    c.validationCategory(), tagsOf.getOrDefault(c.id(), List.of()));
        }).toList();
        long count = total == null ? 0 : total;
        int pages = (int) ((count + pageable.getPageSize() - 1) / pageable.getPageSize());
        return new PageResponse<>(items, pageable.getPageNumber(), pageable.getPageSize(), count, pages);
    }

    /**
     * The Contacts page filter as SQL on alias {@code c} (" where …"), its
     * parameters appended to {@code args}. Also used to tag every contact a
     * filter shows ({@code TagService.bulk}).
     */
    public String where(Filter f, long workspace, List<Object> args) {
        StringBuilder link = new StringBuilder("cb.contact_id = c.id and cb.workspace_id = ?");
        args.add(workspace);
        if (f.brand() != null) {
            BrandRow b = brands.find(f.brand());
            link.append(" and cb.brand_id = ?");
            args.add(b.id());
        }
        if (f.source() != null && !f.source().isBlank()) {
            String s = f.source().trim().toUpperCase(Locale.ROOT);
            if (!s.equals("LIST_IMPORT") && !s.equals("MANUAL") && !s.equals("CONTACT_IMPORT")) {
                throw BadRequestException.validation("source", "must be CONTACT_IMPORT, LIST_IMPORT or MANUAL");
            }
            link.append(" and cb.source_type = ?");
            args.add(s);
        }
        StringBuilder where = new StringBuilder(" where exists (select 1 from contact_brands cb where " + link + ")");
        if (f.q() != null && !f.q().isBlank()) {
            where.append(" and (c.email like ? escape '\\' or lower(coalesce(c.first_name, '') || ' ' || "
                    + "coalesce(c.last_name, '')) like ? escape '\\')");
            String like = like(f.q());
            args.add(like);
            args.add(like);
        }
        if (f.domain() != null && !f.domain().isBlank()) {
            where.append(" and c.domain = ?");
            args.add(f.domain().trim().toLowerCase(Locale.ROOT));
        }
        if (f.blocked() != null && !f.blocked().isBlank()) {
            String active = "select 1 from suppressions s where s.email = c.email and s.removed_at is null and ";
            switch (f.blocked().trim().toUpperCase(Locale.ROOT)) {
                case "ANY" -> where.append(" and exists (" + active + "(s.scope = 'GLOBAL' or s.workspace_id = "
                        + workspace + "))");
                case "GLOBAL" -> where.append(" and exists (" + active + "s.scope = 'GLOBAL')");
                case "BUSINESS" -> where.append(" and exists (" + active + "s.workspace_id = " + workspace + ")");
                case "NONE" -> where.append(" and not exists (" + active + "(s.scope = 'GLOBAL' or s.workspace_id = "
                        + workspace + "))");
                default -> throw BadRequestException.validation("blocked", "must be ANY, GLOBAL, BUSINESS or NONE");
            }
        }
        if (f.tag() != null) {
            Long tag = jdbc.query("select id from tags where public_id = ? and workspace_id = ?",
                    (rs, n) -> rs.getLong(1), f.tag(), workspace).stream().findFirst()
                    .orElseThrow(() -> BadRequestException.validation("tag", "is not a tag of this workspace"));
            where.append(" and exists (select 1 from contact_tags ct where ct.contact_id = c.id and ct.tag_id = "
                    + tag + ")");
        }
        if (f.freshness() != null && !f.freshness().isBlank()) {
            switch (f.freshness().trim().toUpperCase(Locale.ROOT)) {
                case "FRESH" -> where.append(" and c.validated_at >= ?");
                case "STALE" -> where.append(" and c.validated_at < ?");
                case "NEVER" -> where.append(" and c.validated_at is null");
                default -> throw BadRequestException.validation("freshness", "must be FRESH, STALE or NEVER");
            }
            if (!"NEVER".equalsIgnoreCase(f.freshness().trim())) {
                args.add(freshness.cutoffTs());
            }
        }
        return where.toString();
    }

    private Map<Long, List<BrandRef>> brandRefs(List<Long> ids, long workspace) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        String in = ids.stream().map(String::valueOf).collect(Collectors.joining(","));
        Map<Long, List<BrandRef>> out = new LinkedHashMap<>();
        jdbc.query("select cb.contact_id, b.public_id, b.name from contact_brands cb join brands b on b.id = "
                + "cb.brand_id where cb.workspace_id = ? and cb.contact_id in (" + in + ") order by lower(b.name)",
                rs -> {
                    out.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>())
                            .add(new BrandRef(rs.getObject(2, UUID.class), rs.getString(3)));
                }, workspace);
        return out;
    }

    /** This workspace's tags of these contacts, by name. */
    Map<Long, List<TagRef>> tagRefs(List<Long> ids, long workspace) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        String in = ids.stream().map(String::valueOf).collect(Collectors.joining(","));
        Map<Long, List<TagRef>> out = new LinkedHashMap<>();
        jdbc.query("select ct.contact_id, t.public_id, t.name from contact_tags ct join tags t on t.id = ct.tag_id "
                + "where ct.workspace_id = ? and ct.contact_id in (" + in + ") order by lower(t.name)", rs -> {
                    out.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>())
                            .add(new TagRef(rs.getObject(2, UUID.class), rs.getString(3)));
                }, workspace);
        return out;
    }

    @Transactional(readOnly = true)
    public ContactDetail detail(UUID publicId) {
        return detail(find(publicId));
    }

    private ContactDetail detail(ContactRow c) {
        long workspace = CurrentWorkspace.id();
        List<BrandLink> links = jdbc.query("select b.public_id, b.name, b.archived_at, cb.source_type, cb.source_label, "
                + "cb.source_ref, cb.first_seen_at from contact_brands cb join brands b on b.id = cb.brand_id where "
                + "cb.contact_id = ? and cb.workspace_id = ? order by cb.first_seen_at, lower(b.name)",
                (rs, n) -> new BrandLink(rs.getObject(1, UUID.class), rs.getString(2), rs.getTimestamp(3) != null,
                        rs.getString(4), rs.getString(5), rs.getObject(6, UUID.class), ts(rs.getTimestamp(7))),
                c.id(), workspace);
        List<ListLink> lists = jdbc.query("select l.public_id, l.name, count(*) from list_members m join lists l on "
                + "l.id = m.list_id where m.contact_id = ? and l.workspace_id = ? group by l.id, l.public_id, l.name, "
                + "l.created_at order by l.created_at desc limit 100", (rs, n) -> new ListLink(rs.getObject(1,
                UUID.class), rs.getString(2), rs.getInt(3)), c.id(), workspace);
        LatestValidation validation = jdbc.query("select details->>'category', occurred_at, details->>'jobName' from "
                + "contact_events where contact_id = ? and workspace_id = ? and type = 'VALIDATED' order by "
                + "occurred_at desc, id desc limit 1", (rs, n) -> new LatestValidation(rs.getString(1),
                ts(rs.getTimestamp(2)), rs.getString(3)), c.id(), workspace).stream().findFirst().orElse(null);
        return new ContactDetail(c.publicId(), c.email(), c.domain(), c.firstName(), c.lastName(), c.phone(),
                c.createdAt(), c.updatedAt(), links, lists, validation,
                doNotEmail.active(List.of(c.email()), workspace).getOrDefault(c.email(), List.of()),
                freshness.of(c.validatedAt()), c.validatedAt(), c.validationCategory(),
                tagRefs(List.of(c.id()), workspace).getOrDefault(c.id(), List.of()));
    }

    /** Newest first: this workspace's entries and those about the shared record. */
    @Transactional(readOnly = true)
    public PageResponse<TimelineEntry> timeline(UUID publicId, Pageable pageable) {
        ContactRow c = find(publicId);
        long workspace = CurrentWorkspace.id();
        Long total = jdbc.queryForObject("select count(*) from contact_events where contact_id = ? and (workspace_id "
                + "is null or workspace_id = ?)", Long.class, c.id(), workspace);
        List<TimelineEntry> items = jdbc.query("select e.id, e.type, e.occurred_at, e.details::text, e.actor_label, "
                + "e.workspace_id, b.public_id as brand_public_id, b.name as brand_name from contact_events e left join "
                + "brands b on b.id = e.brand_id where e.contact_id = ? and (e.workspace_id is null or e.workspace_id = "
                + "?) order by e.occurred_at desc, e.id desc limit ? offset ?", (rs, n) -> new TimelineEntry(
                rs.getLong(1), ContactEventType.valueOf(rs.getString(2)), ts(rs.getTimestamp(3)),
                rs.getObject("brand_public_id") == null ? null : new BrandRef(rs.getObject("brand_public_id",
                        UUID.class), rs.getString("brand_name")), details(rs.getString(4)), rs.getString(5),
                rs.getObject("workspace_id") == null), c.id(), workspace, pageable.getPageSize(), pageable.getOffset());
        long count = total == null ? 0 : total;
        int pages = (int) ((count + pageable.getPageSize() - 1) / pageable.getPageSize());
        return new PageResponse<>(items, pageable.getPageNumber(), pageable.getPageSize(), count, pages);
    }

    // ---- change ------------------------------------------------------------------

    /**
     * A contact by hand (the "lead arrives" path): an existing address is
     * reused (its empty fields filled, nothing overwritten), a new one created;
     * either way it is linked to the brand.
     */
    @Transactional
    public Created create(AuthPrincipal caller, CreateRequest req) {
        EmailAddress email = EmailAddress.parse(req.email())
                .orElseThrow(() -> BadRequestException.validation("email", "is not an email address"));
        String norm = email.normalized();
        if (erased(norm)) {
            throw new ErasedException();
        }
        if (req.brandId() == null) {
            throw BadRequestException.validation("brandId", "is required");
        }
        BrandRow brand = brands.usable("brandId", req.brandId());
        String first = text("firstName", req.firstName(), NAME_MAX);
        String last = text("lastName", req.lastName(), NAME_MAX);
        String phone = text("phone", req.phone(), PHONE_MAX);
        Timestamp now = Timestamp.from(clock.instant());
        Party actor = Party.of(caller);
        List<Long> inserted = jdbc.queryForList("insert into contacts (email, domain, first_name, last_name, phone, "
                + "created_at, updated_at) values (?,?,?,?,?,?,?) on conflict (email) do nothing returning id",
                Long.class, norm, email.domain(), first, last, phone, now, now);
        boolean created = !inserted.isEmpty();
        ContactRow c = jdbc.queryForObject("select * from contacts where email = ?", MAPPER, norm);
        if (created) {
            event(c.id(), null, null, ContactEventType.CREATED, Map.of("via", "MANUAL"), null, actor, now);
            // List members with this address (uploaded for a bounce check before) belong to the contact now.
            jdbc.update("update list_members set contact_id = ? where lower(email) = ? and contact_id is null", c.id(),
                    norm);
        } else {
            Map<String, Object> filled = new LinkedHashMap<>();
            fill(filled, "firstName", c.firstName(), first);
            fill(filled, "lastName", c.lastName(), last);
            fill(filled, "phone", c.phone(), phone);
            if (!filled.isEmpty()) {
                jdbc.update("update contacts set first_name = coalesce(first_name, ?), last_name = coalesce(last_name, "
                        + "?), phone = coalesce(phone, ?), updated_at = ? where id = ?", first, last, phone, now, c.id());
                event(c.id(), null, null, ContactEventType.EDITED, filled, null, actor, now);
            }
        }
        boolean linked = linkManual(c, brand, actor, now);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("contact", c.publicId().toString());
        d.put("brand", brand.name());
        if (created) {
            activity.record(ActivityAction.CONTACT_CREATED, actor, target(c), d);
        } else if (linked) {
            activity.record(ActivityAction.CONTACT_BRAND_LINKED, actor, target(c), d);
        }
        return new Created(created, detail(jdbc.queryForObject("select * from contacts where id = ?", MAPPER,
                c.id())));
    }

    /** Name and phone, as typed (blank clears). The change goes on the timeline. */
    @Transactional
    public ContactDetail update(AuthPrincipal caller, UUID publicId, UpdateRequest req) {
        ContactRow c = find(publicId);
        String first = text("firstName", req.firstName(), NAME_MAX);
        String last = text("lastName", req.lastName(), NAME_MAX);
        String phone = text("phone", req.phone(), PHONE_MAX);
        Map<String, Object> changed = new LinkedHashMap<>();
        changed(changed, "firstName", c.firstName(), first);
        changed(changed, "lastName", c.lastName(), last);
        changed(changed, "phone", c.phone(), phone);
        if (!changed.isEmpty()) {
            Timestamp now = Timestamp.from(clock.instant());
            jdbc.update("update contacts set first_name = ?, last_name = ?, phone = ?, updated_at = ? where id = ?",
                    first, last, phone, now, c.id());
            event(c.id(), null, null, ContactEventType.EDITED, changed, null, Party.of(caller), now);
            // Field names only: values are personal data and must not outlive an erasure in the log.
            activity.record(ActivityAction.CONTACT_UPDATED, Party.of(caller), target(c), Map.of("contact",
                    c.publicId().toString(), "fields", String.join(", ", changed.keySet())));
        }
        return detail(find(publicId));
    }

    /** Links the contact to another brand of this workspace by hand (no-op when already linked). */
    @Transactional
    public ContactDetail linkBrand(AuthPrincipal caller, UUID publicId, UUID brandId) {
        ContactRow c = find(publicId);
        if (brandId == null) {
            throw BadRequestException.validation("brandId", "is required");
        }
        BrandRow brand = brands.usable("brandId", brandId);
        Party actor = Party.of(caller);
        if (linkManual(c, brand, actor, Timestamp.from(clock.instant()))) {
            activity.record(ActivityAction.CONTACT_BRAND_LINKED, actor, target(c), Map.of("contact",
                    c.publicId().toString(), "brand", brand.name()));
        }
        return detail(c);
    }

    private boolean linkManual(ContactRow c, BrandRow brand, Party actor, Timestamp now) {
        int n = jdbc.update("insert into contact_brands (contact_id, brand_id, workspace_id, source_type, source_label, "
                + "first_seen_at) values (?,?,?,'MANUAL',?,?) on conflict do nothing", c.id(), brand.id(),
                brand.workspaceId(), MANUAL_LABEL, now);
        if (n > 0) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("brandName", brand.name());
            d.put("source", "MANUAL");
            event(c.id(), brand.workspaceId(), brand.id(), ContactEventType.BRAND_LINKED, d, null, actor, now);
        }
        return n > 0;
    }

    /**
     * Merges {@code otherId} into {@code keepId}: brand links (the earlier
     * first source wins), list memberships and the whole timeline move to the
     * kept contact, its empty fields are filled from the other, and the other
     * record is deleted. Both must be in this workspace.
     */
    @Transactional
    public ContactDetail merge(AuthPrincipal caller, UUID keepId, UUID otherId) {
        if (otherId == null) {
            throw BadRequestException.validation("contactId", "is required");
        }
        if (otherId.equals(keepId)) {
            throw BadRequestException.validation("contactId", "is the same contact");
        }
        ContactRow keep = find(keepId);
        ContactRow other = find(otherId);
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("insert into contact_brands (contact_id, brand_id, workspace_id, source_type, source_label, "
                + "source_ref, first_seen_at) select ?, brand_id, workspace_id, source_type, source_label, source_ref, "
                + "first_seen_at from contact_brands where contact_id = ? on conflict (contact_id, brand_id) do update "
                + "set source_type = excluded.source_type, source_label = excluded.source_label, source_ref = "
                + "excluded.source_ref, first_seen_at = excluded.first_seen_at where excluded.first_seen_at < "
                + "contact_brands.first_seen_at", keep.id(), other.id());
        int members = jdbc.update("update list_members set contact_id = ? where contact_id = ?", keep.id(),
                other.id());
        int events = jdbc.update("update contact_events set contact_id = ? where contact_id = ?", keep.id(),
                other.id());
        // Consent history moves with the person (the only change the V27 trigger allows).
        int consents = jdbc.update("update consent_records set contact_id = ? where contact_id = ?", keep.id(),
                other.id());
        // Tags and audience exports follow the person (rows the kept contact already has stay once).
        jdbc.update("insert into contact_tags (tag_id, contact_id, workspace_id, tagged_at, actor_label) select tag_id, "
                + "?, workspace_id, tagged_at, actor_label from contact_tags where contact_id = ? on conflict do nothing",
                keep.id(), other.id());
        jdbc.update("insert into audience_export_members (export_id, contact_id) select export_id, ? from "
                + "audience_export_members where contact_id = ? on conflict do nothing", keep.id(), other.id());
        jdbc.update("update contacts k set first_name = coalesce(k.first_name, o.first_name), last_name = "
                + "coalesce(k.last_name, o.last_name), phone = coalesce(k.phone, o.phone), created_at = least("
                + "k.created_at, o.created_at), updated_at = ? from contacts o where k.id = ? and o.id = ?", now,
                keep.id(), other.id());
        jdbc.update("delete from contacts where id = ?", other.id());
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("merged", other.email());
        d.put("mergedId", other.publicId().toString());
        d.put("listRows", members);
        d.put("events", events);
        d.put("consents", consents);
        event(keep.id(), null, null, ContactEventType.MERGED, d, null, Party.of(caller), now);
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("kept", keep.publicId().toString());
        a.put("merged", other.publicId().toString());
        activity.record(ActivityAction.CONTACTS_MERGED, Party.of(caller), target(keep), a);
        return detail(find(keepId));
    }

    /**
     * Owner, right to be forgotten: the contact's personal data is removed
     * everywhere (record, brand links, timeline, list rows, validation results
     * and single checks; contact entries in the activity log lose the address)
     * and only the address's hash is kept, so it can never be imported again.
     * {@code confirm} must repeat the address.
     */
    @Transactional
    public void erase(AuthPrincipal caller, UUID publicId, String confirm) {
        ContactRow c = find(publicId);
        if (confirm == null || !confirm.trim().equalsIgnoreCase(c.email())) {
            throw BadRequestException.validation("email", "type the contact's address to confirm");
        }
        String hash = ErasedEmails.hash(c.email());
        Timestamp now = Timestamp.from(clock.instant());
        // Consent history may only be deleted by an erasure (V27 trigger); this transaction is one.
        jdbc.queryForObject("select set_config('masterdb.erasing', 'on', true)", String.class);
        jdbc.update("insert into erased_emails (email_hash, erased_at, actor_public_id, actor_label) values (?,?,?,?) "
                + "on conflict do nothing", hash, now, caller.userPublicId(), cut(caller.email(), 254));
        // Ids this record carried before merges: their log entries name the address too.
        List<UUID> ids = new ArrayList<>(jdbc.queryForList("select (details->>'mergedId')::uuid from contact_events "
                + "where contact_id = ? and type = 'MERGED' and details->>'mergedId' is not null", UUID.class, c.id()));
        ids.add(c.publicId());
        // List rows: removed, the lists' and parts' counts follow.
        List<Long> memberIds = jdbc.queryForList("select id from list_members where contact_id = ?", Long.class,
                c.id());
        jdbc.update("update list_parts p set records = p.records - x.n from (select list_id, part_no, count(*) n from "
                + "list_members where contact_id = ? group by list_id, part_no) x where p.list_id = x.list_id and "
                + "p.part_no = x.part_no", c.id());
        jdbc.update("update lists l set records = l.records - x.n from (select list_id, count(*) n from list_members "
                + "where contact_id = ? group by list_id) x where l.id = x.list_id", c.id());
        jdbc.update("delete from list_members where contact_id = ?", c.id());
        // Validation results and single checks: the address and the server replies go.
        String placeholder = "'erased-' || id || '@erased.invalid'";
        String members = memberIds.isEmpty() ? "" : " or member_id in (" + memberIds.stream().map(String::valueOf)
                .collect(Collectors.joining(",")) + ")";
        int results = jdbc.update("update validation_job_emails set email = " + placeholder + ", reply = '' where "
                + "lower(email) = ?" + members, c.email());
        int checks = jdbc.update("update validation_checks set email = " + placeholder + ", reply = '', transcript = '' "
                + "where lower(email) = ?", c.email());
        String in = ids.stream().map(id -> "'" + id + "'").collect(Collectors.joining(","));
        jdbc.update("update activity_log set target_label = 'Erased contact' where target_public_id in (" + in + ")");
        // Do Not Email rows name the address: they go (the erased hash already keeps it out for good).
        jdbc.update("update activity_log set target_label = 'Erased contact' where lower(target_label) = ? and action "
                + "in ('DNE_BLOCKED', 'DNE_UNBLOCKED')", c.email());
        int blocks = jdbc.update("delete from suppressions where email = ?", c.email());
        // Rows an import held name the address too (an import in progress drops it at its next check).
        int held = jdbc.update("delete from list_held_rows where norm = ?", c.email());
        jdbc.update("delete from list_import_rows where norm = ?", c.email());
        int consents = jdbc.update("delete from consent_records where contact_id = ?", c.id());
        int tags = jdbc.update("delete from contact_tags where contact_id = ?", c.id());
        // Its rows in past audience exports go too (the exports' counts stay; they hold no address).
        jdbc.update("delete from audience_export_members where contact_id = ?", c.id());
        int brandLinks = jdbc.update("delete from contact_brands where contact_id = ?", c.id());
        jdbc.update("delete from contacts where id = ?", c.id());
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("hash", hash.substring(0, 12));
        d.put("listRows", memberIds.size());
        d.put("brandLinks", brandLinks);
        d.put("validationResults", results);
        d.put("singleChecks", checks);
        d.put("blocks", blocks);
        d.put("consents", consents);
        d.put("tags", tags);
        if (held > 0) {
            d.put("heldImportRows", held);
        }
        activity.record(ActivityAction.CONTACT_ERASED, Party.of(caller), Party.label("Erased contact"), d);
    }

    // ---- helpers -------------------------------------------------------------------

    /** Whether this lowercased address was erased. */
    public boolean erased(String norm) {
        Integer n = jdbc.queryForObject("select count(*) from erased_emails where email_hash = ?", Integer.class,
                ErasedEmails.hash(norm));
        return n != null && n > 0;
    }

    private void event(long contactId, Long workspaceId, Long brandId, ContactEventType type, Map<String, ?> details,
            UUID ref, Party actor, Timestamp at) {
        jdbc.update("insert into contact_events (contact_id, workspace_id, brand_id, type, details, ref_id, "
                + "actor_public_id, actor_label, occurred_at) values (?,?,?,?,?::jsonb,?,?,?,?)", contactId,
                workspaceId, brandId, type.name(), ContactLinker.json(details), ref,
                actor == null ? null : actor.publicId(), actor == null ? null : cut(actor.label(), 254), at);
    }

    private static Party target(ContactRow c) {
        return new Party(c.publicId(), c.email());
    }

    private static Map<String, Object> details(String json) {
        if (json == null) {
            return Map.of();
        }
        return JSON.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() { });
    }

    /** Trimmed text, null when blank. */
    static String text(String field, String value, int max) {
        String v = value == null ? "" : value.strip().replaceAll("\\s+", " ");
        if (v.length() > max) {
            throw BadRequestException.validation(field, "is longer than " + max + " characters");
        }
        return v.isEmpty() ? null : v;
    }

    private static void changed(Map<String, Object> d, String key, String before, String after) {
        if (!Objects.equals(before, after)) {
            d.put(key, (before == null ? "—" : before) + " → " + (after == null ? "—" : after));
        }
    }

    private static void fill(Map<String, Object> d, String key, String before, String after) {
        if (before == null && after != null) {
            d.put(key, "— → " + after);
        }
    }

    static String like(String q) {
        return "%" + q.trim().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
                + "%";
    }

    private static String cut(String v, int max) {
        return v == null ? null : v.length() <= max ? v : v.substring(0, max);
    }

    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
