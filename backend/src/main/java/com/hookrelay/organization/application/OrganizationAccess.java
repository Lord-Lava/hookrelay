package com.hookrelay.organization.application;

import com.hookrelay.console.Role;
import java.util.Objects;
import java.util.UUID;

/**
 * What {@link ConsoleAccessService#authorizeOrganization} granted: the organization, as the
 * membership lookup returned it, and the caller's role there.
 *
 * @param organizationId the authorized organization
 * @param role the caller's role in it
 */
public record OrganizationAccess(UUID organizationId, Role role) {

  public OrganizationAccess {
    Objects.requireNonNull(organizationId, "organizationId");
    Objects.requireNonNull(role, "role");
  }
}
