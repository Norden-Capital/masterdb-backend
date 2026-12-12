package ca.nordencapital.masterdb.donotemail;

import ca.nordencapital.masterdb.activity.ActivityAction;
import ca.nordencapital.masterdb.activity.ActivityLog;
import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.auth.permission.ForbiddenException;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.brands.BrandService;
import ca.nordencapital.masterdb.brands.BrandService.BrandRow;
import ca.nordencapital.masterdb.contacts.ErasedEmails;
import ca.nordencapital.masterdb.lists.ListRow;
import ca.nordencapital.masterdb.validation.engine.EmailAddress;
import ca.nordencapital.masterdb.web.error.ApiException;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import ca.nordencapital.masterdb.web.error.ConflictException;
import ca.nordencapital.masterdb.web.error.ErrorCode;
import ca.nordencapital.masterdb.web.error.NotFoundException;
import ca.nordencapital.masterdb.web.paging.PageResponse;
import ca.nordencapital.masterdb.workspace.CurrentWorkspace;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Do Not Email (V27): blocks on an address, global (hard bounce, complaint,
 * spam trap, manual), per business or per brand (unsubscribe, manual). Add by
 * hand, remove with a reason (global: Owner only), the page per workspace,
 * CSV export, and the validation feed (a hard-invalid result of our SMTP
 * checker becomes a global hard-bounce block).
 *
 * <p>Hooks for later modules: {@link #add} (bounce/complaint feeds of the
 * sending software, unsubscribe links) and {@link Blocks} (segments, audience
 * builder, consent-checked imports).
 */
@Service
public class DoNotEmailService {

    public enum Scope { GLOBAL, WORKSPACE, BRAND }

    /** Why. Global: HARD_BOUNCE, COMPLAINT, SPAM_TRAP, MANUAL; business or brand: UNSUBSCRIBE, MANUAL. */
    public enum Reason {
        HARD_BOUNCE, COMPLAINT, SPAM_TRAP, UNSUBSCRIBE, MANUAL;

        boolean allowedIn(Scope scope) {
            return scope == Scope.GLOBAL ? this != UNSUBSCRIBE : this == UNSUBSCRIBE || this == MANUAL;
        }
    }

    /** Where a block came from. */
    public enum Source { MANUAL, VALIDATION, FEED, UNSUBSCRIBE_LINK }

    static final int NOTE_MAX = 500;
    static final String VALIDATION_NOTE = "Our SMTP check: the mailbox does not exist (hard bounce)";

    static final Map<String, String> SORT_COLUMNS = Map.of("email", "s.email", "createdAt", "s.created_at",
            "reason", "s.reason", "scope", "s.scope", "removedAt", "s.removed_at");

    private final JdbcTemplate jdbc;
    private final BrandService brands;
    private final ActivityLog activity;
    private final Clock clock;

    public DoNotEmailService(JdbcTemplate jdbc, BrandService brands, ActivityLog activity, Clock clock) {
        this.jdbc = jdbc;
        this.brands = brands;
        this.activity = activity;
        this.clock = clock;
    }

    // ---- views -------------------------------------------------------------------

    public record BrandRef(UUID publicId, String name) {
    }

    /**
     * A row of the Do Not Email page. {@code contactId} is set when the address
     * is a contact of this workspace (a link to its page).
     */
    public record BlockView(UUID publicId, String email, Scope scope, BrandRef brand, Reason reason, Source source,
            String note, Instant createdAt, String createdBy, boolean active, Instant removedAt, String removedBy,
            String removedNote, UUID contactId) {
    }

    /** An active block, as shown on a contact (page, list row). */
    public record ActiveBlock(UUID publicId, Scope scope, Reason reason, BrandRef brand, Instant createdAt) {
    }

    /** {@code status}: ACTIVE (default), REMOVED or ALL. */
    public record Filter(String q, Scope scope, Reason reason, UUID brand, String status) {
    }

    public record BlockRequest(String email, Scope scope, UUID brandId, Reason reason, String note) {
    }

    public record Created(boolean created, BlockView block) {
    }

    // ---- page --------------------------------------------------------------------

    private static final String SELECT = "select s.*, b.public_id as brand_public_id, b.name as brand_name, "
            + "(select c.public_id from contacts c where c.email = s.email and exists (select 1 from contact_brands cb "
            + "where cb.contact_id = c.id and cb.workspace_id = ?)) as contact_public_id from suppressions s left join "
            + "brands b on b.id = s.brand_id";

