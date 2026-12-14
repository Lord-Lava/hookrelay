package com.hookrelay.organization.application;

import com.hookrelay.common.pagination.KeysetCursor;
import com.hookrelay.common.pagination.KeysetCursor.TimeIdPosition;
import com.hookrelay.common.pagination.Page;
import com.hookrelay.common.pagination.PageLimits;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.Permission;
import com.hookrelay.console.Role;
import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditTargetType;
import com.hookrelay.organization.domain.Member;
import com.hookrelay.organization.domain.Membership;
import com.hookrelay.organization.domain.RoleChangePolicy;
import com.hookrelay.organization.repository.InvitationRepository;
import com.hookrelay.organization.repository.InvitationRepository.RevokedInvitation;
import com.hookrelay.organization.repository.MembershipRepository;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;

/**
 * Members of an organization ({@code docs/AUTH_PLAN.md} step A.3, H.2 and H.3; ADR-030): list,
 * change a role, remove a member and leave.
 *
 * <p>The routes are annotated {@code MEMBER_READ}, so every member passes the permission
 * interceptor; the rules apply here, inside the transaction and under the organization lock, with
 * the caller's role re-read there (the time-of-check gap is closed):
 *
 * <ul>
 *   <li>another member: the caller's role must hold {@code MEMBER_MANAGE} and the rank rule of
 *       {@link RoleChangePolicy} must allow the change, else 403 {@code insufficient-role};
 *   <li>the caller's own membership: the self rule (lower or keep the role, leave; never raise);
 *   <li>an owner who would leave the organization without an owner: 409 {@code last-owner}, checked
 *       here under the lock and again at commit by the deferred trigger.
 * </ul>
 *
 * <p>An invitation grants its role with its creator's authority ({@link
 * RoleChangePolicy#mayInvite}). A removal or departure revokes every open invitation the member
 * created in the organization, and a lowered role the ones the new role may not grant, in the same
 * transaction and under the same organization lock, each with an {@code INVITATION_REVOKED} audit
 * row and a fixed reason ({@value #CREATOR_REMOVED}, {@value #CREATOR_ROLE_LOWERED}); so a removed
 * or demoted member cannot regain a role through an invitation sent before (acceptance re-checks
 * the creator as well).
 *
 * <p>Lock order (ADR-030): the organization row ({@link OrganizationMutationGuard}), then the
 * target membership row {@code FOR UPDATE}, then the creator's open invitation rows. Each change
 * writes one membership audit row; the same role again is a 200 without a write or an audit row.
 */
public class MembershipService {

  private static final String CURSOR_KIND = "members";

  /** The audit reason of an invitation revoked because its creator was removed or left. */
  static final String CREATOR_REMOVED = "creator-removed";

  /** The audit reason of an invitation revoked because its creator's role was lowered. */
  static final String CREATOR_ROLE_LOWERED = "creator-role-lowered";

  private final MembershipRepository memberships;
  private final InvitationRepository invitations;
  private final OrganizationMutationGuard guard;
  private final OrganizationAuditService audit;
  private final InvitationMail mail;
  private final SecurityMail security;

  public MembershipService(
      MembershipRepository memberships,
      InvitationRepository invitations,
      OrganizationMutationGuard guard,
      OrganizationAuditService audit,
      InvitationMail mail,
      SecurityMail security) {
    this.memberships = memberships;
    this.invitations = invitations;
    this.guard = guard;
    this.audit = audit;
    this.mail = Objects.requireNonNull(mail, "mail");
    this.security = Objects.requireNonNull(security, "security");
  }

  /**
   * One page of the authorized organization's members by joinedAt, then userId.
   *
   * @throws com.hookrelay.common.pagination.InvalidCursorException for a cursor of another
   *     organization or list, or a malformed one
   */
  public Page<Member> list(UUID organizationId, Integer limit, String cursor) {
    int size = PageLimits.limit(limit);
    String scope = KeysetCursor.scope(CURSOR_KIND, organizationId);
    TimeIdPosition after = cursor == null ? null : KeysetCursor.decodeTimeId(cursor, scope);
    List<Member> rows = memberships.page(organizationId, after, size + 1);
    if (rows.size() <= size) {
      return new Page<>(rows, null);
    }
    List<Member> items = rows.subList(0, size);
    Member last = items.getLast();
    return new Page<>(
        items, KeysetCursor.encode(new TimeIdPosition(last.joinedAt(), last.userId()), scope));
  }

