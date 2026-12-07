package com.hookrelay.project.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A project of an organization ({@code projects}; {@code docs/AUTH_PLAN.md} step A.5): the tenant
 * of the machine API (ADR-005). Its name is unique within the organization per environment.
 *
 * @param id the project ID
 * @param organizationId its organization
 * @param name its name, 1 to 120 characters
 * @param environment its environment
 * @param createdAt when it was created
 */
public record Project(
    UUID id, UUID organizationId, String name, Environment environment, Instant createdAt) {

  /** Longest project name, in characters ({@code projects.name VARCHAR(120)}). */
  public static final int MAX_NAME_LENGTH = 120;

  public Project {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(organizationId, "organizationId");
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(createdAt, "createdAt");
  }
}
