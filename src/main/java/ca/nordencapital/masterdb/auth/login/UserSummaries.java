package ca.nordencapital.masterdb.auth.login;

import ca.nordencapital.masterdb.auth.login.AuthController.UserSummary;
import ca.nordencapital.masterdb.auth.login.AuthController.WorkspaceItem;
import ca.nordencapital.masterdb.auth.permission.Permission;
import ca.nordencapital.masterdb.auth.permission.PermissionService;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.auth.user.User;
import ca.nordencapital.masterdb.workspace.WorkspaceRef;
import ca.nordencapital.masterdb.workspace.WorkspaceService;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Builds the user summary the login and /me answers carry, with the effective
 * permissions and the workspaces.
 */
@Component
public class UserSummaries {

    private final PermissionService permissions;
    private final WorkspaceService workspaces;

    public UserSummaries(PermissionService permissions, WorkspaceService workspaces) {
        this.permissions = permissions;
        this.workspaces = workspaces;
    }

    /** Right after sign-in: the session started in {@link WorkspaceService#initialFor}. */
    public UserSummary of(User user) {
        return new UserSummary(user.getPublicId(), user.getEmail(), user.getFullName(), user.isOwner(),
                permissions.effective(user).stream().map(Permission::toString).toList(),
                item(workspaces.initialFor(user.getId(), user.isOwner())),
                items(workspaces.allowed(user.getId(), user.isOwner())));
    }

    public UserSummary of(AuthPrincipal principal) {
        return new UserSummary(principal.userPublicId(), principal.email(), principal.fullName(), principal.owner(),
                principal.permissions().stream().map(Permission::toString).toList(), item(principal.workspace()),
                items(workspaces.allowed(principal.userId(), principal.owner())));
    }

    private static WorkspaceItem item(WorkspaceRef w) {
        return w == null ? null : new WorkspaceItem(w.publicId(), w.name());
    }

    private static List<WorkspaceItem> items(List<WorkspaceRef> all) {
        return all.stream().map(UserSummaries::item).toList();
    }
}