  /**
   * Sets a member's role (H.2).
   *
   * @throws MemberNotFoundException when {@code userId} is not a member
   * @throws InsufficientRoleException when the rank rule or the self rule refuses it
   * @throws LastOwnerException when it would demote the organization's last owner
   */
  @Transactional
  public Member changeRole(UUID organizationId, UUID userId, Role newRole) {
    Role actor = guard.lockForCaller(organizationId);
    Membership target =
        memberships.lock(organizationId, userId).orElseThrow(MemberNotFoundException::new);
    boolean self = userId.equals(ConsoleContext.require().userId());
    boolean allowed =
        self
            ? RoleChangePolicy.mayChange(actor, target.role(), newRole, true)
            : actor.allows(Permission.MEMBER_MANAGE)
                && RoleChangePolicy.mayChange(actor, target.role(), newRole, false);
    if (!allowed) {
      throw new InsufficientRoleException();
    }
    if (target.role() != newRole) {
      if (target.role() == Role.OWNER && memberships.countOwners(organizationId) < 2) {
        throw new LastOwnerException();
      }
      memberships.updateRole(organizationId, userId, newRole);
      audit.record(
          organizationId,
          null,
          AuditAction.MEMBERSHIP_ROLE_CHANGED,
          AuditTargetType.MEMBERSHIP,
          userId,
          Map.of("from", target.role().databaseValue(), "to", newRole.databaseValue()));
      // The member and the owners and admins are told (docs/EMAIL_PLAN.md E4); never fails
      security.roleChanged(
          organizationId, userId, target.role(), newRole, ConsoleContext.require().userId());
      if (newRole.rank() < target.role().rank()) {
        revokeInvitationsCreatedBy(
            organizationId,
            userId,
            Arrays.stream(Role.values())
                .filter(role -> !RoleChangePolicy.mayInvite(newRole, role))
                .toList(),
            CREATOR_ROLE_LOWERED);
      }
    }
    return memberships.findMember(organizationId, userId).orElseThrow(MemberNotFoundException::new);
  }

  /**
   * Removes a member, or lets the caller leave (H.3). Leaving needs only the membership; removing
   * another member needs {@code MEMBER_MANAGE} and the rank rule.
   *
   * @throws MemberNotFoundException when {@code userId} is not a member (not an idempotent 204, so
   *     a mistyped ID is visible)
   * @throws InsufficientRoleException when the caller may not remove that member
   * @throws LastOwnerException when it would remove the organization's last owner
   */
  @Transactional
  public void remove(UUID organizationId, UUID userId) {
    Role actor = guard.lockForCaller(organizationId);
    Membership target =
        memberships.lock(organizationId, userId).orElseThrow(MemberNotFoundException::new);
    boolean self = userId.equals(ConsoleContext.require().userId());
    boolean allowed =
        self
            ? RoleChangePolicy.mayRemove(actor, target.role(), true)
            : actor.allows(Permission.MEMBER_MANAGE)
                && RoleChangePolicy.mayRemove(actor, target.role(), false);
    if (!allowed) {
      throw new InsufficientRoleException();
    }
    if (target.role() == Role.OWNER && memberships.countOwners(organizationId) < 2) {
      throw new LastOwnerException();
    }
    memberships.delete(organizationId, userId);
    audit.record(
        organizationId,
        null,
        self ? AuditAction.MEMBERSHIP_LEFT : AuditAction.MEMBERSHIP_REMOVED,
        AuditTargetType.MEMBERSHIP,
        userId,
        Map.of("role", target.role().databaseValue()));
    revokeInvitationsCreatedBy(organizationId, userId, List.of(Role.values()), CREATOR_REMOVED);
    // A former member gets no more of the organization's mail; the removal's own notice follows
    security.cancelForFormerMember(organizationId, userId);
    if (self) {
      security.memberLeft(organizationId, userId, target.role());
    } else {
      security.memberRemoved(
          organizationId, userId, target.role(), ConsoleContext.require().userId());
    }
  }

  /**
   * Revokes the open invitations {@code creatorId} created in the locked organization that offer
   * one of {@code roles}; the caller is recorded as the revoker, with one audit row each.
   */
  private void revokeInvitationsCreatedBy(
      UUID organizationId, UUID creatorId, List<Role> roles, String reason) {
    List<RevokedInvitation> revoked =
        invitations.revokeOpenCreatedBy(
            List.of(organizationId), creatorId, roles, ConsoleContext.require().userId());
    for (RevokedInvitation invitation : revoked) {
      audit.record(
          organizationId,
          null,
          AuditAction.INVITATION_REVOKED,
          AuditTargetType.INVITATION,
          invitation.id(),
          Map.of("role", invitation.role().databaseValue(), "reason", reason));
    }
    // Their waiting mails go with them (docs/EMAIL_PLAN.md Section 8.4, R7)
    mail.cancel(
        organizationId,
        revoked.stream().map(RevokedInvitation::id).toList(),
        CancelReason.INVITATION_CLOSED);
  }
}
