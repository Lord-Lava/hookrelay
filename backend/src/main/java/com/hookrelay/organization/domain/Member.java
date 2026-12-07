package com.hookrelay.organization.domain;

import com.hookrelay.console.Role;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A member as the member list shows them: the membership with the user's stored email and display
 * name, both null for a deleted (anonymised) user.
 *
 * @param userId the member
 * @param email the user's email, or null
 * @param displayName the user's display name, or null
 * @param role the member's role
 * @param joinedAt when the membership was created
 */
public record Member(UUID userId, String email, String displayName, Role role, Instant joinedAt) {

  public Member {
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(role, "role");
    Objects.requireNonNull(joinedAt, "joinedAt");
  }
}
