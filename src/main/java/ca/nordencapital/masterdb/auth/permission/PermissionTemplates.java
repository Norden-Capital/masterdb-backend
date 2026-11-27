package ca.nordencapital.masterdb.auth.permission;

import java.util.List;
import java.util.SortedSet;

/**
 * There are two roles: the Owner (everything) and Admins (every other user),
 * for whom the Owner ticks module by module what they may do. The editor has
 * one shortcut: "Full access" ticks everything that can be granted (never the
 * Owner-only activity log and backups). It fills the checkboxes, nothing more:
 * a user's grants are always the saved rows, never a link to a template.
 * (The Viewer / Operator / Admin presets were removed in V24.)
 */
public final class PermissionTemplates {

    public static final String FULL_ACCESS = "FULL_ACCESS";

    public record Template(String key, String label, String description, SortedSet<Permission> permissions) {
    }

    private PermissionTemplates() {
    }

    public static List<Template> all() {
        return List.of(new Template(FULL_ACCESS, "Full access", "Ticks every module and action. The activity log "
                + "and backups stay with the Owner; workspaces are given separately.", Permission.grantableAll()));
    }
}
