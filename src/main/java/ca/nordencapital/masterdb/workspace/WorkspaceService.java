package ca.nordencapital.masterdb.workspace;

import ca.nordencapital.masterdb.activity.ActivityAction;
import ca.nordencapital.masterdb.activity.ActivityLog;
import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.auth.permission.ForbiddenException;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.web.error.ApiException;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import ca.nordencapital.masterdb.web.error.ConflictException;
import ca.nordencapital.masterdb.web.error.ErrorCode;
import ca.nordencapital.masterdb.web.error.NotFoundException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Workspaces: one per business (Loans, Travel, Web services, …). Lists,
 * validation jobs and single checks belong to one; everything else is shared.
 * The Owner sees and manages all of them; an Admin uses only the ones the
 * Owner gave them. Schema: V24__workspaces.sql.
 */
@Service
public class WorkspaceService {

    public static final int NAME_MAX = 80;

    private final JdbcTemplate jdbc;
    private final ActivityLog activity;
    private final Clock clock;

    public WorkspaceService(JdbcTemplate jdbc, ActivityLog activity, Clock clock) {
        this.jdbc = jdbc;
        this.activity = activity;
        this.clock = clock;
    }

    /** A workspace as the API shows it. Counts tell the Owner whether it can be deleted. */
    public record WorkspaceView(UUID publicId, String name, boolean current, long lists, long validationJobs,
            long singleChecks, long brands) {
    }

    private static final RowMapper<WorkspaceRef> REF = (rs, n) -> new WorkspaceRef(rs.getLong("id"),
            rs.getObject("public_id", UUID.class), rs.getString("name"));

    private static final String ORDER = " order by w.sort_order, w.id";

    // ---- who may use what ------------------------------------------------------------

    /** Every workspace the user may use, in display order: all for the Owner, the given ones for an Admin. */
    @Transactional(readOnly = true)
    public List<WorkspaceRef> allowed(long userId, boolean owner) {
        if (owner) {
            return jdbc.query("select w.* from workspaces w" + ORDER, REF);
        }
        return jdbc.query("select w.* from workspaces w join user_workspaces uw on uw.workspace_id = w.id "
                + "where uw.user_id = ?" + ORDER, REF, userId);
    }

    /**
     * The workspace a new sign-in starts in: the one used last if the user may
     * still use it, else the first one they may use, else none.
     */
    @Transactional(readOnly = true)
    public WorkspaceRef initialFor(long userId, boolean owner) {
        List<WorkspaceRef> allowed = allowed(userId, owner);
        if (allowed.isEmpty()) {
            return null;
        }
        List<Long> found = jdbc.query("select last_workspace_id from users where id = ?",
                (rs, n) -> (Long) rs.getObject(1), userId);
        Long last = found.isEmpty() ? null : found.getFirst();
        return allowed.stream().filter(w -> last != null && w.id() == last).findFirst().orElse(allowed.getFirst());
    }

    /** The workspaces the caller may use, with the current one marked. */
    @Transactional(readOnly = true)
    public List<WorkspaceView> visible(AuthPrincipal caller) {
        Long current = caller.workspace() == null ? null : caller.workspace().id();
        return allowed(caller.userId(), caller.owner()).stream().map(w -> view(w, current)).toList();
    }

