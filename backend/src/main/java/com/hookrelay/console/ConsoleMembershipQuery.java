package com.hookrelay.console;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The caller's memberships for {@code GET /v1/console/me} ({@code docs/AUTH_PLAN.md} step A.3, F).
 * An interface in this leaf package so that {@code auth} does not depend on {@code organization},
 * which implements it (Section 5.11).
 */
public interface ConsoleMembershipQuery {

  /**
   * The most memberships listed. The membership limit per user cannot be larger ({@link
   * ConsoleProperties.Memberships#MAX_PER_USER} is this value), so the list is always complete.
   */
  int MAX_LISTED = 100;

  /**
   * The user's memberships of active organizations, ordered by organization name (then ID), at most
   * {@link #MAX_LISTED}; a deactivated organization is not listed.
   */
  List<MembershipSummary> activeMembershipsOf(UUID userId);

  /**
   * One membership of the caller.
   *
   * @param organizationId the organization
   * @param organizationName its name
   * @param role the caller's role in it
   */
  record MembershipSummary(UUID organizationId, String organizationName, Role role) {

    public MembershipSummary {
      Objects.requireNonNull(organizationId, "organizationId");
      Objects.requireNonNull(organizationName, "organizationName");
      Objects.requireNonNull(role, "role");
    }
  }
}
