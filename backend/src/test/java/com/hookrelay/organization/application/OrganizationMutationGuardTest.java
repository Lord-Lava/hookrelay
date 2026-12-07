package com.hookrelay.organization.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.Permission;
import com.hookrelay.console.Role;
import com.hookrelay.organization.repository.MembershipRepository;
import com.hookrelay.organization.repository.OrganizationRepository;
import com.hookrelay.project.application.ProjectNotFoundException;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Pure unit tests for {@link OrganizationMutationGuard}, the "re-check under the lock" of {@code
 * docs/AUTH_PLAN.md} Section 5.6 (step A.3): only inside a transaction, the organization row locked
 * first and only while it is active, then the caller's membership re-read and the route's
 * permission applied again. Tests follow BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class OrganizationMutationGuardTest {

  private static final UUID USER = UUID.fromString("9e0f1a2b-3c4d-4e5f-8a6b-7c8d9e0f1a2b");
  private static final UUID ORGANIZATION = UUID.fromString("0f1a2b3c-4d5e-4f6a-9b7c-8d9e0f1a2b3c");
  private static final UUID PROJECT = UUID.fromString("1a2b3c4d-5e6f-4a7b-8c8d-9e0f1a2b3c4d");

  @Mock private OrganizationRepository organizations;
  @Mock private MembershipRepository memberships;
  @InjectMocks private OrganizationMutationGuard guard;

  @BeforeEach
  void inTransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
  }

  @AfterEach
  void clear() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
    ConsoleContext.clear();
  }

  // ==================== ORGANIZATION LOCK ====================

  @Test
  void givenActiveOrganizationAndUnchangedRole_whenLocked_thenLockBeforeMembershipRead() {
    // Given
    authorized(Permission.ORG_UPDATE, null);
    when(organizations.lockActive(ORGANIZATION)).thenReturn(true);
    when(memberships.findRole(ORGANIZATION, USER)).thenReturn(Optional.of(Role.ADMIN));

    // When
    Role role = guard.lockForCaller(ORGANIZATION);

    // Then
    assertThat(role).isEqualTo(Role.ADMIN);
    InOrder order = inOrder(organizations, memberships);
    order.verify(organizations).lockActive(ORGANIZATION);
    order.verify(memberships).findRole(ORGANIZATION, USER);
  }

  @Test
  void givenOrganizationDeactivatedMeanwhile_whenLocked_thenNotFoundWithoutMembershipRead() {
    // Given
    authorized(Permission.ORG_UPDATE, null);
    when(organizations.lockActive(ORGANIZATION)).thenReturn(false);

    // When / Then
    assertThatThrownBy(() -> guard.lockForCaller(ORGANIZATION))
        .isInstanceOf(OrganizationNotFoundException.class);
    verifyNoInteractions(memberships);
  }

  @Test
  void givenCallerRemovedMeanwhile_whenLocked_thenNotFound() {
    // Given
    authorized(Permission.MEMBER_READ, null);
    when(organizations.lockActive(ORGANIZATION)).thenReturn(true);
    when(memberships.findRole(ORGANIZATION, USER)).thenReturn(Optional.empty());

    // When / Then
    assertThatThrownBy(() -> guard.lockActiveOrganization(ORGANIZATION))
        .isInstanceOf(OrganizationNotFoundException.class);
  }

  @Test
  void givenRoleLoweredMeanwhile_whenLocked_thenInsufficientRole() {
    // Given: the interceptor saw an admin; the stored role is viewer now
    authorized(Permission.ORG_UPDATE, null);
    when(organizations.lockActive(ORGANIZATION)).thenReturn(true);
    when(memberships.findRole(ORGANIZATION, USER)).thenReturn(Optional.of(Role.VIEWER));

    // When / Then
    assertThatThrownBy(() -> guard.lockForCaller(ORGANIZATION))
        .isInstanceOf(InsufficientRoleException.class);
  }

  @Test
  void givenNoTransaction_whenLocked_thenIllegalStateBeforeAnyStatement() {
    // Given
    TransactionSynchronizationManager.setActualTransactionActive(false);
    authorized(Permission.ORG_UPDATE, null);

    // When / Then
    assertThatThrownBy(() -> guard.lockForCaller(ORGANIZATION))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(organizations, memberships);
  }

  @Test
  void givenRouteAuthorizedAnotherOrganization_whenLocked_thenIllegalStateBeforeAnyStatement() {
    // Given
    authorized(Permission.ORG_UPDATE, null);

    // When / Then: a wiring fault never locks or changes another organization
    assertThatThrownBy(() -> guard.lockForCaller(UUID.randomUUID()))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(organizations, memberships);
  }

  @Test
  void givenRouteWithoutOrganization_whenLocked_thenIllegalState() {
    // Given: an AUTHENTICATED route's caller
    ConsoleContext.set(new ConsoleCaller(USER, "subject", true));

    // When / Then
    assertThatThrownBy(() -> guard.lockForCaller(ORGANIZATION))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(organizations, memberships);
  }

  // ==================== PROJECT LOCK ====================

  @Test
  void givenProjectOfActiveOrganization_whenLocked_thenOrganizationLockedAndRoleRechecked() {
    // Given
    authorized(Permission.ENDPOINT_WRITE, PROJECT);
    when(organizations.lockActiveOfProject(PROJECT)).thenReturn(Optional.of(ORGANIZATION));
    when(memberships.findRole(ORGANIZATION, USER)).thenReturn(Optional.of(Role.DEVELOPER));

    // When
    guard.lockActiveOrganizationOfProject(PROJECT);

    // Then
    InOrder order = inOrder(organizations, memberships);
    order.verify(organizations).lockActiveOfProject(PROJECT);
    order.verify(memberships).findRole(ORGANIZATION, USER);
  }

  @Test
  void givenProjectsOrganizationDeactivated_whenLocked_thenProjectNotFound() {
    // Given
    authorized(Permission.ENDPOINT_WRITE, PROJECT);
    when(organizations.lockActiveOfProject(PROJECT)).thenReturn(Optional.empty());

    // When / Then
    assertThatThrownBy(() -> guard.lockActiveOrganizationOfProject(PROJECT))
        .isInstanceOf(ProjectNotFoundException.class);
    verify(memberships, never()).findRole(any(), any());
  }

  @Test
  void givenRouteAuthorizedAnotherProject_whenLocked_thenIllegalState() {
    // Given
    authorized(Permission.ENDPOINT_WRITE, PROJECT);

    // When / Then
    assertThatThrownBy(() -> guard.lockActiveOrganizationOfProject(UUID.randomUUID()))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(organizations, memberships);
  }

  private static void authorized(Permission permission, UUID project) {
    ConsoleContext.set(
        new ConsoleCaller(USER, "subject", true)
            .withAccess(ORGANIZATION, project, Role.ADMIN, permission));
  }
}
