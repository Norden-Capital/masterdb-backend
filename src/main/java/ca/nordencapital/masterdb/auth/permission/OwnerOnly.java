package ca.nordencapital.masterdb.auth.permission;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Administration: only the Owner may call this (controller method or class),
 * whatever anyone else has been granted. Everyone else gets 403
 * {@code FORBIDDEN}. Checked by {@link PermissionInterceptor} before the method runs.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface OwnerOnly {
}
