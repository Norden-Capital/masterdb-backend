package ca.nordencapital.masterdb.tags;

import ca.nordencapital.masterdb.activity.ActivityAction;
import ca.nordencapital.masterdb.activity.ActivityLog;
import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.contacts.ContactService;
import ca.nordencapital.masterdb.contacts.ContactService.Filter;
import ca.nordencapital.masterdb.contacts.ContactService.TagRef;
import ca.nordencapital.masterdb.lists.ListRow;
import ca.nordencapital.masterdb.segments.SegmentSql;
import ca.nordencapital.masterdb.web.error.ApiException;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import ca.nordencapital.masterdb.web.error.ConflictException;
import ca.nordencapital.masterdb.web.error.ErrorCode;
import ca.nordencapital.masterdb.web.error.NotFoundException;
import ca.nordencapital.masterdb.workspace.CurrentWorkspace;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Tags (V30): a workspace's own labels on its contacts. Add, rename, delete;
 * tag and untag one contact or many at once (a selection, or every contact a
 * Contacts-page filter shows), always set-based. Each change goes on the
 * contacts' timelines and in the activity log.
 */
@Service
public class TagService {

    static final int NAME_MAX = 60;
    static final int DESCRIPTION_MAX = 300;
    /** Most contacts in one hand-picked selection (a filter has no limit). */
    static final int SELECTION_MAX = 1000;
    /** A bulk change at least this big refreshes the planner's statistics of contact_tags. */
    static final int ANALYZE_AFTER = 10_000;

    private final JdbcTemplate jdbc;
    private final ActivityLog activity;
    private final Clock clock;
    private final ContactService contacts;

    public TagService(JdbcTemplate jdbc, ActivityLog activity, Clock clock, ContactService contacts) {
        this.jdbc = jdbc;
        this.activity = activity;
        this.clock = clock;
        this.contacts = contacts;
    }

    public record TagView(UUID publicId, String name, String description, long contacts, Instant createdAt,
            Instant updatedAt) {
    }

    public record TagRequest(String name, String description) {
    }

    public enum BulkAction { ADD, REMOVE }

    /** Exactly one of {@code contactIds} (a selection) or {@code filter} (the Contacts page's filters). */
    public record BulkRequest(UUID tagId, BulkAction action, List<UUID> contactIds, Filter filter) {
    }

    /** {@code changed}: contacts that got (or lost) the tag; the others already had it (or didn't). */
    public record BulkResult(String tag, BulkAction action, long changed) {
    }

    record TagRow(long id, UUID publicId, String name) {
    }

    /** 409 {@code TAG_IN_USE}: segments still filter on the tag. */
    public static class InUseException extends ApiException {
        public InUseException(List<String> segments) {
            super(HttpStatus.CONFLICT, ErrorCode.TAG_IN_USE, "Segments use this tag: " + String.join(", ", segments)
                    + ". Take it out of them first.", null);
        }
    }

