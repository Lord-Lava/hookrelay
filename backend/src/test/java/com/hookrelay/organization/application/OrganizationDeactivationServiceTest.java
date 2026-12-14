package com.hookrelay.organization.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.auth.apikey.ApiKeyRepository;
import com.hookrelay.auth.console.ConsoleActionLimiter;
import com.hookrelay.auth.console.ConsoleRateLimitedException;
import com.hookrelay.console.ConsoleAction;
import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.Permission;
import com.hookrelay.console.Role;
import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.organization.application.OrganizationDeactivationService.Deactivation;
import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditTargetType;
import com.hookrelay.organization.domain.Organization;
import com.hookrelay.organization.repository.InvitationRepository;
import com.hookrelay.organization.repository.OrganizationRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link OrganizationDeactivationService} ({@code docs/AUTH_PLAN.md} step A.7,
 * H.3): the organization lock with the re-checked role first, the exact name after trimming, then
 * the deactivation, the revocations and one audit row with the counts. Tests follow BDD naming
 * convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class OrganizationDeactivationServiceTest {

  private static final UUID ORGANIZATION = UUID.fromString("4f5a6b7c-8d9e-4f0a-9b1c-2d3e4f5a6b7c");
  private static final UUID OWNER = UUID.fromString("5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d");
  private static final Instant CREATED = Instant.parse("2026-11-01T10:00:00Z");
  private static final Instant DEACTIVATED = Instant.parse("2026-12-06T10:00:00Z");

  @Mock private OrganizationRepository organizations;
  @Mock private InvitationRepository invitations;
  @Mock private ApiKeyRepository apiKeys;
  @Mock private OrganizationMutationGuard guard;
  @Mock private OrganizationAuditService audit;
  @Mock private ConsoleActionLimiter actionLimiter;
  private static final UUID REVOKED_INVITATION =
      UUID.fromString("9e8d7c6b-5a49-4382-a170-6f5e4d3c2b1a");

  @Mock private InvitationMail mail;
  @Mock private SecurityMail security;
  @InjectMocks private OrganizationDeactivationService service;

  @BeforeEach
  void caller() {
    ConsoleContext.set(
        new ConsoleCaller(OWNER, "subject", true)
            .withAccess(ORGANIZATION, null, Role.OWNER, Permission.ORG_DEACTIVATE));
  }

  @AfterEach
  void clearContext() {
    ConsoleContext.clear();
  }

  // ==================== QUOTA TESTS (STEP A.8) ====================

  @Test
  void givenDeactivation_whenRequested_thenQuotaChargedBeforeTheOrganizationLock() {
    // Given
    when(organizations.findActive(ORGANIZATION))
        .thenReturn(Optional.of(new Organization(ORGANIZATION, "Acme", CREATED)));
    when(organizations.deactivate(ORGANIZATION, OWNER)).thenReturn(Optional.of(DEACTIVATED));

    // When
    service.deactivate(ORGANIZATION, "Acme");

    // Then: the organization's organization-deactivate row first (Section 5.6), then its lock
    InOrder order = inOrder(actionLimiter, guard);
    order.verify(actionLimiter).acquire(ConsoleAction.ORGANIZATION_DEACTIVATE, ORGANIZATION);
    order.verify(guard).lockForCaller(ORGANIZATION);
  }

  @Test
  void givenDeactivationQuotaUsed_whenRequested_thenRateLimitedBeforeAnyLockOrWrite() {
    // Given
    doThrow(new ConsoleRateLimitedException(86_400))
        .when(actionLimiter)
        .acquire(ConsoleAction.ORGANIZATION_DEACTIVATE, ORGANIZATION);

    // When / Then
    assertThatThrownBy(() -> service.deactivate(ORGANIZATION, "Acme"))
        .isInstanceOf(ConsoleRateLimitedException.class);
    verifyNoInteractions(guard, organizations, apiKeys, invitations, audit);
  }

  // ==================== DEACTIVATE TESTS ====================

  @Test
  void givenExactNameWithBlanks_whenDeactivate_thenLockedDeactivatedRevokedAndAudited() {
    // Given
    when(organizations.findActive(ORGANIZATION))
        .thenReturn(Optional.of(new Organization(ORGANIZATION, "Acme", CREATED)));
    when(organizations.deactivate(ORGANIZATION, OWNER)).thenReturn(Optional.of(DEACTIVATED));
    when(apiKeys.revokeAllOfOrganization(ORGANIZATION, OWNER)).thenReturn(3);
    when(invitations.revokeAllOpen(ORGANIZATION, OWNER)).thenReturn(List.of(REVOKED_INVITATION));

    // When
    Deactivation deactivation = service.deactivate(ORGANIZATION, "  Acme ");

    // Then
    assertThat(deactivation).isEqualTo(new Deactivation(DEACTIVATED, 3, 1));
    InOrder order = inOrder(guard, organizations, apiKeys, invitations, audit);
    order.verify(guard).lockForCaller(ORGANIZATION);
    order.verify(organizations).findActive(ORGANIZATION);
    order.verify(organizations).deactivate(ORGANIZATION, OWNER);
    order.verify(apiKeys).revokeAllOfOrganization(ORGANIZATION, OWNER);
    order.verify(invitations).revokeAllOpen(ORGANIZATION, OWNER);
    // the revoked invitations' waiting mails, in the same transaction (docs/EMAIL_PLAN.md 8.4)
    verify(mail)
        .cancel(ORGANIZATION, List.of(REVOKED_INVITATION), CancelReason.ORGANIZATION_DEACTIVATED);
    order
        .verify(audit)
        .record(
            ORGANIZATION,
            null,
            AuditAction.ORGANIZATION_DEACTIVATED,
            AuditTargetType.ORGANIZATION,
            ORGANIZATION,
            Map.of("revokedApiKeys", "3", "revokedInvitations", "1"));
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"acme", "Acme Inc", "Ac me", "ACME", " "})
  void givenOtherName_whenDeactivate_thenConfirmationMismatchAndNothingWritten(String confirmName) {
    // Given
    when(organizations.findActive(ORGANIZATION))
        .thenReturn(Optional.of(new Organization(ORGANIZATION, "Acme", CREATED)));

    // When / Then
    assertThatThrownBy(() -> service.deactivate(ORGANIZATION, confirmName))
        .isInstanceOf(ConfirmationMismatchException.class)
        .hasMessage("The confirmation does not match the organization name");
    verify(organizations, never()).deactivate(any(), any());
    verifyNoInteractions(apiKeys, invitations, audit);
  }

  @Test
  void givenDeactivatedAfterPermissionCheck_whenDeactivate_thenNotFoundAndNothingWritten() {
    // Given: another owner deactivated it between the permission check and the lock
    when(organizations.findActive(ORGANIZATION)).thenReturn(Optional.empty());

    // When / Then
    assertThatThrownBy(() -> service.deactivate(ORGANIZATION, "Acme"))
        .isInstanceOf(OrganizationNotFoundException.class);
    verify(organizations, never()).deactivate(any(), any());
    verifyNoInteractions(apiKeys, invitations, audit);
  }

  @Test
  void givenRoleLoweredUnderLock_whenDeactivate_thenInsufficientRoleAndNothingRead() {
    // Given
    when(guard.lockForCaller(ORGANIZATION)).thenThrow(new InsufficientRoleException());

    // When / Then
    assertThatThrownBy(() -> service.deactivate(ORGANIZATION, "Acme"))
        .isInstanceOf(InsufficientRoleException.class);
    verifyNoInteractions(organizations, apiKeys, invitations, audit);
  }
}
