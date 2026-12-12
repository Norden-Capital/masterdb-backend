package ca.nordencapital.masterdb.auth.permission;

import java.util.EnumSet;
import java.util.Set;

import static ca.nordencapital.masterdb.auth.permission.Action.CREATE;
import static ca.nordencapital.masterdb.auth.permission.Action.DELETE;
import static ca.nordencapital.masterdb.auth.permission.Action.EDIT;
import static ca.nordencapital.masterdb.auth.permission.Action.EXPORT;
import static ca.nordencapital.masterdb.auth.permission.Action.IMPORT;
import static ca.nordencapital.masterdb.auth.permission.Action.RUN;
import static ca.nordencapital.masterdb.auth.permission.Action.VIEW;

/**
 * The parts of MasterDB a permission is about, each with the actions that make
 * sense for it. Stored by name (V4__user_permissions.sql checks the names):
 * add new ones, never rename.
 *
 * <p>Some modules are Administration: only the Owner may use them and they can
 * never be granted ({@link #grantable()} false). They stay in the enum so old
 * grant rows still read, but such rows give nothing (V23).
 */
public enum Module {
    DASHBOARD("Dashboard", EnumSet.of(VIEW)),
    /**
     * Contacts of the current workspace: add by hand, edit and link to a brand (EDIT), merge (DELETE) (V26); import a
     * file and review its held rows (IMPORT, V34).
     */
    CONTACTS("Contacts", EnumSet.of(VIEW, CREATE, EDIT, DELETE, EXPORT, IMPORT)),
    VALIDATION("Validation", EnumSet.of(VIEW, RUN, EXPORT, DELETE)),
    /** VPS servers: add, connect over SSH, health, domain link (V12; replaced the unused VALIDATION_SERVERS). */
    SERVERS("Servers", EnumSet.of(VIEW, CREATE, EDIT, DELETE, RUN)),
    /** Mail server on a VPS: install (CREATE, EDIT = re-run), services, logs, queue (V12). */
    MTA("MTA", EnumSet.of(VIEW, CREATE, EDIT, DELETE, RUN)),
    /** Saved filters on contacts: see and preview (VIEW), add (CREATE), edit = a new version (EDIT), archive (DELETE). */
    SEGMENTS("Segments", EnumSet.of(VIEW, CREATE, EDIT, DELETE, EXPORT)),
    /** Retired in V27 (never used; replaced by {@link #DO_NOT_EMAIL}): not grantable, kept so old names still read. */
    SUPPRESSION("Suppression", EnumSet.of(VIEW, CREATE, EDIT, DELETE, EXPORT), false),
    USERS("Users", EnumSet.of(VIEW, CREATE, EDIT, DELETE)),
    /** Administration: Owner only, not grantable (V23). */
    ACTIVITY_LOG("Activity log", EnumSet.of(VIEW, EXPORT), false),
    /** Administration: Owner only, not grantable (V23). */
    BACKUPS("Backups", EnumSet.of(VIEW, RUN, DELETE), false),
    SETTINGS("Settings", EnumSet.of(VIEW, EDIT)),
    /** Namecheap account, domains, DNS records and DNS health (V8). */
    DNS("DNS management", EnumSet.of(VIEW, CREATE, EDIT, DELETE, RUN)),
    /** Lists: upload (CREATE), edit details, delete, export members, validate a list (RUN, with VALIDATION:RUN) (V19). */
    LISTS("Lists", EnumSet.of(VIEW, CREATE, EDIT, DELETE, EXPORT, RUN)),
    /** Brands of the current workspace: add (CREATE), rename, edit, archive and restore (EDIT) (V25). */
    BRANDS("Brands", EnumSet.of(VIEW, CREATE, EDIT)),
    /** Consent wordings (CREATE = add a version) and opt-ins on a contact (CREATE = record one) (V27). */
    CONSENT("Consent", EnumSet.of(VIEW, CREATE)),
    /**
     * Do Not Email page: see (VIEW), block an address (CREATE), remove a business or brand block (DELETE),
     * export (EXPORT). Removing a global block is the Owner's alone (V27).
     */
    DO_NOT_EMAIL("Do Not Email", EnumSet.of(VIEW, CREATE, DELETE, EXPORT)),
    /**
     * Retired in V34 (held rows moved from Lists to Contacts → Import, now CONTACTS:IMPORT; its grants became that
     * permission): not grantable, kept so old names still read.
     */
    IMPORT_REVIEW("Import review", EnumSet.of(VIEW, EDIT), false),
    /** Tags of the current workspace: add (CREATE), rename and tag/untag contacts (EDIT), delete (DELETE) (V30). */
    TAGS("Tags", EnumSet.of(VIEW, CREATE, EDIT, DELETE)),
    /** Who may be in an audience, per business and brand: see (VIEW), change = a new version (EDIT) (V32). */
    SENDING_RULES("Sending rules", EnumSet.of(VIEW, EDIT)),
    /** Audience Builder: preview counts and past exports (VIEW), build and download a CSV (EXPORT) (V33). */
    AUDIENCES("Audience builder", EnumSet.of(VIEW, EXPORT));

    private final String label;
    private final Set<Action> actions;
    private final boolean grantable;

    Module(String label, Set<Action> actions) {
        this(label, actions, true);
    }

    Module(String label, Set<Action> actions, boolean grantable) {
        this.label = label;
        this.actions = actions;
        this.grantable = grantable;
    }

    /** False for Administration modules: Owner only, never in the catalogue, templates or grants. */
    public boolean grantable() {
        return grantable;
    }

    public String label() {
        return label;
    }

    public Set<Action> actions() {
        return EnumSet.copyOf(actions);
    }

    public boolean supports(Action action) {
        return actions.contains(action);
    }
}
