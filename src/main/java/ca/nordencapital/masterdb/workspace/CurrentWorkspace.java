package ca.nordencapital.masterdb.workspace;

import ca.nordencapital.masterdb.auth.permission.ForbiddenException;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.web.error.ApiException;
import ca.nordencapital.masterdb.web.error.ErrorCode;
import ca.nordencapital.masterdb.web.error.NotFoundException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * The workspace the current request works in: the one stored on the caller's
 * sign-in session, already re-checked against what the user may use when the
 * session was loaded ({@code SessionService.authenticate}). Only for request
 * threads; background work (imports, job runners) uses the row's own
 * workspace and never calls this.
 */
public final class CurrentWorkspace {

    private CurrentWorkspace() {
    }

    /** 403 {@code WORKSPACE_REQUIRED}: no workspace chosen, or the chosen one was taken away. */
    public static class RequiredException extends ApiException {
        public RequiredException() {
            super(HttpStatus.FORBIDDEN, ErrorCode.WORKSPACE_REQUIRED,
                    "Choose a workspace first (or ask the Owner to give you one).", null);
        }
    }

    /** The caller's current workspace; 403 {@code WORKSPACE_REQUIRED} when there is none. */
    public static WorkspaceRef get() {
        AuthPrincipal p = principal();
        if (p == null || p.workspace() == null) {
            throw new RequiredException();
        }
        return p.workspace();
    }

    public static long id() {
        return get().id();
    }

    /**
     * For a row read by its public id (a list, a job, a check): fine when it is in
     * the current workspace; 404 when it is in another workspace the caller may
     * use (switch to it); 403 when the caller may not use that workspace at all.
     */
    public static void check(long rowWorkspaceId, String notFoundMessage) {
        AuthPrincipal p = principal();
        long current = get().id();
        if (rowWorkspaceId == current) {
            return;
        }
        if (p.canUseWorkspace(rowWorkspaceId)) {
            throw new NotFoundException(notFoundMessage + " It is in another workspace: switch to it to open it.");
        }
        throw new ForbiddenException("You do not have access to this workspace.");
    }

    private static AuthPrincipal principal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof AuthPrincipal p ? p : null;
    }

    /** The current workspace if the request has one (activity log), else null. */
    public static WorkspaceRef orNull() {
        AuthPrincipal p = principal();
        return p == null ? null : p.workspace();
    }
}
