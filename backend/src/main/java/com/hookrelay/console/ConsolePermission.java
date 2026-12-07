package com.hookrelay.console;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The permission a console handler requires and the selector it is checked on ({@code
 * docs/AUTH_PLAN.md} Sections 5.6 and 6.3, step A.3; ADR-030). Every handler method mapped under
 * {@code /v1/console} carries it, or start-up fails ({@code ConsolePermissionCoverageValidator}:
 * default deny); {@code ConsolePermissionInterceptor} enforces it on every request.
 *
 * <ul>
 *   <li>{@link Scope#ORGANIZATION}: the path variable {@code organizationId} is a selector. It is
 *       honoured only through a membership of the token's user in that organization, which must be
 *       active; its role must hold {@link #value()}. No membership is 404, a role without the
 *       permission 403.
 *   <li>{@link Scope#PROJECT}: the same for the path variable {@code projectId}, through the
 *       project's organization; the request's {@code TenantContext} is then that project.
 *   <li>{@link Scope#AUTHENTICATED}: only the console user's checks apply (an active user and,
 *       unless the handler allows it, a verified email); {@link #value()} is ignored. Used by
 *       routes that act on the caller's own account or memberships, never on a path selector.
 * </ul>
 *
 * <p>One annotation with a default permission was chosen over two annotations (the plan's
 * implementer's choice): {@link #value()} defaults to {@link Permission#ORG_READ}, which every role
 * holds, so it means "any member" for an organization route and is ignored for {@link
 * Scope#AUTHENTICATED}. Organization and project routes should name their permission explicitly.
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface ConsolePermission {

  /** The permission the member's role must hold; ignored for {@link Scope#AUTHENTICATED}. */
  Permission value() default Permission.ORG_READ;

  /** What the permission is checked on. */
  Scope scope();

  /** The selector a console route's permission is checked on. */
  enum Scope {
    /** The path variable {@code organizationId}. */
    ORGANIZATION,
    /** The path variable {@code projectId}. */
    PROJECT,
    /** No selector: the authenticated console user only. */
    AUTHENTICATED
  }
}