    private static final RowMapper<BlockView> VIEW = (rs, n) -> new BlockView(rs.getObject("public_id", UUID.class),
            rs.getString("email"), Scope.valueOf(rs.getString("scope")), rs.getObject("brand_public_id") == null ? null
            : new BrandRef(rs.getObject("brand_public_id", UUID.class), rs.getString("brand_name")),
            Reason.valueOf(rs.getString("reason")), Source.valueOf(rs.getString("source")), rs.getString("note"),
            ts(rs.getTimestamp("created_at")), rs.getString("actor_label"), rs.getTimestamp("removed_at") == null,
            ts(rs.getTimestamp("removed_at")), rs.getString("removed_by_label"), rs.getString("removed_note"),
            rs.getObject("contact_public_id", UUID.class));

    /** The current workspace's page: its business and brand blocks plus every global block. */
    @Transactional(readOnly = true)
    public PageResponse<BlockView> page(Filter f, Pageable pageable) {
        long workspace = CurrentWorkspace.id();
        List<Object> args = new ArrayList<>();
        String where = where(f, workspace, args);
        Long total = jdbc.queryForObject("select count(*) from suppressions s" + where, Long.class, args.toArray());
        List<Object> all = new ArrayList<>();
        all.add(workspace);
        all.addAll(args);
        all.add(pageable.getPageSize());
        all.add(pageable.getOffset());
        List<BlockView> items = jdbc.query(SELECT + where + order(pageable) + " limit ? offset ?", VIEW,
                all.toArray());
        long count = total == null ? 0 : total;
        int pages = (int) ((count + pageable.getPageSize() - 1) / pageable.getPageSize());
        return new PageResponse<>(items, pageable.getPageNumber(), pageable.getPageSize(), count, pages);
    }

    /** Same filters, every row (oldest first); {@code start} runs once they are checked. Returns how many. Logged. */
    @Transactional
    public int export(AuthPrincipal caller, Filter f, Runnable start, Consumer<BlockView> sink) {
        long workspace = CurrentWorkspace.id();
        List<Object> args = new ArrayList<>();
        args.add(workspace);
        String where = where(f, workspace, args);
        // Headers only once the filters passed (a refusal stays a normal error answer).
        start.run();
        int[] n = {0};
        jdbc.query(con -> {
            var ps = con.prepareStatement(SELECT + where + " order by s.created_at, s.id");
            ps.setFetchSize(2000);
            for (int i = 0; i < args.size(); i++) {
                ps.setObject(i + 1, args.get(i));
            }
            return ps;
        }, rs -> {
            sink.accept(VIEW.mapRow(rs, n[0]));
            n[0]++;
        });
        activity.record(ActivityAction.DNE_EXPORTED, Party.of(caller), Party.label("Do Not Email"),
                Map.of("rows", n[0]));
        return n[0];
    }

    private String where(Filter f, long workspace, List<Object> args) {
        List<String> parts = new ArrayList<>();
        parts.add("(s.scope = 'GLOBAL' or s.workspace_id = ?)");
        args.add(workspace);
        String status = f.status() == null || f.status().isBlank() ? "ACTIVE" : f.status().trim()
                .toUpperCase(Locale.ROOT);
        switch (status) {
            case "ACTIVE" -> parts.add("s.removed_at is null");
            case "REMOVED" -> parts.add("s.removed_at is not null");
            case "ALL" -> { }
            default -> throw BadRequestException.validation("status", "must be ACTIVE, REMOVED or ALL");
        }
        if (f.q() != null && !f.q().isBlank()) {
            parts.add("s.email like ? escape '\\'");
            args.add(like(f.q()));
        }
        if (f.scope() != null) {
            parts.add("s.scope = ?");
            args.add(f.scope().name());
        }
        if (f.reason() != null) {
            parts.add("s.reason = ?");
            args.add(f.reason().name());
        }
        if (f.brand() != null) {
            parts.add("s.brand_id = ?");
            args.add(brands.find(f.brand()).id());
        }
        return " where " + String.join(" and ", parts);
    }

