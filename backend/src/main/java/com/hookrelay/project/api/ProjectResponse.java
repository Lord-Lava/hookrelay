package com.hookrelay.project.api;

import com.hookrelay.project.domain.Project;
import java.time.Instant;
import java.util.UUID;

/**
 * A project ({@code docs/openapi.yaml} schema {@code Project}).
 *
 * @param id the project ID, the selector of the project's console routes
 * @param organizationId its organization
 * @param name its name
 * @param environment {@code development}, {@code staging} or {@code production}
 * @param createdAt when it was created
 */
public record ProjectResponse(
    UUID id, UUID organizationId, String name, String environment, Instant createdAt) {

  static ProjectResponse of(Project project) {
    return new ProjectResponse(
        project.id(),
        project.organizationId(),
        project.name(),
        project.environment().databaseValue(),
        project.createdAt());
  }
}
