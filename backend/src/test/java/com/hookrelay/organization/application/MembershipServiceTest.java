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
import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditTargetType;
import com.hookrelay.organization.domain.Member;
import com.hookrelay.organization.domain.Membership;
import com.hookrelay.organization.repository.InvitationRepository;
import com.hookrelay.organization.repository.InvitationRepository.RevokedInvitation;
import com.hookrelay.organization.repository.MembershipRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link MembershipService} ({@code docs/AUTH_PLAN.md} step A.3, H.2, H.3): the
 * lock order of ADR-030 (the organization lock with the caller's re-checked role first, then the
 * target membership row, then the last-owner count, the write and the audit row last), the rules
 * applied with the role read under the lock, and no write or audit row when a rule refuses or the
 * role is unchanged. Tests follow BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class MembershipServiceTest {

  private static final UUID ORGANIZATION = UUID.fromString("4f5a6b7c-8d9e-4f0a-9b1c-2d3e4f5a6b7c");
  private static final UUID CALLER = UUID.fromString("5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d");
  private static final UUID TARGET = UUID.fromString("6b7c8d9e-0f1a-4b2c-9d3e-4f5a6b7c8d9e");
  private static final Instant JOINED = Instant.parse("2026-12-05T10:00:00Z");
  private static final UUID INVITATION = UUID.fromString("7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f");

  @Mock private MembershipRepository memberships;
  @Mock private InvitationRepository invitations;
  @Mock private OrganizationMutationGuard guard;
  @Mock private OrganizationAuditService audit;
  @Mock private InvitationMail mail;
  @Mock private SecurityMail security;
  @InjectMocks private MembershipService service;

  @AfterEach
  void clearContext() {
    ConsoleContext.clear();
  }

  // ==================== LOCK ORDER ====================

  @Test
  void givenOwnerDemotesAnotherOwner_whenChangeRole_thenOrganizationLockFirstAndAuditLast() {
    // Given
    caller(Role.OWNER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.OWNER);
    when(memberships.lock(ORGANIZATION, TARGET)).thenReturn(membership(TARGET, Role.OWNER));
    when(memberships.countOwners(ORGANIZATION)).thenReturn(2);
    when(memberships.findMember(ORGANIZATION, TARGET)).thenReturn(member(TARGET, Role.ADMIN));

    // When
    Member changed = service.changeRole(ORGANIZATION, TARGET, Role.ADMIN);

    // Then: organization row, membership row, owner count, update, audit (ADR-030 lock order)
    assertThat(changed.role()).isEqualTo(Role.ADMIN);
    InOrder order = inOrder(guard, memberships, audit, invitations);
    order.verify(guard).lockForCaller(ORGANIZATION);
    order.verify(memberships).lock(ORGANIZATION, TARGET);
    order.verify(memberships).countOwners(ORGANIZATION);
    order.verify(memberships).updateRole(ORGANIZATION, TARGET, Role.ADMIN);
    order
        .verify(audit)
        .record(
            ORGANIZATION,
            null,
            AuditAction.MEMBERSHIP_ROLE_CHANGED,
            AuditTargetType.MEMBERSHIP,
            TARGET,
            Map.of("from", "owner", "to", "admin"));
    order
        .verify(invitations)
        .revokeOpenCreatedBy(
            List.of(ORGANIZATION), TARGET, List.of(Role.OWNER, Role.ADMIN), CALLER);
  }

  @Test
  void givenAdminRemovesViewer_whenRemove_thenOrganizationLockBeforeMembershipRowAndAuditLast() {
    // Given
    caller(Role.ADMIN);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.ADMIN);
    when(memberships.lock(ORGANIZATION, TARGET)).thenReturn(membership(TARGET, Role.VIEWER));

    // When
    service.remove(ORGANIZATION, TARGET);

    // Then
    InOrder order = inOrder(guard, memberships, audit, invitations);
    order.verify(guard).lockForCaller(ORGANIZATION);
    order.verify(memberships).lock(ORGANIZATION, TARGET);
    order.verify(memberships).delete(ORGANIZATION, TARGET);
    order
        .verify(audit)
        .record(
            ORGANIZATION,
            null,
            AuditAction.MEMBERSHIP_REMOVED,
            AuditTargetType.MEMBERSHIP,
            TARGET,
            Map.of("role", "viewer"));
    order
        .verify(invitations)
        .revokeOpenCreatedBy(List.of(ORGANIZATION), TARGET, List.of(Role.values()), CALLER);
  }

  // ==================== THE CREATOR'S INVITATIONS ====================

  @Test
  void givenRemovedAdminWithOpenInvitation_whenRemove_thenRevokedWithCreatorRemovedAudit() {
    // Given
    caller(Role.OWNER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.OWNER);
    when(memberships.lock(ORGANIZATION, TARGET)).thenReturn(membership(TARGET, Role.ADMIN));
    when(invitations.revokeOpenCreatedBy(
            List.of(ORGANIZATION), TARGET, List.of(Role.values()), CALLER))
        .thenReturn(List.of(new RevokedInvitation(INVITATION, ORGANIZATION, Role.DEVELOPER)));

    // When
    service.remove(ORGANIZATION, TARGET);

    // Then: after the membership's own audit row, one revocation row with the fixed reason
    InOrder order = inOrder(memberships, invitations, audit);
    order.verify(memberships).delete(ORGANIZATION, TARGET);
    order
        .verify(audit)
        .record(
            ORGANIZATION,
            null,
            AuditAction.MEMBERSHIP_REMOVED,
            AuditTargetType.MEMBERSHIP,
            TARGET,
            Map.of("role", "admin"));
    order
        .verify(invitations)
        .revokeOpenCreatedBy(List.of(ORGANIZATION), TARGET, List.of(Role.values()), CALLER);
    order
        .verify(audit)
        .record(
            ORGANIZATION,
            null,
            AuditAction.INVITATION_REVOKED,
            AuditTargetType.INVITATION,
            INVITATION,
            Map.of("role", "developer", "reason", "creator-removed"));
    verify(mail).cancel(ORGANIZATION, List.of(INVITATION), CancelReason.INVITATION_CLOSED);
  }

  @Test
  void givenMemberRemoved_whenRemove_thenTheirWaitingMailsCancelledBeforeTheRemovalNotice() {
    // Given
    caller(Role.OWNER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.OWNER);
    when(memberships.lock(ORGANIZATION, TARGET)).thenReturn(membership(TARGET, Role.DEVELOPER));

    // When
    service.remove(ORGANIZATION, TARGET);

    // Then: in the removal's transaction, before the notice to the removed user is queued
    InOrder order = inOrder(memberships, security);
    order.verify(memberships).delete(ORGANIZATION, TARGET);
    order.verify(security).cancelForFormerMember(ORGANIZATION, TARGET);
    order.verify(security).memberRemoved(ORGANIZATION, TARGET, Role.DEVELOPER, CALLER);
  }

  @Test
  void givenMemberLeaves_whenRemove_thenTheirWaitingMailsCancelledBeforeTheGroupIsTold() {
    // Given
    caller(Role.DEVELOPER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.DEVELOPER);
    when(memberships.lock(ORGANIZATION, CALLER)).thenReturn(membership(CALLER, Role.DEVELOPER));

    // When
    service.remove(ORGANIZATION, CALLER);

    // Then
    InOrder order = inOrder(security);
    order.verify(security).cancelForFormerMember(ORGANIZATION, CALLER);
    order.verify(security).memberLeft(ORGANIZATION, CALLER, Role.DEVELOPER);
  }

  @Test
  void givenAdminLoweredToViewer_whenChangeRole_thenEveryInvitationRoleRevokedAndAudited() {
    // Given
    caller(Role.OWNER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.OWNER);
    when(memberships.lock(ORGANIZATION, TARGET)).thenReturn(membership(TARGET, Role.ADMIN));
    when(memberships.findMember(ORGANIZATION, TARGET)).thenReturn(member(TARGET, Role.VIEWER));
    when(invitations.revokeOpenCreatedBy(
            List.of(ORGANIZATION), TARGET, List.of(Role.values()), CALLER))
        .thenReturn(List.of(new RevokedInvitation(INVITATION, ORGANIZATION, Role.VIEWER)));

    // When
    service.changeRole(ORGANIZATION, TARGET, Role.VIEWER);

    // Then: a viewer may grant no role, so every role is revoked
    verify(audit)
        .record(
            ORGANIZATION,
            null,
            AuditAction.INVITATION_REVOKED,
            AuditTargetType.INVITATION,
            INVITATION,
            Map.of("role", "viewer", "reason", "creator-role-lowered"));
    verify(mail).cancel(ORGANIZATION, List.of(INVITATION), CancelReason.INVITATION_CLOSED);
  }

  @Test
  void givenPromotion_whenChangeRole_thenNoInvitationRevoked() {
    // Given
    caller(Role.OWNER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.OWNER);
    when(memberships.lock(ORGANIZATION, TARGET)).thenReturn(membership(TARGET, Role.DEVELOPER));
    when(memberships.findMember(ORGANIZATION, TARGET)).thenReturn(member(TARGET, Role.ADMIN));

    // When
    service.changeRole(ORGANIZATION, TARGET, Role.ADMIN);

    // Then
    verifyNoInteractions(invitations);
  }

  // ==================== RULES UNDER THE LOCK ====================

  @Test
  void givenRoleLoweredAfterInterceptor_whenChangeRole_thenRefusedWithTheLockedRole() {
    // Given: the interceptor saw an admin; under the lock the caller is a viewer now
    caller(Role.ADMIN);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.VIEWER);
    when(memberships.lock(ORGANIZATION, TARGET)).thenReturn(membership(TARGET, Role.DEVELOPER));

    // When / Then
    assertThatThrownBy(() -> service.changeRole(ORGANIZATION, TARGET, Role.VIEWER))
        .isInstanceOf(InsufficientRoleException.class);
    verify(memberships, never()).updateRole(any(), any(), any());
    verifyNoInteractions(audit);
  }

  @Test
  void givenSoleOwnerLeaves_whenRemove_thenLastOwnerAndNothingDeleted() {
    // Given
    caller(Role.OWNER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.OWNER);
    when(memberships.lock(ORGANIZATION, CALLER)).thenReturn(membership(CALLER, Role.OWNER));
    when(memberships.countOwners(ORGANIZATION)).thenReturn(1);

    // When / Then
    assertThatThrownBy(() -> service.remove(ORGANIZATION, CALLER))
        .isInstanceOf(LastOwnerException.class);
    verify(memberships, never()).delete(any(), any());
    verifyNoInteractions(audit, invitations);
  }

  @Test
  void givenSameRole_whenChangeRole_thenNoWriteAndNoAudit() {
    // Given
    caller(Role.DEVELOPER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.DEVELOPER);
    when(memberships.lock(ORGANIZATION, CALLER)).thenReturn(membership(CALLER, Role.DEVELOPER));
    when(memberships.findMember(ORGANIZATION, CALLER)).thenReturn(member(CALLER, Role.DEVELOPER));

    // When
    Member unchanged = service.changeRole(ORGANIZATION, CALLER, Role.DEVELOPER);

    // Then
    assertThat(unchanged.role()).isEqualTo(Role.DEVELOPER);
    verify(memberships, never()).updateRole(any(), any(), any());
    verify(memberships, never()).countOwners(any());
    verifyNoInteractions(audit, invitations);
  }

  @Test
  void givenUnknownTarget_whenRemove_thenMemberNotFoundAfterTheOrganizationLock() {
    // Given
    caller(Role.OWNER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.OWNER);
    when(memberships.lock(ORGANIZATION, TARGET)).thenReturn(Optional.empty());

    // When / Then
    assertThatThrownBy(() -> service.remove(ORGANIZATION, TARGET))
        .isInstanceOf(MemberNotFoundException.class);
    verify(guard).lockForCaller(ORGANIZATION);
    verifyNoInteractions(audit);
  }

  @Test
  void givenGuardRefuses_whenChangeRole_thenNoMembershipRowTouched() {
    // Given: deactivated (or the caller removed) after the interceptor's check
    caller(Role.OWNER);
    when(guard.lockForCaller(ORGANIZATION)).thenThrow(new OrganizationNotFoundException());

    // When / Then
    assertThatThrownBy(() -> service.changeRole(ORGANIZATION, TARGET, Role.VIEWER))
        .isInstanceOf(OrganizationNotFoundException.class);
    verifyNoInteractions(memberships, audit);
  }

  // ==================== HELPERS ====================

  private static void caller(Role role) {
    ConsoleContext.set(
        new ConsoleCaller(CALLER, "subject", true)
            .withAccess(ORGANIZATION, null, role, Permission.MEMBER_READ));
  }

  private static Optional<Membership> membership(UUID user, Role role) {
    return Optional.of(new Membership(ORGANIZATION, user, role, JOINED));
  }

  private static Optional<Member> member(UUID user, Role role) {
    return Optional.of(new Member(user, "member@example.com", "Member", role, JOINED));
  }
}
