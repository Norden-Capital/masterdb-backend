package ca.nordencapital.masterdb.segments;

import ca.nordencapital.masterdb.activity.ActivityAction;
import ca.nordencapital.masterdb.activity.ActivityLog;
import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.segments.SegmentSql.Built;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import ca.nordencapital.masterdb.web.error.ConflictException;
import ca.nordencapital.masterdb.web.error.NotFoundException;
import ca.nordencapital.masterdb.workspace.CurrentWorkspace;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Segments (V31): saved filters on the workspace's contacts. Saving a changed
 * filter adds a version (old versions stay readable, never edited); the
 * live preview counts with the same set-based SQL the Audience Builder uses.
 */
@Service
public class SegmentService {

    static final int NAME_MAX = 80;
    static final int DESCRIPTION_MAX = 300;
    static final int SAMPLE = 5;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcTemplate jdbc;
    private final SegmentSql sql;
    private final ActivityLog activity;
    private final Clock clock;

    public SegmentService(JdbcTemplate jdbc, SegmentSql sql, ActivityLog activity, Clock clock) {
        this.jdbc = jdbc;
        this.sql = sql;
        this.activity = activity;
        this.clock = clock;
    }

    public record SegmentSummary(UUID publicId, String name, String description, int version, Long matched,
            Instant updatedAt) {
    }

    public record VersionInfo(int version, Instant createdAt, String createdBy, Long matched) {
    }

    /**
     * {@code names}: the brands, tags and lists the definition points at, by public id; null for one that no longer
     * exists (a deleted tag or list).
     */
    public record SegmentDetail(UUID publicId, String name, String description, int version,
            SegmentDefinition definition, Map<UUID, String> names, List<VersionInfo> versions, Instant createdAt,
            Instant updatedAt) {
    }

    public record VersionView(UUID segment, String name, int version, boolean current, SegmentDefinition definition,
            Map<UUID, String> names, Instant createdAt, String createdBy, Long matched) {
    }

    /** {@code sample}: up to 5 matching addresses, masked (a***@domain). */
    public record Preview(long count, List<String> sample) {
    }

    public record Option(UUID publicId, String name, int version) {
    }

    public record SegmentRequest(String name, String description, SegmentDefinition definition) {
    }

    /** A segment version as used by the Audience Builder. */
    public record Pinned(long segmentId, UUID publicId, String name, int version, SegmentDefinition definition) {
    }

    record SegmentRow(long id, UUID publicId, String name, String description, int version, Instant createdAt,
            Instant updatedAt) {
    }

