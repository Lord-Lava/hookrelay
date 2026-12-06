package com.hookrelay.organization.domain;

import com.hookrelay.console.Role;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A user's membership of an organization ({@code organization_memberships}, step A.3 of {@code
 * docs/AUTH_PLAN.md}): the only source of a user's authority in it.
 *
 * @param organizationId the organization
 * @param userId the member
 * @param role the member's role
 * @param joinedAt when the membership was created
 */
public record Membership(UUID organizationId, UUID userId, Role role, Instant joinedAt) {

  public Membership {
    Objects.requireNonNull(organizationId, "organizationId");
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(role, "role");
    Objects.requireNonNull(joinedAt, "joinedAt");
  }
}
