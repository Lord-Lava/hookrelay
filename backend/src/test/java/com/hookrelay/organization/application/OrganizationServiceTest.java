package com.hookrelay.organization.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.auth.console.ConsoleActionLimiter;
import com.hookrelay.auth.console.ConsoleRateLimitedException;
import com.hookrelay.auth.user.ConsoleUserInactiveException;
import com.hookrelay.console.ConsoleAction;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.console.Role;
import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditTargetType;
import com.hookrelay.organization.domain.MemberOrganization;
import com.hookrelay.organization.domain.Organization;
import com.hookrelay.organization.repository.MembershipRepository;
import com.hookrelay.organization.repository.OrganizationRepository;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link OrganizationService} ({@code docs/AUTH_PLAN.md} step A.3, H.1): the
 * creation's lock order (the acting user's row first, then the limit counts, the inserts and the
 * audit row last), the two limits, and the rename's organization lock before the update. Tests
 * follow BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class OrganizationServiceTest {

  private static final UUID USER = UUID.fromString("7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f");
  private static final UUID ORGANIZATION = UUID.fromString("8d9e0f1a-2b3c-4d4e-9f5a-6b7c8d9e0f1a");
  private static final Instant CREATED = Instant.parse("2026-12-05T10:00:00Z");

  @Mock private OrganizationRepository organizations;
  @Mock private MembershipRepository memberships;
  @Mock private OrganizationMutationGuard guard;
  @Mock private OrganizationAuditService audit;
  @Mock private ConsoleActionLimiter actionLimiter;

  private OrganizationService service;

  @BeforeEach
  void setUp() {
    service =
        new OrganizationService(
            organizations,
            memberships,
            guard,
            audit,
            new ConsoleProperties(
                false,
                null,
                new ConsoleProperties.Organizations(5),
                new ConsoleProperties.Memberships(100),
                null,
                null,
                null,
                null,
                null,
                null,
                null),
            actionLimiter);
  }

  // ==================== CREATE: QUOTA (STEP A.8) ====================

  @Test
  void givenUserBelowLimits_whenCreate_thenCreationQuotaChargedBeforeTheUserLock() {
    // Given
    when(organizations.lockActiveUser(USER)).thenReturn(true);
    when(organizations.insert(any(UUID.class), eq("Acme"), eq(USER)))
        .thenAnswer(invocation -> new Organization(invocation.getArgument(0), "Acme", CREATED));

    // When
    service.create(USER, "Acme");

    // Then: the action-limit row first (Section 5.6, "Combined order"), then the user row
    InOrder order = inOrder(actionLimiter, organizations);
    order.verify(actionLimiter).acquire(ConsoleAction.ORGANIZATION_CREATE, USER);
    order.verify(organizations).lockActiveUser(USER);
  }

  @Test
  void givenCreationQuotaUsed_whenCreate_thenRateLimitedBeforeAnyLockOrWrite() {
    // Given
    doThrow(new ConsoleRateLimitedException(3600))
        .when(actionLimiter)
        .acquire(ConsoleAction.ORGANIZATION_CREATE, USER);

    // When / Then
    assertThatThrownBy(() -> service.create(USER, "Acme"))
        .isInstanceOf(ConsoleRateLimitedException.class);
    verifyNoInteractions(organizations, memberships, audit);
  }

  // ==================== CREATE ====================

  @Test
  void givenUserBelowLimits_whenCreate_thenUserLockedFirstThenCountsInsertsAndAuditLast() {
    // Given
    when(organizations.lockActiveUser(USER)).thenReturn(true);
    when(memberships.countOwnedActive(USER)).thenReturn(4);
    when(memberships.countActive(USER)).thenReturn(99);
    when(organizations.insert(any(UUID.class), eq("Acme"), eq(USER)))
        .thenAnswer(invocation -> new Organization(invocation.getArgument(0), "Acme", CREATED));

    // When
    MemberOrganization created = service.create(USER, "Acme");

    // Then: lock order step 1 (the user row) before anything is counted or written
    assertThat(created.role()).isEqualTo(Role.OWNER);
    UUID id = created.organization().id();
    InOrder order = inOrder(organizations, memberships, audit);
    order.verify(organizations).lockActiveUser(USER);
    order.verify(memberships).countOwnedActive(USER);
    order.verify(memberships).countActive(USER);
    order.verify(organizations).insert(id, "Acme", USER);
    order.verify(memberships).insert(id, USER, Role.OWNER, USER);
    order
        .verify(audit)
        .record(
            id, null, AuditAction.ORGANIZATION_CREATED, AuditTargetType.ORGANIZATION, id, Map.of());
  }

  @Test
  void givenOwnerAtLimit_whenCreate_thenOrganizationLimitReachedAndNothingInserted() {
    // Given
    when(organizations.lockActiveUser(USER)).thenReturn(true);
    when(memberships.countOwnedActive(USER)).thenReturn(5);

    // When / Then
    assertThatThrownBy(() -> service.create(USER, "Acme"))
        .isInstanceOf(OrganizationLimitReachedException.class);
    verify(organizations, never()).insert(any(), anyString(), any());
    verifyNoInteractions(audit);
  }

  @Test
  void givenMembershipLimit_whenCreate_thenMembershipLimitReachedAndNothingInserted() {
    // Given
    when(organizations.lockActiveUser(USER)).thenReturn(true);
    when(memberships.countOwnedActive(USER)).thenReturn(0);
    when(memberships.countActive(USER)).thenReturn(100);

    // When / Then
    assertThatThrownBy(() -> service.create(USER, "Acme"))
        .isInstanceOf(MembershipLimitReachedException.class);
    verify(organizations, never()).insert(any(), anyString(), any());
    verifyNoInteractions(audit);
  }

  @Test
  void givenUserNoLongerActive_whenCreate_thenInactiveAndNothingCounted() {
    // Given: the user's deletion started after the console checks
    when(organizations.lockActiveUser(USER)).thenReturn(false);

    // When / Then
    assertThatThrownBy(() -> service.create(USER, "Acme"))
        .isInstanceOf(ConsoleUserInactiveException.class);
    verifyNoInteractions(memberships, audit);
  }

  // ==================== RENAME ====================

  @Test
  void givenAdmin_whenRename_thenOrganizationLockedBeforeUpdateAndAuditLast() {
    // Given
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.ADMIN);
    when(organizations.findActive(ORGANIZATION))
        .thenReturn(Optional.of(new Organization(ORGANIZATION, "Acme", CREATED)));
    when(organizations.rename(ORGANIZATION, "Acme Payments"))
        .thenReturn(Optional.of(new Organization(ORGANIZATION, "Acme Payments", CREATED)));

    // When
    MemberOrganization renamed = service.rename(ORGANIZATION, "Acme Payments");

    // Then
    assertThat(renamed.role()).isEqualTo(Role.ADMIN);
    InOrder order = inOrder(guard, organizations, audit);
    order.verify(guard).lockForCaller(ORGANIZATION);
    order.verify(organizations).rename(ORGANIZATION, "Acme Payments");
    order
        .verify(audit)
        .record(
            ORGANIZATION,
            null,
            AuditAction.ORGANIZATION_RENAMED,
            AuditTargetType.ORGANIZATION,
            ORGANIZATION,
            Map.of());
  }

  @Test
  void givenDeactivatedAfterInterceptor_whenRename_thenNotFoundAndNothingWritten() {
    // Given
    when(guard.lockForCaller(ORGANIZATION)).thenThrow(new OrganizationNotFoundException());

    // When / Then
    assertThatThrownBy(() -> service.rename(ORGANIZATION, "Acme Payments"))
        .isInstanceOf(OrganizationNotFoundException.class);
    verify(organizations, never()).rename(any(), anyString());
    verifyNoInteractions(audit);
  }
}
