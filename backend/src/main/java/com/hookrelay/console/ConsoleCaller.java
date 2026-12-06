package com.hookrelay.console;

import java.util.Objects;
import java.util.UUID;

/**
 * The authenticated dashboard user of one console request (step A.2 of {@code docs/AUTH_PLAN.md}),
 * and, once the permission interceptor has authorized the route's selector (step A.3), the
 * organization, the project and the role of the membership the request acts through.
 *
 * <p>{@code ConsoleUserInterceptor} sets a caller without access after every user check passed;
 * {@code ConsolePermissionInterceptor} replaces it with {@link #withAccess} after the membership
 * lookup and the permission check both passed. Later statements bind {@link #organizationId()} and
 * {@link #projectId()}, the IDs the lookup returned, never a value read from the request.
 *
 * @param userId the HookRelay user ({@code users.id})
 * @param subject the Keycloak subject ({@code sub}) the user is provisioned from
 * @param emailVerified the user's stored, authoritative verification flag (not the token's claim)
 * @param organizationId the authorized organization, or null for a route without a selector
 * @param projectId the authorized project of a project route, or null
 * @param role the caller's role in {@code organizationId}, or null without an organization
 * @param permission the permission the route's {@code @ConsolePermission} required, re-checked by
 *     {@link ConsoleMutationGuard} inside the mutation's transaction; null without an organization
 */
public record ConsoleCaller(
    UUID userId,
    String subject,
    boolean emailVerified,
    UUID organizationId,
    UUID projectId,
    Role role,
    Permission permission) {

  public ConsoleCaller {
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(subject, "subject");
    boolean organizationAccess = organizationId != null;
    if ((role != null) != organizationAccess || (permission != null) != organizationAccess) {
      throw new IllegalArgumentException(
          "An organization, its role and the route's permission are set together");
    }
    if (projectId != null && !organizationAccess) {
      throw new IllegalArgumentException("A project is authorized only within its organization");
    }
  }

  /** A caller whose user checks passed and whose route has not been authorized yet. */
  public ConsoleCaller(UUID userId, String subject, boolean emailVerified) {
    this(userId, subject, emailVerified, null, null, null, null);
  }

  /**
   * This caller with the access the permission interceptor granted.
   *
   * @param organizationId the organization the membership lookup returned
   * @param projectId the project the lookup returned, or null for an organization route
   * @param role the caller's role in it
   * @param permission the permission the route required and the role holds
   */
  public ConsoleCaller withAccess(
      UUID organizationId, UUID projectId, Role role, Permission permission) {
    Objects.requireNonNull(organizationId, "organizationId");
    return new ConsoleCaller(
        userId, subject, emailVerified, organizationId, projectId, role, permission);
  }
}