    // ---- read --------------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<SegmentSummary> list() {
        return jdbc.query("select s.public_id, s.name, s.description, s.current_version, v.matched, s.updated_at from "
                + "segments s join segment_versions v on v.segment_id = s.id and v.version = s.current_version where "
                + "s.workspace_id = ? and s.archived_at is null order by lower(s.name)", (rs, i) -> new SegmentSummary(
                rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getInt(4),
                (Long) rs.getObject(5), rs.getTimestamp(6).toInstant()), CurrentWorkspace.id());
    }

    /** Names and current versions, for the Audience Builder's pickers. */
    @Transactional(readOnly = true)
    public List<Option> options() {
        return jdbc.query("select public_id, name, current_version from segments where workspace_id = ? and "
                + "archived_at is null order by lower(name)", (rs, i) -> new Option(rs.getObject(1, UUID.class),
                rs.getString(2), rs.getInt(3)), CurrentWorkspace.id());
    }

    @Transactional(readOnly = true)
    public SegmentDetail detail(UUID publicId) {
        SegmentRow s = find(publicId);
        SegmentDefinition d = definition(s.id(), s.version());
        List<VersionInfo> versions = jdbc.query("select version, created_at, actor_label, matched from "
                + "segment_versions where segment_id = ? order by version desc", (rs, i) -> new VersionInfo(
                rs.getInt(1), rs.getTimestamp(2).toInstant(), rs.getString(3), (Long) rs.getObject(4)), s.id());
        return new SegmentDetail(s.publicId(), s.name(), s.description(), s.version(), d, names(d), versions,
                s.createdAt(), s.updatedAt());
    }

    @Transactional(readOnly = true)
    public VersionView version(UUID publicId, int version) {
        SegmentRow s = find(publicId);
        return jdbc.query("select definition::text, created_at, actor_label, matched from segment_versions where "
                + "segment_id = ? and version = ?", (rs, i) -> {
                    SegmentDefinition d = parse(rs.getString(1));
                    return new VersionView(s.publicId(), s.name(), version, version == s.version(), d, names(d),
                            rs.getTimestamp(2).toInstant(), rs.getString(3), (Long) rs.getObject(4));
                }, s.id(), version).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("This segment has no version " + version + "."));
    }

    /** Live count of a filter (not saved) and a masked sample: the editor's preview. */
    @Transactional(readOnly = true)
    public Preview preview(SegmentDefinition definition) {
        SegmentDefinition d = require(definition);
        Built b = sql.build(d, CurrentWorkspace.id(), true);
        SegmentSql.setBased(jdbc);
        // One pass: the window counts every match before the limit keeps 5 of them.
        long[] count = {0};
        List<String> sample = jdbc.query("select c.email, count(*) over () from contacts c where c.id in (" + b.sql()
                + ") limit " + SAMPLE, (rs, i) -> {
                    count[0] = rs.getLong(2);
                    return mask(rs.getString(1));
                }, b.args().toArray());
        return new Preview(count[0], sample);
    }

    /** Live count of the segment's current version. */
    @Transactional(readOnly = true)
    public Preview count(UUID publicId) {
        SegmentRow s = find(publicId);
        Built b = sql.build(definition(s.id(), s.version()), CurrentWorkspace.id(), false);
        SegmentSql.setBased(jdbc);
        Long count = jdbc.queryForObject("select count(*) from (" + b.sql() + ") x", Long.class, b.args().toArray());
        return new Preview(count == null ? 0 : count, List.of());
    }

    // ---- change ------------------------------------------------------------------

    @Transactional
    public SegmentDetail create(AuthPrincipal caller, SegmentRequest req) {
        String name = name(req.name());
        String description = text("description", req.description(), DESCRIPTION_MAX);
        SegmentDefinition d = require(req.definition());
        long workspace = CurrentWorkspace.id();
        long matched = matched(d, workspace);
        Timestamp now = Timestamp.from(clock.instant());
        long id;
        try {
            id = jdbc.queryForObject("insert into segments (workspace_id, name, description, current_version, "
                    + "created_at, updated_at) values (?,?,?,1,?,?) returning id", Long.class, workspace, name,
                    description, now, now);
        } catch (DuplicateKeyException e) {
            throw duplicate(name);
        }
        addVersion(caller, id, 1, d, matched, now);
        UUID publicId = jdbc.queryForObject("select public_id from segments where id = ?", UUID.class, id);
        activity.record(ActivityAction.SEGMENT_CREATED, Party.of(caller), new Party(publicId, name),
                details(name, 1, matched));
        return detail(publicId);
    }

    /**
     * Name and description change in place; a changed filter becomes the next version (the old one stays as it
     * was). Saving the same filter again adds no version.
     */
    @Transactional
    public SegmentDetail update(AuthPrincipal caller, UUID publicId, SegmentRequest req) {
        SegmentRow s = find(publicId);
        jdbc.queryForObject("select id from segments where id = ? for update", Long.class, s.id());
        String name = name(req.name());
        String description = text("description", req.description(), DESCRIPTION_MAX);
        SegmentDefinition d = require(req.definition());
        Timestamp now = Timestamp.from(clock.instant());
        boolean changed = !d.equals(definition(s.id(), s.version()));
        try {
            jdbc.update("update segments set name = ?, description = ?, updated_at = ?, current_version = ? where "
                    + "id = ?", name, description, now, changed ? s.version() + 1 : s.version(), s.id());
        } catch (DuplicateKeyException e) {
            throw duplicate(name);
        }
        if (changed) {
            long matched = matched(d, CurrentWorkspace.id());
            addVersion(caller, s.id(), s.version() + 1, d, matched, now);
            activity.record(ActivityAction.SEGMENT_UPDATED, Party.of(caller), new Party(s.publicId(), name),
                    details(name, s.version() + 1, matched));
        } else if (!name.equals(s.name()) || !Objects.equals(description, s.description())) {
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("segment", name);
            det.put("version", s.version());
            if (!name.equals(s.name())) {
                det.put("before", s.name());
            }
            activity.record(ActivityAction.SEGMENT_UPDATED, Party.of(caller), new Party(s.publicId(), name), det);
        }
        return detail(publicId);
    }

    /** "Delete": archived, so past exports still name its versions. Its name is free again. */
    @Transactional
    public void archive(AuthPrincipal caller, UUID publicId) {
        SegmentRow s = find(publicId);
        jdbc.update("update segments set archived_at = ?, updated_at = ? where id = ?", Timestamp.from(clock.instant()),
                Timestamp.from(clock.instant()), s.id());
        activity.record(ActivityAction.SEGMENT_ARCHIVED, Party.of(caller), new Party(s.publicId(), s.name()),
                Map.of("segment", s.name(), "version", s.version()));
    }

    // ---- for the Audience Builder -----------------------------------------------------

    /** The current versions of these live segments of the workspace (400 for an unknown one). */
    public List<Pinned> pinned(String field, List<UUID> ids) {
        List<Pinned> out = new ArrayList<>();
        for (UUID id : ids) {
            List<SegmentRow> found = rows("s.public_id = ? and s.workspace_id = ? and s.archived_at is null", id,
                    CurrentWorkspace.id());
            if (found.isEmpty()) {
                throw BadRequestException.validation(field, id + " is not a segment of this workspace");
            }
            SegmentRow s = found.getFirst();
            out.add(new Pinned(s.id(), s.publicId(), s.name(), s.version(), definition(s.id(), s.version())));
        }
        return out;
    }

    // ---- helpers -------------------------------------------------------------------

    private void addVersion(AuthPrincipal caller, long segmentId, int version, SegmentDefinition d, long matched,
            Timestamp now) {
        jdbc.update("insert into segment_versions (segment_id, version, definition, matched, created_at, "
                + "actor_public_id, actor_label) values (?,?,?::jsonb,?,?,?,?)", segmentId, version,
                JSON.writeValueAsString(d), matched, now, caller.userPublicId(), cut(caller.email()));
    }

    private long matched(SegmentDefinition d, long workspace) {
        Built b = sql.build(d, workspace, true);
        SegmentSql.setBased(jdbc);
        Long n = jdbc.queryForObject("select count(*) from (" + b.sql() + ") x", Long.class, b.args().toArray());
        return n == null ? 0 : n;
    }

    SegmentDefinition definition(long segmentId, int version) {
        return parse(jdbc.queryForObject("select definition::text from segment_versions where segment_id = ? and "
                + "version = ?", String.class, segmentId, version));
    }

    static SegmentDefinition parse(String json) {
        return JSON.readValue(json, SegmentDefinition.class).normalized();
    }

    private Map<UUID, String> names(SegmentDefinition d) {
        Map<UUID, String> out = new LinkedHashMap<>();
        long workspace = CurrentWorkspace.id();
        for (UUID id : d.brands()) {
            out.put(id, one("select name from brands where public_id = ? and workspace_id = ?", id, workspace));
        }
        for (UUID id : d.tags()) {
            out.put(id, one("select name from tags where public_id = ? and workspace_id = ?", id, workspace));
        }
        for (UUID id : d.withoutTags()) {
            out.put(id, one("select name from tags where public_id = ? and workspace_id = ?", id, workspace));
        }
        for (UUID id : d.lists()) {
            out.put(id, one("select name from lists where public_id = ? and workspace_id = ?", id, workspace));
        }
        return out;
    }

    private String one(String q, UUID id, long workspace) {
        return jdbc.queryForList(q, String.class, id, workspace).stream().findFirst().orElse(null);
    }

    private SegmentRow find(UUID publicId) {
        return rows("s.public_id = ? and s.workspace_id = ? and s.archived_at is null", publicId,
                CurrentWorkspace.id()).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("This segment is not in this workspace."));
    }

    private List<SegmentRow> rows(String where, Object... args) {
        return jdbc.query("select s.* from segments s where " + where, (rs, i) -> new SegmentRow(rs.getLong("id"),
                rs.getObject("public_id", UUID.class), rs.getString("name"), rs.getString("description"),
                rs.getInt("current_version"), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant()), args);
    }

    private static SegmentDefinition require(SegmentDefinition d) {
        if (d == null) {
            throw BadRequestException.validation("definition", "is required");
        }
        return d.normalized();
    }

    private static Map<String, Object> details(String name, int version, long matched) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("segment", name);
        d.put("version", version);
        d.put("matched", matched);
        return d;
    }

    /** a***@domain (first character kept). */
    static String mask(String email) {
        int at = email.indexOf('@');
        if (at <= 0) {
            return "***";
        }
        return email.charAt(0) + "***" + email.substring(at);
    }

    private static String name(String raw) {
        String n = text("name", raw, NAME_MAX);
        if (n == null) {
            throw BadRequestException.validation("name", "is required");
        }
        return n;
    }

    static String text(String field, String value, int max) {
        String v = value == null ? "" : value.strip().replaceAll("\\s+", " ");
        if (v.length() > max) {
            throw BadRequestException.validation(field, "is longer than " + max + " characters");
        }
        return v.isEmpty() ? null : v;
    }

    private static ConflictException duplicate(String name) {
        return new ConflictException("There is already a segment called \"" + name + "\" in this workspace.");
    }

    private static String cut(String v) {
        return v == null ? null : v.length() <= 254 ? v : v.substring(0, 254);
    }
}
