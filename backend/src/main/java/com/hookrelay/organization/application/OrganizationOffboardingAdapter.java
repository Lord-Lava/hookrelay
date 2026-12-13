package com.hookrelay.organization.application;

import com.hookrelay.auth.user.OrganizationOffboardingPort;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The organizations' half of account deletion ({@code docs/AUTH_PLAN.md} step A.7, H.1; Section
 * 5.11): {@link OrganizationOffboardingPort} for {@code auth.user.UserOffboardingService}, inside
 * its transaction, after it locked the deleting user's row.
 *
 * <p>Lock order (Section 5.6, ADR-030): the user's row (the caller), the normalized-address
 * advisory lock of step A.4 when the address is confirmed verified ({@link InvitationAddressLock},
 * the key invitation creation takes), then the organization rows {@code FOR NO KEY UPDATE} in
 * ascending ID order, and only then the membership and invitation rows. Invitation creation takes
 * the address lock before its organization, so it either commits before the deletion reads the
 * invitations (and is revoked) or waits and then sees the user {@code DELETION_PENDING} (409).
 *
 * <p>The memberships removed also take their invitations' authority (step A.4, H.3): every open
 * invitation the deleting user created in an organization they leave is revoked with them, so it
 * cannot grant its role after its creator is gone.
 *
 * <p>Audit rows: {@code USER_DELETED} per organization left, actor and target the deleting user,
 * details its role; {@code INVITATION_REVOKED} per revoked invitation, actor the system, details
 * the invitation's role and the reason {@value #ACCOUNT_DELETED} (an invitation to the deleted
 * address) or {@value #CREATOR_DELETED} (an invitation the deleted user created), never the address
 * or the user.
 */
public class OrganizationOffboardingAdapter implements OrganizationOffboardingPort {

  /** The audit reason of an invitation revoked because its address's account was deleted. */
  static final String ACCOUNT_DELETED = "account-deleted";

  /** The audit reason of an invitation revoked because the account that created it was deleted. */
  static final String CREATOR_DELETED = "creator-deleted";

  private final OrganizationRepository organizations;
  private final MembershipRepository memberships;
  private final InvitationRepository invitations;
  private final OrganizationAuditService audit;
  private final InvitationMail mail;
  private final SecurityMail security;

  public OrganizationOffboardingAdapter(
      OrganizationRepository organizations,
      MembershipRepository memberships,
      InvitationRepository invitations,
      OrganizationAuditService audit,
      InvitationMail mail,
      SecurityMail security) {
    this.organizations = organizations;
    this.memberships = memberships;
    this.invitations = invitations;
    this.audit = audit;
    this.mail = Objects.requireNonNull(mail, "mail");
    this.security = Objects.requireNonNull(security, "security");
  }

  @Override
  public List<UUID> lockAndRemoveMemberships(UUID userId, String confirmedAddress) {
    requireActiveTransaction();
    Objects.requireNonNull(userId, "userId");
    if (confirmedAddress != null) {
      invitations.lockAddress(InvitationAddressLock.key(confirmedAddress));
    }
    TreeSet<UUID> touched = new TreeSet<>(memberships.organizationsOf(userId));
    if (confirmedAddress != null) {
      touched.addAll(invitations.organizationsInviting(confirmedAddress));
    }
    List<UUID> locked = organizations.lockAllInOrder(touched);
    List<UserMembership> held = memberships.membershipsOf(userId);
    if (!held.stream().map(UserMembership::organizationId).allMatch(locked::contains)) {
      // Every way to a membership locks the user's row first, which the caller holds; a membership
      // that appeared after the first read means SQL outside those paths. Roll back, never lock an
      // organization out of order.
      throw new IllegalStateException("A membership appeared during the account deletion");
    }
    List<UUID> blocking =
        held.stream()
            .filter(UserMembership::soleOwnerOfActiveOrganization)
            .map(UserMembership::organizationId)
            .sorted()
            .toList();
    if (!blocking.isEmpty()) {
      return blocking;
    }
    for (UserMembership membership : held) {
      memberships.delete(membership.organizationId(), userId);
      audit.record(
          AuditActor.user(userId),
          membership.organizationId(),
          null,
          AuditAction.USER_DELETED,
          AuditTargetType.USER,
          userId,
          Map.of("role", membership.role().databaseValue()));
    }
    List<UUID> left = held.stream().map(UserMembership::organizationId).toList();
    record(
        invitations.revokeOpenCreatedBy(left, userId, List.of(Role.values()), userId),
        CREATOR_DELETED,
        CancelReason.INVITATION_CLOSED);
    if (confirmedAddress != null) {
      revoke(userId, confirmedAddress, locked);
      // The deletion notice, only to a live-confirmed verified address (docs/EMAIL_PLAN.md
      // Section 8.1); it never fails the deletion
      security.accountDeletionRequested(userId, confirmedAddress);
    }
    return List.of();
  }

  @Override
  public int revokeOpenInvitations(UUID userId, String confirmedAddress) {
    requireActiveTransaction();
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(confirmedAddress, "confirmedAddress");
    invitations.lockAddress(InvitationAddressLock.key(confirmedAddress));
    List<UUID> locked =
        organizations.lockAllInOrder(
            new TreeSet<>(invitations.organizationsInviting(confirmedAddress)));
    return revoke(userId, confirmedAddress, locked);
  }

  /** Revokes the address's open invitations in the locked organizations, one audit row each. */
  private int revoke(UUID userId, String address, List<UUID> lockedOrganizations) {
    List<RevokedInvitation> revoked =
        invitations.revokeOpenFor(address, lockedOrganizations, userId);
    record(revoked, ACCOUNT_DELETED, CancelReason.RECIPIENT_DELETED);
    return revoked.size();
  }

  /**
   * One SYSTEM {@code INVITATION_REVOKED} row per revoked invitation, with {@code reason}, and the
   * cancellation of their waiting mails with {@code cancelled} ({@code docs/EMAIL_PLAN.md} Section
   * 8.4, R7).
   */
  private void record(List<RevokedInvitation> revoked, String reason, CancelReason cancelled) {
    revoked.stream()
        .collect(
            Collectors.groupingBy(
                RevokedInvitation::organizationId,
                TreeMap::new,
                Collectors.mapping(RevokedInvitation::id, Collectors.toList())))
        .forEach((organizationId, ids) -> mail.cancel(organizationId, ids, cancelled));
    for (RevokedInvitation invitation : revoked) {
      audit.record(
          AuditActor.system(),
          invitation.organizationId(),
          null,
          AuditAction.INVITATION_REVOKED,
          AuditTargetType.INVITATION,
          invitation.id(),
          Map.of("role", invitation.role().databaseValue(), "reason", reason));
    }
  }

  private static void requireActiveTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "Account deletion's organization changes must run inside its transaction");
    }
  }
}
