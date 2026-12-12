package ca.nordencapital.masterdb.auth.login;

import ca.nordencapital.masterdb.auth.login.AuthController.UserSummary;
import ca.nordencapital.masterdb.auth.login.AuthController.WorkspaceItem;
import ca.nordencapital.masterdb.auth.permission.Permission;
import ca.nordencapital.masterdb.auth.permission.PermissionService;
import ca.nordencapital.masterdb.auth.preferences.PreferencesService;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.auth.user.User;
import ca.nordencapital.masterdb.workspace.WorkspaceRef;
import ca.nordencapital.masterdb.workspace.WorkspaceService;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Builds the user summary the login and /me answers carry, with the effective
 * permissions, the workspaces and the user's own look (Settings > General).
 */
@Component
public class UserSummaries {

    private final PermissionService permissions;
    private final WorkspaceService workspaces;
    private final PreferencesService preferences;

    public UserSummaries(PermissionService permissions, WorkspaceService workspaces, PreferencesService preferences) {
        this.permissions = permissions;
        this.workspaces = workspaces;
        this.preferences = preferences;
    }

    /** Right after sign-in: the session started in {@link WorkspaceService#initialFor}. */
    public UserSummary of(User user) {
        return new UserSummary(user.getPublicId(), user.getEmail(), user.getFullName(), user.isOwner(),
                permissions.effective(user).stream().map(Permission::toString).toList(),
                item(workspaces.initialFor(user.getId(), user.isOwner())),
                items(workspaces.allowed(user.getId(), user.isOwner())), preferences.of(user.getId()));
    }

    public UserSummary of(AuthPrincipal principal) {
        return new UserSummary(principal.userPublicId(), principal.email(), principal.fullName(), principal.owner(),
                principal.permissions().stream().map(Permission::toString).toList(), item(principal.workspace()),
                items(workspaces.allowed(principal.userId(), principal.owner())), preferences.of(principal.userId()));
    }

    private static WorkspaceItem item(WorkspaceRef w) {
        return w == null ? null : new WorkspaceItem(w.publicId(), w.name());
    }

    private static List<WorkspaceItem> items(List<WorkspaceRef> all) {
        return all.stream().map(UserSummaries::item).toList();
    }
}
