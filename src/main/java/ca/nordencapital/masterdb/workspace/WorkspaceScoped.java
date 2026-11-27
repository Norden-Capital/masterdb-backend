package ca.nordencapital.masterdb.workspace;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * On a controller (or method) whose data belongs to one workspace: the
 * sign-in must be working in a workspace the user may use, otherwise 403
 * {@code WORKSPACE_REQUIRED}. Checked by the permission interceptor before the
 * method runs; the services then read and write only that workspace's rows
 * ({@link CurrentWorkspace}).
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface WorkspaceScoped {
}