    /**
     * Switches the caller's sign-in to another workspace (and remembers it for
     * the next sign-in). 403 if the caller may not use it; 404 if it doesn't exist.
     */
    @Transactional
    public WorkspaceView choose(AuthPrincipal caller, UUID workspacePublicId) {
        WorkspaceRef w = find(workspacePublicId);
        if (!caller.canUseWorkspace(w.id())) {
            throw new ForbiddenException("You do not have access to this workspace.");
        }
        jdbc.update("update user_sessions set workspace_id = ? where id = ?", w.id(), caller.sessionId());
        jdbc.update("update users set last_workspace_id = ? where id = ?", w.id(), caller.userId());
        Long before = caller.workspace() == null ? null : caller.workspace().id();
        if (before == null || before != w.id()) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("workspace", w.publicId().toString());
            if (caller.workspace() != null) {
                d.put("from", caller.workspace().name());
            }
            activity.record(ActivityAction.WORKSPACE_SWITCHED, Party.of(caller), Party.label(w.name()), d, w);
        }
        return view(w, w.id());
    }

    // ---- the Owner manages them ------------------------------------------------------

    @Transactional
    public WorkspaceView create(AuthPrincipal caller, String rawName) {
        String name = name(rawName);
        unique(name, null);
        Integer order = jdbc.queryForObject("select coalesce(max(sort_order), 0) + 1 from workspaces", Integer.class);
        UUID publicId = jdbc.queryForObject("insert into workspaces (name, sort_order) values (?, ?) returning public_id",
                UUID.class, name, order);
        WorkspaceRef w = find(publicId);
        activity.record(ActivityAction.WORKSPACE_CREATED, Party.of(caller), Party.label(name),
                Map.of("workspace", publicId.toString()));
        return view(w, caller.workspace() == null ? null : caller.workspace().id());
    }

    @Transactional
    public WorkspaceView rename(AuthPrincipal caller, UUID publicId, String rawName) {
        WorkspaceRef w = find(publicId);
        String name = name(rawName);
        unique(name, w.id());
        if (!name.equals(w.name())) {
            jdbc.update("update workspaces set name = ?, updated_at = ? where id = ?", name,
                    Timestamp.from(clock.instant()), w.id());
            activity.record(ActivityAction.WORKSPACE_RENAMED, Party.of(caller), Party.label(name),
                    Map.of("workspace", publicId.toString(), "name", w.name() + " → " + name));
        }
        return view(find(publicId), caller.workspace() == null ? null : caller.workspace().id());
    }

    /** Refused while the workspace holds data (lists, jobs, checks, brands), and for the last workspace. */
    @Transactional
    public void delete(AuthPrincipal caller, UUID publicId) {
        WorkspaceRef w = find(publicId);
        WorkspaceView v = view(w, null);
        if (v.lists() + v.validationJobs() + v.singleChecks() + v.brands() > 0) {
            throw new InUseException(w.name(), v);
        }
        Integer total = jdbc.queryForObject("select count(*) from workspaces", Integer.class);
        if (total != null && total <= 1) {
            throw new ConflictException("MasterDB needs at least one workspace.");
        }
        jdbc.update("delete from workspaces where id = ?", w.id());
        activity.record(ActivityAction.WORKSPACE_DELETED, Party.of(caller), Party.label(w.name()),
                Map.of("workspace", publicId.toString()));
    }

    /** 409 {@code WORKSPACE_IN_USE}: the workspace still holds data. */
    public static class InUseException extends ApiException {
        InUseException(String name, WorkspaceView v) {
            super(HttpStatus.CONFLICT, ErrorCode.WORKSPACE_IN_USE, "\"" + name + "\" still has " + v.lists()
                    + " lists, " + v.validationJobs() + " validation jobs and " + v.singleChecks()
                    + " single checks and " + v.brands() + " brands. Only an empty workspace can be deleted.", null);
        }
    }

    // ---- which workspaces an Admin gets ------------------------------------------------

    /** The workspaces a user may use (every one for the Owner). 404 for an unknown user. */
    @Transactional(readOnly = true)
    public List<WorkspaceRef> ofUser(UUID userPublicId) {
        UserRow u = user(userPublicId);
        return allowed(u.id(), u.owner());
    }

    /**
     * Replaces the workspaces an Admin may use. The Owner always has all of
     * them (400). The Admin's sign-ins working in a workspace taken away lose
     * it on their next request (they must choose again).
     */
    @Transactional
    public List<WorkspaceRef> replaceForUser(AuthPrincipal caller, UUID userPublicId, List<UUID> workspaceIds) {
        UserRow u = user(userPublicId);
        if (u.owner()) {
            throw BadRequestException.validation("workspaceIds", "the Owner always has every workspace");
        }
        Set<Long> ids = new LinkedHashSet<>();
        List<String> names = new ArrayList<>();
        for (UUID id : workspaceIds == null ? List.<UUID>of() : workspaceIds) {
            WorkspaceRef w = jdbc.query("select * from workspaces where public_id = ?", REF, id).stream().findFirst()
                    .orElseThrow(() -> BadRequestException.validation("workspaceIds", "unknown workspace " + id));
            if (ids.add(w.id())) {
                names.add(w.name());
            }
        }
        List<String> before = allowed(u.id(), false).stream().map(WorkspaceRef::name).toList();
        jdbc.update("delete from user_workspaces where user_id = ?", u.id());
        Timestamp now = Timestamp.from(clock.instant());
        for (Long id : ids) {
            jdbc.update("insert into user_workspaces (user_id, workspace_id, granted_at, granted_by) values (?,?,?,?)",
                    u.id(), id, now, caller.userId());
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("before", String.join(", ", before));
        d.put("after", String.join(", ", allowed(u.id(), false).stream().map(WorkspaceRef::name).toList()));
        activity.record(ActivityAction.USER_WORKSPACES_CHANGED, Party.of(caller), new Party(u.publicId(), u.email()),
                d);
        return allowed(u.id(), false);
    }

    // ---- helpers -------------------------------------------------------------------

    public WorkspaceRef find(UUID publicId) {
        return jdbc.query("select * from workspaces where public_id = ?", REF, publicId).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("This workspace is not in MasterDB."));
    }

    private WorkspaceView view(WorkspaceRef w, Long current) {
        return jdbc.queryForObject("select (select count(*) from lists where workspace_id = ?), "
                        + "(select count(*) from validation_jobs where workspace_id = ?), "
                        + "(select count(*) from validation_checks where workspace_id = ?), "
                        + "(select count(*) from brands where workspace_id = ?)",
                (rs, n) -> new WorkspaceView(w.publicId(), w.name(), current != null && current == w.id(),
                        rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)), w.id(), w.id(), w.id(), w.id());
    }

    private static String name(String raw) {
        String v = raw == null ? "" : raw.strip().replaceAll("\\s+", " ");
        if (v.isEmpty()) {
            throw BadRequestException.validation("name", "is required");
        }
        if (v.length() > NAME_MAX) {
            throw BadRequestException.validation("name", "is longer than " + NAME_MAX + " characters");
        }
        return v;
    }

    private void unique(String name, Long except) {
        Integer clash = jdbc.queryForObject("select count(*) from workspaces where lower(btrim(name)) = ? and id <> ?",
                Integer.class, name.toLowerCase(Locale.ROOT), except == null ? -1L : except);
        if (clash != null && clash > 0) {
            throw BadRequestException.validation("name", "another workspace already has this name");
        }
    }

    private record UserRow(long id, UUID publicId, String email, boolean owner) {
    }

    private UserRow user(UUID publicId) {
        return jdbc.query("select id, public_id, email, is_owner from users where public_id = ?",
                (rs, n) -> new UserRow(rs.getLong(1), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getBoolean(4)), publicId).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("This user is not in MasterDB."));
    }
}