    // ---- tags --------------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<TagView> list() {
        return jdbc.query("select t.*, (select count(*) from contact_tags ct where ct.tag_id = t.id) as n from tags t "
                + "where t.workspace_id = ? order by lower(t.name)", (rs, i) -> new TagView(rs.getObject("public_id",
                UUID.class), rs.getString("name"), rs.getString("description"), rs.getLong("n"),
                rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant()),
                CurrentWorkspace.id());
    }

    /** Names only, for pickers: anyone working in the workspace. */
    @Transactional(readOnly = true)
    public List<TagRef> options() {
        return jdbc.query("select public_id, name from tags where workspace_id = ? order by lower(name)",
                (rs, i) -> new TagRef(rs.getObject(1, UUID.class), rs.getString(2)), CurrentWorkspace.id());
    }

    @Transactional
    public TagView create(AuthPrincipal caller, TagRequest req) {
        String name = name(req.name());
        String description = ContactServiceText.text("description", req.description(), DESCRIPTION_MAX);
        Timestamp now = Timestamp.from(clock.instant());
        UUID id;
        try {
            id = jdbc.queryForObject("insert into tags (workspace_id, name, description, created_at, updated_at, "
                    + "actor_label) values (?,?,?,?,?,?) returning public_id", UUID.class, CurrentWorkspace.id(), name,
                    description, now, now, cut(caller.email()));
        } catch (DuplicateKeyException e) {
            throw duplicate(name);
        }
        activity.record(ActivityAction.TAG_CREATED, Party.of(caller), Party.label(name), Map.of("tag", name));
        return view(find(id));
    }

    @Transactional
    public TagView update(AuthPrincipal caller, UUID publicId, TagRequest req) {
        TagRow t = find(publicId);
        String name = name(req.name());
        String description = ContactServiceText.text("description", req.description(), DESCRIPTION_MAX);
        try {
            jdbc.update("update tags set name = ?, description = ?, updated_at = ? where id = ?", name, description,
                    Timestamp.from(clock.instant()), t.id());
        } catch (DuplicateKeyException e) {
            throw duplicate(name);
        }
        if (!name.equals(t.name())) {
            activity.record(ActivityAction.TAG_RENAMED, Party.of(caller), Party.label(name), Map.of("tag", name,
                    "before", t.name()));
        }
        return view(find(publicId));
    }

    /** Removes the tag from every contact. Refused while a live segment's current version filters on it. */
    @Transactional
    public void delete(AuthPrincipal caller, UUID publicId) {
        TagRow t = find(publicId);
        List<String> using = jdbc.queryForList("select s.name from segments s join segment_versions v on v.segment_id "
                + "= s.id and v.version = s.current_version where s.workspace_id = ? and s.archived_at is null and "
                + "(v.definition->'tags' @> jsonb_build_array(?::text) or v.definition->'withoutTags' @> "
                + "jsonb_build_array(?::text)) order by lower(s.name)", String.class, CurrentWorkspace.id(),
                t.publicId().toString(), t.publicId().toString());
        if (!using.isEmpty()) {
            throw new InUseException(using);
        }
        int n = jdbc.update("delete from contact_tags where tag_id = ?", t.id());
        jdbc.update("delete from tags where id = ?", t.id());
        activity.record(ActivityAction.TAG_DELETED, Party.of(caller), Party.label(t.name()), Map.of("tag", t.name(),
                "contacts", n));
    }

    // ---- tagging -------------------------------------------------------------------

    /** One contact: puts the tag on (no-op when it has it). Returns the contact's tags here. */
    @Transactional
    public List<TagRef> tagOne(AuthPrincipal caller, UUID contactId, UUID tagId) {
        Contact c = contact(contactId);
        TagRow t = tagFor("tagId", tagId);
        long n = change(caller, t, BulkAction.ADD, "select " + c.id() + " as id", List.of(), "SINGLE");
        if (n > 0) {
            activity.record(ActivityAction.CONTACTS_TAGGED, Party.of(caller), new Party(c.publicId(), c.email()),
                    Map.of("tag", t.name(), "contacts", 1, "via", "SINGLE"));
        }
        return tagsOf(c.id());
    }

    @Transactional
    public List<TagRef> untagOne(AuthPrincipal caller, UUID contactId, UUID tagId) {
        Contact c = contact(contactId);
        TagRow t = find(tagId);
        long n = change(caller, t, BulkAction.REMOVE, "select " + c.id() + " as id", List.of(), "SINGLE");
        if (n > 0) {
            activity.record(ActivityAction.CONTACTS_UNTAGGED, Party.of(caller), new Party(c.publicId(), c.email()),
                    Map.of("tag", t.name(), "contacts", 1, "via", "SINGLE"));
        }
        return tagsOf(c.id());
    }

    /** Many contacts in one statement: a selection (up to 1,000) or every contact the filter shows. */
    @Transactional
    public BulkResult bulk(AuthPrincipal caller, BulkRequest req) {
        if (req.action() == null) {
            throw BadRequestException.validation("action", "must be ADD or REMOVE");
        }
        TagRow t = tagFor("tagId", req.tagId());
        long workspace = CurrentWorkspace.id();
        boolean selection = req.contactIds() != null && !req.contactIds().isEmpty();
        if (selection == (req.filter() != null)) {
            throw BadRequestException.validation("contactIds", "give either contactIds or filter");
        }
        String target;
        List<Object> args = new ArrayList<>();
        String via;
        if (selection) {
            LinkedHashSet<UUID> ids = new LinkedHashSet<>(req.contactIds());
            if (ids.size() > SELECTION_MAX) {
                throw BadRequestException.validation("contactIds", "at most " + SELECTION_MAX + " at once (use a "
                        + "filter for more)");
            }
            target = "select c.id from contacts c where c.public_id in (" + ids.stream().map(x -> "?")
                    .collect(Collectors.joining(",")) + ") and exists (select 1 from contact_brands cb where "
                    + "cb.contact_id = c.id and cb.workspace_id = " + workspace + ")";
            args.addAll(ids);
            via = "SELECTION";
        } else {
            target = "select c.id from contacts c" + contacts.where(req.filter(), workspace, args);
            via = "FILTER";
        }
        long n = change(caller, t, req.action(), target, args, via);
        if (n > 0) {
            activity.record(req.action() == BulkAction.ADD ? ActivityAction.CONTACTS_TAGGED
                    : ActivityAction.CONTACTS_UNTAGGED, Party.of(caller), Party.label(t.name()), Map.of("tag", t.name(),
                    "contacts", n, "via", via));
        }
        return new BulkResult(t.name(), req.action(), n);
    }

    /**
     * Tags or untags every contact {@code target} selects ({@code select … id}), and writes one timeline entry per
     * contact that changed, in one statement (no per-row work). Returns how many changed.
     */
    private long change(AuthPrincipal caller, TagRow t, BulkAction action, String target, List<Object> targetArgs,
            String via) {
        long workspace = CurrentWorkspace.id();
        Timestamp now = Timestamp.from(clock.instant());
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("tag", t.name());
        d.put("via", via.equals("SINGLE") ? "SINGLE" : "BULK");
        List<Object> args = new ArrayList<>(targetArgs);
        String step;
        if (action == BulkAction.ADD) {
            step = "changed as (insert into contact_tags (tag_id, contact_id, workspace_id, tagged_at, actor_label) "
                    + "select ?, x.id, ?, ?, ? from target x on conflict do nothing returning contact_id)";
            args.addAll(List.of(t.id(), workspace, now, cut(caller.email())));
        } else {
            step = "changed as (delete from contact_tags ct using target x where ct.tag_id = ? and ct.contact_id = "
                    + "x.id returning ct.contact_id)";
            args.add(t.id());
        }
        args.addAll(List.of(workspace, action == BulkAction.ADD ? "TAGGED" : "UNTAGGED", ListRow.json(d),
                caller.userPublicId(), cut(caller.email()), now));
        SegmentSql.setBased(jdbc);
        int n = jdbc.update("with target as (" + target + "), " + step + " insert into contact_events (contact_id, "
                + "workspace_id, type, details, actor_public_id, actor_label, occurred_at) select contact_id, ?, ?, "
                + "?::jsonb, ?, ?, ? from changed", args.toArray());
        if (n >= ANALYZE_AFTER) {
            // Segments right after a big change would otherwise be planned on statistics from before it.
            jdbc.execute("analyze contact_tags");
        }
        return n;
    }

    // ---- helpers -------------------------------------------------------------------

    record Contact(long id, UUID publicId, String email) {
    }

    private Contact contact(UUID publicId) {
        return jdbc.query("select c.id, c.public_id, c.email from contacts c where c.public_id = ? and exists (select "
                + "1 from contact_brands cb where cb.contact_id = c.id and cb.workspace_id = ?)", (rs, i) -> new Contact(
                rs.getLong(1), rs.getObject(2, UUID.class), rs.getString(3)), publicId, CurrentWorkspace.id())
                .stream().findFirst().orElseThrow(() -> new NotFoundException("This contact is not in this workspace."));
    }

    private List<TagRef> tagsOf(long contactId) {
        return jdbc.query("select t.public_id, t.name from contact_tags ct join tags t on t.id = ct.tag_id where "
                + "ct.contact_id = ? and ct.workspace_id = ? order by lower(t.name)", (rs, i) -> new TagRef(
                rs.getObject(1, UUID.class), rs.getString(2)), contactId, CurrentWorkspace.id());
    }

    TagRow find(UUID publicId) {
        return jdbc.query("select id, public_id, name from tags where public_id = ? and workspace_id = ?",
                (rs, i) -> new TagRow(rs.getLong(1), rs.getObject(2, UUID.class), rs.getString(3)), publicId,
                CurrentWorkspace.id()).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("This tag is not in this workspace."));
    }

    /** A tag to put on contacts: only registered tags of this workspace (400 otherwise). */
    private TagRow tagFor(String field, UUID publicId) {
        if (publicId == null) {
            throw BadRequestException.validation(field, "is required");
        }
        return jdbc.query("select id, public_id, name from tags where public_id = ? and workspace_id = ?",
                (rs, i) -> new TagRow(rs.getLong(1), rs.getObject(2, UUID.class), rs.getString(3)), publicId,
                CurrentWorkspace.id()).stream().findFirst()
                .orElseThrow(() -> BadRequestException.validation(field, "is not a tag of this workspace"));
    }

    private TagView view(TagRow t) {
        return list().stream().filter(v -> v.publicId().equals(t.publicId())).findFirst().orElseThrow();
    }

    private static String name(String raw) {
        String name = ContactServiceText.text("name", raw, NAME_MAX);
        if (name == null) {
            throw BadRequestException.validation("name", "is required");
        }
        return name;
    }

    private static ConflictException duplicate(String name) {
        return new ConflictException("There is already a tag called \"" + name + "\" in this workspace.");
    }

    private static String cut(String v) {
        return v == null ? null : v.length() <= 254 ? v : v.substring(0, 254);
    }

    /** Same trimming as the contact fields: inner spaces collapsed, blank = null. */
    static final class ContactServiceText {
        private ContactServiceText() {
        }

        static String text(String field, String value, int max) {
            String v = value == null ? "" : value.strip().replaceAll("\\s+", " ");
            if (v.length() > max) {
                throw BadRequestException.validation(field, "is longer than " + max + " characters");
            }
            return v.isEmpty() ? null : v;
        }
    }
}
