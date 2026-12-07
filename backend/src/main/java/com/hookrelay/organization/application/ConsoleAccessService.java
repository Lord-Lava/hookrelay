package com.hookrelay.organization.application;

import com.hookrelay.console.Permission;
import com.hookrelay.console.Role;
import com.hookrelay.organization.repository.MembershipRepository;
import com.hookrelay.project.application.ProjectNotFoundException;
import java.util.UUID;

/**
 * Tenant derivation of the console ({@code docs/AUTH_PLAN.md} Section 5.6, decision D-A09; step
 * A.3). A path selector is honoured only through a membership of the token's user, found by one
 * tenant-scoped SQL statement in which deactivated organizations never match; later statements bind
 * the IDs this returns, never the path value. No row is 404 (no existence oracle: an unknown ID,
 * another organization's ID and a deactivated organization answer alike), a role without the
 * permission 403. Roles are read on every request and never cached.
 */
public class ConsoleAccessService {

  private final MembershipRepository memberships;

  public ConsoleAccessService(MembershipRepository memberships) {
    this.memberships = memberships;
  }

  /**
   * @throws OrganizationNotFoundException when the organization is unknown or deactivated, or the
   *     user is not a member
   * @throws InsufficientRoleException when the member's role lacks {@code permission}
   */
  public OrganizationAccess authorizeOrganization(
      UUID userId, UUID organizationId, Permission permission) {
    Role role =
        memberships
            .findActiveRole(organizationId, userId)
            .orElseThrow(OrganizationNotFoundException::new);
    if (!role.allows(permission)) {
      throw new InsufficientRoleException();
    }
    return new OrganizationAccess(organizationId, role);
  }

  /**
   * @throws ProjectNotFoundException when the project is unknown, its organization deactivated, or
   *     the user not a member of it
   * @throws InsufficientRoleException when the member's role lacks {@code permission}
   */
  public ProjectAccess authorizeProject(UUID userId, UUID projectId, Permission permission) {
    MembershipRepository.ProjectMembership access =
        memberships.findProjectAccess(projectId, userId).orElseThrow(ProjectNotFoundException::new);
    if (!access.role().allows(permission)) {
      throw new InsufficientRoleException();
    }
    return new ProjectAccess(access.organizationId(), access.projectId(), access.role());
  }
}