    private static String order(Pageable pageable) {
        StringBuilder order = new StringBuilder(" order by ");
        for (Sort.Order o : pageable.getSort()) {
            order.append(SORT_COLUMNS.get(o.getProperty())).append(o.isAscending() ? " asc" : " desc")
                    .append(" nulls last, ");
        }
        return order.append("s.created_at desc, s.id desc").toString();
    }

    // ---- per contact ---------------------------------------------------------------

    /** Active blocks of these addresses seen from a workspace (global ones first). */
    @Transactional(readOnly = true)
    public Map<String, List<ActiveBlock>> active(Collection<String> emails, long workspaceId) {
        if (emails.isEmpty()) {
            return Map.of();
        }
        String in = emails.stream().map(e -> "?").collect(Collectors.joining(","));
        Map<String, List<ActiveBlock>> out = new LinkedHashMap<>();
        jdbc.query("select s.email, s.public_id, s.scope, s.reason, s.created_at, b.public_id, b.name from "
                + "suppressions s left join brands b on b.id = s.brand_id where s.email in (" + in + ") and "
                + Blocks.visibleIn("s", workspaceId) + " order by (s.scope = 'GLOBAL') desc, s.created_at", rs -> {
                    out.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(new ActiveBlock(
                            rs.getObject(2, UUID.class), Scope.valueOf(rs.getString(3)),
                            Reason.valueOf(rs.getString(4)), rs.getObject(6) == null ? null
                            : new BrandRef(rs.getObject(6, UUID.class), rs.getString(7)), ts(rs.getTimestamp(5))));
                }, emails.toArray());
        return out;
    }

    // ---- change ------------------------------------------------------------------

    /** 409 {@code CONTACT_ERASED}: an erased address is never stored again, not even as a block. */
    static class ErasedException extends ApiException {
        ErasedException() {
            super(HttpStatus.CONFLICT, ErrorCode.CONTACT_ERASED, "This address was erased (right to be forgotten): "
                    + "it can never be imported or emailed again, nothing more to block.", null);
        }
    }

