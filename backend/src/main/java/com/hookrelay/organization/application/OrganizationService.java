package com.hookrelay.organization.application;

import com.hookrelay.auth.console.ConsoleActionLimiter;
import com.hookrelay.auth.console.ConsoleRateLimitedException;
import com.hookrelay.auth.user.ConsoleUserInactiveException;
import com.hookrelay.console.ConsoleAction;
import com.hookrelay.console.ConsoleMembershipQuery;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.console.Role;
import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditTargetType;
import com.hookrelay.organization.domain.MemberOrganization;
import com.hookrelay.organization.domain.Organization;
import com.hookrelay.organization.repository.MembershipRepository;
import com.hookrelay.organization.repository.OrganizationRepository;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;

/**
 * Organizations of the console ({@code docs/AUTH_PLAN.md} step A.3, H.1; ADR-030): create, list for
 * the caller, read and rename. Every mutation runs in one transaction that takes its locks in the
 * order of ADR-030 and writes exactly one audit row ({@link OrganizationAuditService}).
 */
public class OrganizationService {

  private final OrganizationRepository organizations;
  private final MembershipRepository memberships;
  private final OrganizationMutationGuard guard;
  private final OrganizationAuditService audit;
  private final ConsoleProperties properties;
  private final ConsoleActionLimiter actionLimiter;

  public OrganizationService(
      OrganizationRepository organizations,
      MembershipRepository memberships,
      OrganizationMutationGuard guard,
      OrganizationAuditService audit,
      ConsoleProperties properties,
      ConsoleActionLimiter actionLimiter) {
    this.organizations = organizations;
    this.memberships = memberships;
    this.guard = guard;
    this.audit = audit;
    this.properties = properties;
    this.actionLimiter = actionLimiter;
  }

  /**
   * Creates an organization owned by {@code userId} (H.1). One transaction: the user's {@code
   * organization-create} quota is charged first (step A.8, charge-on-success: a creation that fails
   * rolls the charge back), then the user's row is locked {@code FOR NO KEY UPDATE} (lock order
   * step 1), which serializes one user's concurrent creations, then the limits are counted, then
   * the organization, the owner membership and the {@code ORGANIZATION_CREATED} audit row are
   * inserted. The audit details are empty: an organization name can be personal data.
   *
   * @param name the validated name (trimmed, 1 to 120 characters, no control characters)
   * @throws ConsoleRateLimitedException when the user's creation quota is used
   * @throws OrganizationLimitReachedException when the user owns the most active organizations
   * @throws MembershipLimitReachedException when the user holds the most memberships
   * @throws ConsoleUserInactiveException when the user is no longer active
   */
  @Transactional
  public MemberOrganization create(UUID userId, String name) {
    Objects.requireNonNull(name, "name");
    actionLimiter.acquire(ConsoleAction.ORGANIZATION_CREATE, userId);
    if (!organizations.lockActiveUser(userId)) {
      throw new ConsoleUserInactiveException();
    }
    if (memberships.countOwnedActive(userId) >= properties.organizations().maxOwnedPerUser()) {
      throw new OrganizationLimitReachedException();
    }
    if (memberships.countActive(userId) >= properties.memberships().maxPerUser()) {
      throw new MembershipLimitReachedException();
    }
    Organization organization = organizations.insert(UUID.randomUUID(), name, userId);
    memberships.insert(organization.id(), userId, Role.OWNER, userId);
    audit.record(
        organization.id(),
        null,
        AuditAction.ORGANIZATION_CREATED,
        AuditTargetType.ORGANIZATION,
        organization.id(),
        Map.of());
    return new MemberOrganization(organization, Role.OWNER);
  }

  /** The user's active organizations with the user's role, by name, at most 100. */
  public List<MemberOrganization> listFor(UUID userId) {
    return organizations.activeOrganizationsOf(userId, ConsoleMembershipQuery.MAX_LISTED);
  }

  /**
   * The authorized organization.
   *
   * @param role the caller's role, as the permission interceptor found it
   * @throws OrganizationNotFoundException when it was deactivated meanwhile
   */
  public MemberOrganization get(UUID organizationId, Role role) {
    return organizations
        .findActive(organizationId)
        .map(organization -> new MemberOrganization(organization, role))
        .orElseThrow(OrganizationNotFoundException::new);
  }

  /**
   * Renames the authorized organization. One transaction: the organization lock and the caller's
   * re-checked {@code ORG_UPDATE} first ({@link OrganizationMutationGuard}), then the update and
   * one {@code ORGANIZATION_RENAMED} audit row (details empty: a name can be personal data). The
   * same name again is answered without a write or an audit row.
   *
   * @param name the validated name
   * @throws OrganizationNotFoundException when the organization was deactivated, or the caller
   *     removed, after the permission check
   * @throws InsufficientRoleException when the caller's role was lowered meanwhile
   */
  @Transactional
  public MemberOrganization rename(UUID organizationId, String name) {
    Objects.requireNonNull(name, "name");
    Role role = guard.lockForCaller(organizationId);
    Organization current =
        organizations.findActive(organizationId).orElseThrow(OrganizationNotFoundException::new);
    if (current.name().equals(name)) {
      return new MemberOrganization(current, role);
    }
    Organization renamed =
        organizations.rename(organizationId, name).orElseThrow(OrganizationNotFoundException::new);
    audit.record(
        organizationId,
        null,
        AuditAction.ORGANIZATION_RENAMED,
        AuditTargetType.ORGANIZATION,
        organizationId,
        Map.of());
    return new MemberOrganization(renamed, role);
  }
}
