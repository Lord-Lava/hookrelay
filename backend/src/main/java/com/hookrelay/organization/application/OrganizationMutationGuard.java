package com.hookrelay.organization.application;

import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsoleMutationGuard;
import com.hookrelay.console.Role;
import com.hookrelay.organization.repository.MembershipRepository;
import com.hookrelay.organization.repository.OrganizationRepository;
import com.hookrelay.project.application.ProjectNotFoundException;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The first lock of every console mutation ({@code docs/AUTH_PLAN.md} Section 5.6 "Re-check under
 * the lock", step A.3; ADR-030): the organization row, locked {@code FOR NO KEY UPDATE} only while
 * it is active, then the caller's membership and role re-read in the same transaction and the
 * route's permission applied again. A deactivation, a removal or a lowered role that committed
 * after the permission interceptor's check therefore turns the mutation into the interceptor's 404
 * or 403, with nothing changed.
 *
 * <p>The organization lock is step 3 of the lock order (ADR-030): after the acting user's row and
 * the invitation address lock, before membership and project rows. Holding it serializes every
 * console mutation of one organization, so the membership rules that follow read a stable state.
 */
public class OrganizationMutationGuard implements ConsoleMutationGuard {

  private final OrganizationRepository organizations;
  private final MembershipRepository memberships;

  public OrganizationMutationGuard(
      OrganizationRepository organizations, MembershipRepository memberships) {
    this.organizations = organizations;
    this.memberships = memberships;
  }

  @Override
  public void lockActiveOrganization(UUID organizationId) {
    lockForCaller(organizationId);
  }

  @Override
  public void lockActiveOrganizationOfProject(UUID projectId) {
    requireActiveTransaction();
    ConsoleCaller caller = authorizedCaller();
    if (caller.projectId() != null && !caller.projectId().equals(projectId)) {
      throw new IllegalStateException("The console route authorized another project");
    }
    UUID organizationId =
        organizations.lockActiveOfProject(projectId).orElseThrow(ProjectNotFoundException::new);
    if (!organizationId.equals(caller.organizationId())) {
      throw new IllegalStateException("The console route authorized another organization");
    }
    recheck(caller, organizationId, ProjectNotFoundException::new);
  }

  /**
   * Locks the active organization the request was authorized for and re-checks the caller.
   *
   * @return the caller's role as stored now, under the lock
   * @throws OrganizationNotFoundException when the organization is no longer active or the caller
   *     no longer a member
   * @throws InsufficientRoleException when the caller's role no longer holds the route's permission
   * @throws IllegalStateException outside a transaction, outside a console request, or for another
   *     organization than the one the route authorized (a wiring fault)
   */
  public Role lockForCaller(UUID organizationId) {
    requireActiveTransaction();
    ConsoleCaller caller = authorizedCaller();
    if (!organizationId.equals(caller.organizationId())) {
      throw new IllegalStateException("The console route authorized another organization");
    }
    if (!organizations.lockActive(organizationId)) {
      throw new OrganizationNotFoundException();
    }
    return recheck(caller, organizationId, OrganizationNotFoundException::new);
  }

  private Role recheck(
      ConsoleCaller caller, UUID organizationId, Supplier<RuntimeException> notFound) {
    Role role = memberships.findRole(organizationId, caller.userId()).orElseThrow(notFound);
    if (!role.allows(caller.permission())) {
      throw new InsufficientRoleException();
    }
    return role;
  }

  private static ConsoleCaller authorizedCaller() {
    ConsoleCaller caller = ConsoleContext.require();
    if (caller.organizationId() == null) {
      throw new IllegalStateException("The console route did not authorize an organization");
    }
    return caller;
  }

  private static void requireActiveTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "The console mutation guard must run inside the mutation's transaction");
    }
  }
}