    /**
     * Blocks an address by hand. The reason must fit the scope; a business or
     * brand block is in the current workspace. Already blocked in that scope:
     * the existing block, {@code created} false.
     */
    @Transactional
    public Created block(AuthPrincipal caller, BlockRequest req) {
        EmailAddress email = EmailAddress.parse(req.email())
                .orElseThrow(() -> BadRequestException.validation("email", "is not an email address"));
        String norm = email.normalized();
        if (req.scope() == null) {
            throw BadRequestException.validation("scope", "is required (GLOBAL, WORKSPACE or BRAND)");
        }
        if (req.reason() == null) {
            throw BadRequestException.validation("reason", "is required");
        }
        if (!req.reason().allowedIn(req.scope())) {
            throw BadRequestException.validation("reason", req.scope() == Scope.GLOBAL
                    ? "an unsubscribe is for a brand or a business, not global"
                    : "a business or brand block is an unsubscribe or manual");
        }
        String note = note(req.note());
        Long workspaceId = null;
        BrandRow brand = null;
        if (req.scope() != Scope.GLOBAL) {
            workspaceId = CurrentWorkspace.id();
        }
        if (req.scope() == Scope.BRAND) {
            if (req.brandId() == null) {
                throw BadRequestException.validation("brandId", "is required for a brand block");
            }
            brand = brands.find(req.brandId());
        } else if (req.brandId() != null) {
            throw BadRequestException.validation("brandId", "only for a brand block");
        }
        if (erased(norm)) {
            throw new ErasedException();
        }
        Party actor = Party.of(caller);
        Long id = add(norm, req.scope(), workspaceId, brand, req.reason(), Source.MANUAL, note, null, actor,
                Timestamp.from(clock.instant()));
        boolean created = id != null;
        BlockView view = created ? byId(id) : existing(norm, req.scope(), workspaceId, brand);
        if (created) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("scope", req.scope().name());
            d.put("reason", req.reason().name());
            if (brand != null) {
                d.put("brand", brand.name());
            }
            activity.record(ActivityAction.DNE_BLOCKED, actor, new Party(view.publicId(), norm), d);
        }
        return new Created(created, view);
    }

    /**
     * Stores a block and its timeline entry (when the address is a contact).
     * Returns the new row's id, or null when the address is already blocked in
     * that scope. The hook for feeds (bounces, complaints, unsubscribe links).
     * Runs in the caller's transaction; the caller checks erasure and permissions.
     */
    public Long add(String norm, Scope scope, Long workspaceId, BrandRow brand, Reason reason, Source source,
            String note, UUID ref, Party actor, Timestamp now) {
        List<Long> ids = jdbc.queryForList("insert into suppressions (email, scope, workspace_id, brand_id, reason, "
                + "source, note, ref_id, created_at, actor_public_id, actor_label) values (?,?,?,?,?,?,?,?,?,?,?) on "
                + "conflict (email, scope, coalesce(workspace_id, 0), coalesce(brand_id, 0)) where removed_at is null do "
                + "nothing returning id", Long.class, norm, scope.name(), workspaceId, brand == null ? null : brand.id(),
                reason.name(), source.name(), note, ref, now, actor == null ? null : actor.publicId(),
                actor == null ? null : cut(actor.label(), 254));
        if (ids.isEmpty()) {
            return null;
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("scope", scope.name());
        d.put("reason", reason.name());
        d.put("source", source.name());
        if (brand != null) {
            d.put("brandName", brand.name());
        }
        if (note != null) {
            d.put("note", note);
        }
        event(norm, scope == Scope.GLOBAL ? null : workspaceId, brand == null ? null : brand.id(), "BLOCKED", d, ref,
                actor, now);
        return ids.getFirst();
    }

    /**
     * Removes a block (it stays in the history, marked removed). Needs a
     * reason; a global block only by the Owner.
     */
    @Transactional
    public BlockView remove(AuthPrincipal caller, UUID publicId, String rawNote) {
        long workspace = CurrentWorkspace.id();
        List<BlockView> found = jdbc.query(SELECT + " where s.public_id = ? and (s.scope = 'GLOBAL' or "
                + "s.workspace_id = ?)", VIEW, workspace, publicId, workspace);
        if (found.isEmpty()) {
            throw new NotFoundException("This block is not on this workspace's Do Not Email list.");
        }
        BlockView b = found.getFirst();
        if (b.scope() == Scope.GLOBAL && !caller.owner()) {
            throw new ForbiddenException("Only the Owner can remove a global block.");
        }
        if (!b.active()) {
            throw new ConflictException("This block was already removed.");
        }
        String note = note(rawNote);
        Timestamp now = Timestamp.from(clock.instant());
        Party actor = Party.of(caller);
        jdbc.update("update suppressions set removed_at = ?, removed_by_public_id = ?, removed_by_label = ?, "
                + "removed_note = ? where public_id = ? and removed_at is null", now, actor.publicId(),
                cut(actor.label(), 254), note, publicId);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("scope", b.scope().name());
        d.put("reason", b.reason().name());
        if (b.brand() != null) {
            d.put("brandName", b.brand().name());
        }
        d.put("note", note);
        Long brandId = b.brand() == null ? null : brands.find(b.brand().publicId()).id();
        event(b.email(), b.scope() == Scope.GLOBAL ? null : workspace, brandId, "UNBLOCKED", d, null, actor, now);
        Map<String, Object> a = new LinkedHashMap<>(d);
        a.remove("brandName");
        if (b.brand() != null) {
            a.put("brand", b.brand().name());
        }
        activity.record(ActivityAction.DNE_UNBLOCKED, actor, new Party(b.publicId(), b.email()), a);
        return byId(jdbc.queryForObject("select id from suppressions where public_id = ?", Long.class, publicId));
    }

    // ---- validation feed -----------------------------------------------------------

    /**
     * After a validation job completed: each address our SMTP checker found
     * hard-invalid (category BOUNCE: the mailbox doesn't exist, or the domain
     * takes no mail) gets a global HARD_BOUNCE block (source VALIDATION, the
     * job as ref), unless it is already blocked globally. Every other result
     * (valid, soft bounce, reject, catch-all, unknown) blocks nothing, and a
     * later valid result never lifts a block. Returns how many were added.
     */
    @Transactional
    public int fromValidationJob(long jobId) {
        List<Map<String, Object>> job = jdbc.queryForList("select public_id, name, workspace_id from validation_jobs "
                + "where id = ?", jobId);
        if (job.isEmpty()) {
            return 0;
        }
        UUID ref = (UUID) job.getFirst().get("public_id");
        String jobName = String.valueOf(job.getFirst().get("name"));
        List<String> added = jdbc.queryForList("insert into suppressions (email, scope, reason, source, note, ref_id, "
                + "created_at, actor_label) select x.email, 'GLOBAL', 'HARD_BOUNCE', 'VALIDATION', ?, ?, x.at, 'MasterDB' "
                + "from (select lower(e.email) as email, min(coalesce(e.checked_at, now())) as at from "
                + "validation_job_emails e where e.job_id = ? and e.category = 'BOUNCE' and lower(e.email) not like "
                + "'%@erased.invalid' group by lower(e.email)) x on conflict (email, scope, coalesce(workspace_id, 0), "
                + "coalesce(brand_id, 0)) where removed_at is null do nothing returning email", String.class,
                VALIDATION_NOTE, ref, jobId);
        if (added.isEmpty()) {
            return 0;
        }
        // The "once" check reads the job's earlier entries into a hashed set (none on a first run), never a per-row
        // anti-join that stale statistics could turn into a scan of the whole timeline per address.
        jdbc.update("insert into contact_events (contact_id, type, details, ref_id, actor_label, occurred_at) select "
                + "c.id, 'BLOCKED', jsonb_build_object('scope', 'GLOBAL', 'reason', 'HARD_BOUNCE', 'source', "
                + "'VALIDATION', 'jobName', ?::text), ?, 'MasterDB', s.created_at from suppressions s join contacts c on "
                + "c.email = s.email where s.ref_id = ? and s.source = 'VALIDATION' and s.removed_at is null and "
                + "c.id not in (select e.contact_id from contact_events e where e.ref_id = ? and e.type = 'BLOCKED')",
                jobName, ref, ref, ref);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("job", ref.toString());
        d.put("blocked", added.size());
        activity.recordIn(((Number) job.getFirst().get("workspace_id")).longValue(),
                ActivityAction.DNE_VALIDATION_BLOCKS, Party.label("MasterDB"), Party.label(jobName), d);
        return added.size();
    }

    // ---- lists ---------------------------------------------------------------------

    /** How many members (rows) of a list are blocked for its brand (none: global and business blocks). */
    public long blockedInList(ListRow l) {
        Long n = jdbc.queryForObject("select count(*) from list_members m join contacts c on c.id = m.contact_id "
                + "where m.list_id = ? and c.email in (select s.email from suppressions s where "
                + Blocks.appliesTo("s", l.workspaceId(), l.brandId()) + ")", Long.class, l.id());
        return n == null ? 0 : n;
    }

    // ---- helpers -------------------------------------------------------------------

    private BlockView byId(long id) {
        return jdbc.query(SELECT + " where s.id = ?", VIEW, CurrentWorkspace.id(), id).getFirst();
    }

    private BlockView existing(String norm, Scope scope, Long workspaceId, BrandRow brand) {
        return jdbc.query(SELECT + " where s.email = ? and s.scope = ? and coalesce(s.workspace_id, 0) = ? and "
                + "coalesce(s.brand_id, 0) = ? and s.removed_at is null", VIEW, CurrentWorkspace.id(), norm,
                scope.name(), workspaceId == null ? 0L : workspaceId, brand == null ? 0L : brand.id()).getFirst();
    }

    private void event(String norm, Long workspaceId, Long brandId, String type, Map<String, ?> details, UUID ref,
            Party actor, Timestamp at) {
        jdbc.update("insert into contact_events (contact_id, workspace_id, brand_id, type, details, ref_id, "
                + "actor_public_id, actor_label, occurred_at) select id, ?, ?, ?, ?::jsonb, ?, ?, ?, ? from contacts "
                + "where email = ?", workspaceId, brandId, type, ListRow.json(details), ref,
                actor == null ? null : actor.publicId(), actor == null ? null : cut(actor.label(), 254), at, norm);
    }

    private boolean erased(String norm) {
        Integer n = jdbc.queryForObject("select count(*) from erased_emails where email_hash = ?", Integer.class,
                ErasedEmails.hash(norm));
        return n != null && n > 0;
    }

    static String note(String raw) {
        String v = raw == null ? "" : raw.strip().replaceAll("\\s+", " ");
        if (v.isEmpty()) {
            throw BadRequestException.validation("note", "give the reason");
        }
        if (v.length() > NOTE_MAX) {
            throw BadRequestException.validation("note", "is longer than " + NOTE_MAX + " characters");
        }
        return v;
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
