package com.hookrelay.organization.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.console.Role;
import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditActor;
import com.hookrelay.organization.domain.AuditTargetType;
import com.hookrelay.organization.domain.InvitationAddressLock;
import com.hookrelay.organization.repository.InvitationRepository;
import com.hookrelay.organization.repository.InvitationRepository.RevokedInvitation;
import com.hookrelay.organization.repository.MembershipRepository;
import com.hookrelay.organization.repository.MembershipRepository.UserMembership;
import com.hookrelay.organization.repository.OrganizationRepository;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Pure unit tests for {@link OrganizationOffboardingAdapter} ({@code docs/AUTH_PLAN.md} step A.7,
 * H.1): the lock order (the address lock of a confirmed verified address, then the organizations in
 * ascending ID order, then the membership and invitation rows), the sole-owner refusal of active
 * organizations only, the audit rows, and that an unconfirmed address never reaches another
 * organization's invitations. Tests follow BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class OrganizationOffboardingAdapterTest {

  private static final UUID USER = UUID.fromString("5f0c1d2e-3a4b-4c5d-8e6f-7a8b9c0d1e2f");
  private static final UUID FIRST = UUID.fromString("10000000-0000-4000-8000-000000000001");
  private static final UUID SECOND = UUID.fromString("20000000-0000-4000-8000-000000000002");
  private static final UUID THIRD = UUID.fromString("30000000-0000-4000-8000-000000000003");
  private static final UUID INVITATION = UUID.fromString("40000000-0000-4000-8000-000000000004");
  private static final UUID CREATED = UUID.fromString("50000000-0000-4000-8000-000000000005");
  private static final String ADDRESS = "dev@example.com";

  @Mock private OrganizationRepository organizations;
  @Mock private MembershipRepository memberships;
  @Mock private InvitationRepository invitations;
  @Mock private OrganizationAuditService audit;
  @Mock private InvitationMail mail;
  @Mock private SecurityMail security;
  @InjectMocks private OrganizationOffboardingAdapter adapter;

  @Captor private ArgumentCaptor<Collection<UUID>> lockedIds;

  @BeforeEach
  void openTransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
  }

  @AfterEach
  void closeTransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  // ==================== LOCK ORDER TESTS ====================

  @Test
  void givenConfirmedAddress_whenLockAndRemoveMemberships_thenLocksInOrderThenRemovesAndRevokes() {
    // Given: memberships in THIRD and FIRST, an open invitation to the address in SECOND
    when(memberships.organizationsOf(USER)).thenReturn(List.of(THIRD, FIRST));
    when(invitations.organizationsInviting(ADDRESS)).thenReturn(List.of(SECOND, FIRST));
    when(organizations.lockAllInOrder(any())).thenReturn(List.of(FIRST, SECOND, THIRD));
    when(memberships.membershipsOf(USER))
        .thenReturn(
            List.of(
                new UserMembership(FIRST, Role.DEVELOPER, true, 1),
                new UserMembership(THIRD, Role.OWNER, true, 2)));
    when(invitations.revokeOpenFor(ADDRESS, List.of(FIRST, SECOND, THIRD), USER))
        .thenReturn(List.of(new RevokedInvitation(INVITATION, SECOND, Role.VIEWER)));
    when(invitations.revokeOpenCreatedBy(List.of(FIRST, THIRD), USER, List.of(Role.values()), USER))
        .thenReturn(List.of(new RevokedInvitation(CREATED, THIRD, Role.ADMIN)));

    // When
    List<UUID> blocking = adapter.lockAndRemoveMemberships(USER, ADDRESS);

    // Then: address lock, organizations ascending, then the rows; the invitations the user
    // created in the organizations it left go with its memberships
    assertThat(blocking).isEmpty();
    InOrder order = inOrder(invitations, organizations, memberships, audit);
    order.verify(invitations).lockAddress(InvitationAddressLock.key(ADDRESS));
    order.verify(organizations).lockAllInOrder(lockedIds.capture());
    order.verify(memberships).membershipsOf(USER);
    order.verify(memberships).delete(FIRST, USER);
    order
        .verify(audit)
        .record(
            AuditActor.user(USER),
            FIRST,
            null,
            AuditAction.USER_DELETED,
            AuditTargetType.USER,
            USER,
            Map.of("role", "developer"));
    order.verify(memberships).delete(THIRD, USER);
    order
        .verify(invitations)
        .revokeOpenCreatedBy(List.of(FIRST, THIRD), USER, List.of(Role.values()), USER);
    order
        .verify(audit)
        .record(
            AuditActor.system(),
            THIRD,
            null,
            AuditAction.INVITATION_REVOKED,
            AuditTargetType.INVITATION,
            CREATED,
            Map.of("role", "admin", "reason", "creator-deleted"));
    order.verify(invitations).revokeOpenFor(ADDRESS, List.of(FIRST, SECOND, THIRD), USER);
    order
        .verify(audit)
        .record(
            AuditActor.system(),
            SECOND,
            null,
            AuditAction.INVITATION_REVOKED,
            AuditTargetType.INVITATION,
            INVITATION,
            Map.of("role", "viewer", "reason", "account-deleted"));
    assertThat(lockedIds.getValue()).containsExactly(FIRST, SECOND, THIRD);
    // Their waiting mails go in the same transaction (Section 8.4, R7)
    verify(mail).cancel(THIRD, List.of(CREATED), CancelReason.INVITATION_CLOSED);
    verify(mail).cancel(SECOND, List.of(INVITATION), CancelReason.RECIPIENT_DELETED);
  }

  @Test
  void givenNoConfirmedAddress_whenLockAndRemoveMemberships_thenOnlyOwnMembershipsTouched() {
    // Given: an unverified or unconfirmed address
    when(memberships.organizationsOf(USER)).thenReturn(List.of(SECOND));
    when(organizations.lockAllInOrder(any())).thenReturn(List.of(SECOND));
    when(memberships.membershipsOf(USER))
        .thenReturn(List.of(new UserMembership(SECOND, Role.VIEWER, true, 1)));

    // When
    List<UUID> blocking = adapter.lockAndRemoveMemberships(USER, null);

    // Then: no address lock, no invitation read or revoked
    assertThat(blocking).isEmpty();
    verify(memberships).delete(SECOND, USER);
    verify(invitations, never()).lockAddress(anyLong());
    verify(invitations, never()).organizationsInviting(anyString());
    verify(invitations, never()).revokeOpenFor(anyString(), any(), any());
  }

  // ==================== LAST OWNER TESTS ====================

  @Test
  void
      givenSoleOwnerOfActiveOrganizations_whenLockAndRemoveMemberships_thenSortedAndNothingRemoved() {
    // Given: sole owner of THIRD and FIRST, co-owner of SECOND
    when(memberships.organizationsOf(USER)).thenReturn(List.of(THIRD, SECOND, FIRST));
    when(invitations.organizationsInviting(ADDRESS)).thenReturn(List.of());
    when(organizations.lockAllInOrder(any())).thenReturn(List.of(FIRST, SECOND, THIRD));
    when(memberships.membershipsOf(USER))
        .thenReturn(
            List.of(
                new UserMembership(THIRD, Role.OWNER, true, 1),
                new UserMembership(SECOND, Role.OWNER, true, 2),
                new UserMembership(FIRST, Role.OWNER, true, 1)));

    // When
    List<UUID> blocking = adapter.lockAndRemoveMemberships(USER, ADDRESS);

    // Then: the caller rolls back; nothing was written
    assertThat(blocking).containsExactly(FIRST, THIRD);
    verify(memberships, never()).delete(any(), any());
    verify(invitations, never()).revokeOpenFor(anyString(), any(), any());
    verifyNoInteractions(audit);
  }

  @Test
  void givenSoleOwnerOfDeactivatedOrganization_whenLockAndRemoveMemberships_thenRemoved() {
    // Given: the only owner of a deactivated organization (the deferred trigger allows it)
    when(memberships.organizationsOf(USER)).thenReturn(List.of(FIRST));
    when(organizations.lockAllInOrder(any())).thenReturn(List.of(FIRST));
    when(memberships.membershipsOf(USER))
        .thenReturn(List.of(new UserMembership(FIRST, Role.OWNER, false, 1)));

    // When
    List<UUID> blocking = adapter.lockAndRemoveMemberships(USER, null);

    // Then
    assertThat(blocking).isEmpty();
    verify(memberships).delete(FIRST, USER);
  }

  // ==================== GUARD TESTS ====================

  @Test
  void givenMembershipOutsideLockedOrganizations_whenLockAndRemoveMemberships_thenIllegalState() {
    // Given: a membership appeared after the first read
    when(memberships.organizationsOf(USER)).thenReturn(List.of(FIRST));
    when(organizations.lockAllInOrder(any())).thenReturn(List.of(FIRST));
    when(memberships.membershipsOf(USER))
        .thenReturn(
            List.of(
                new UserMembership(FIRST, Role.VIEWER, true, 1),
                new UserMembership(SECOND, Role.VIEWER, true, 1)));

    // When / Then: never an out-of-order lock
    assertThatThrownBy(() -> adapter.lockAndRemoveMemberships(USER, null))
        .isInstanceOf(IllegalStateException.class);
    verify(memberships, never()).delete(any(), any());
  }

  @Test
  void givenNoTransaction_whenLockAndRemoveMemberships_thenIllegalState() {
    // Given
    TransactionSynchronizationManager.setActualTransactionActive(false);

    // When / Then
    assertThatThrownBy(() -> adapter.lockAndRemoveMemberships(USER, ADDRESS))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(organizations, memberships, invitations, audit);
  }

  // ==================== REVOCATION TESTS ====================

  @Test
  void givenConfirmedAddress_whenRevokeOpenInvitations_thenAddressLockThenOrganizationsThenRows() {
    // Given
    when(invitations.organizationsInviting(ADDRESS)).thenReturn(List.of(SECOND, FIRST));
    when(organizations.lockAllInOrder(any())).thenReturn(List.of(FIRST, SECOND));
    when(invitations.revokeOpenFor(ADDRESS, List.of(FIRST, SECOND), USER))
        .thenReturn(
            List.of(
                new RevokedInvitation(INVITATION, FIRST, Role.ADMIN),
                new RevokedInvitation(UUID.randomUUID(), SECOND, Role.VIEWER)));

    // When
    int revoked = adapter.revokeOpenInvitations(USER, ADDRESS);

    // Then
    assertThat(revoked).isEqualTo(2);
    InOrder order = inOrder(invitations, organizations, audit);
    order.verify(invitations).lockAddress(InvitationAddressLock.key(ADDRESS));
    order.verify(invitations).organizationsInviting(ADDRESS);
    order.verify(organizations).lockAllInOrder(lockedIds.capture());
    order.verify(invitations).revokeOpenFor(ADDRESS, List.of(FIRST, SECOND), USER);
    assertThat(lockedIds.getValue()).containsExactly(FIRST, SECOND);
    verifyNoInteractions(memberships);
    verify(mail).cancel(FIRST, List.of(INVITATION), CancelReason.RECIPIENT_DELETED);
    verify(mail).cancel(eq(SECOND), any(), eq(CancelReason.RECIPIENT_DELETED));
  }
}
