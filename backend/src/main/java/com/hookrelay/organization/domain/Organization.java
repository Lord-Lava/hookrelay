package com.hookrelay.organization.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * An active organization ({@code organizations}, step A.3 of {@code docs/AUTH_PLAN.md}).
 *
 * @param id the organization ID
 * @param name its name, 1 to 120 characters
 * @param createdAt when it was created
 */
public record Organization(UUID id, String name, Instant createdAt) {

  /** Longest organization name, in characters. */
  public static final int MAX_NAME_LENGTH = 120;

  public Organization {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(createdAt, "createdAt");
  }
}
