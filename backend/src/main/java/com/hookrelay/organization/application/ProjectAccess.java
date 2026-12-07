package com.hookrelay.organization.application;

import com.hookrelay.console.Role;
import java.util.Objects;
import java.util.UUID;

/**
 * What {@link ConsoleAccessService#authorizeProject} granted: the project and its organization, as
 * the membership lookup returned them, and the caller's role in the organization.
 *
 * @param organizationId the project's organization
 * @param projectId the authorized project
 * @param role the caller's role in the organization
 */
public record ProjectAccess(UUID organizationId, UUID projectId, Role role) {

  public ProjectAccess {
    Objects.requireNonNull(organizationId, "organizationId");
    Objects.requireNonNull(projectId, "projectId");
    Objects.requireNonNull(role, "role");
  }
}
