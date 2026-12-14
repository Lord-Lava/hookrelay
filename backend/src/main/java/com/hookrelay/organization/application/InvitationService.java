package com.hookrelay.organization.application;

import com.hookrelay.auth.console.ConsoleActionLimiter;
import com.hookrelay.auth.console.ConsoleRateLimitedException;
import com.hookrelay.auth.console.EmailNotVerifiedException;
import com.hookrelay.auth.user.ConsoleUserInactiveException;
import com.hookrelay.auth.user.UserStatus;
import com.hookrelay.common.pagination.KeysetCursor;
import com.hookrelay.common.pagination.KeysetCursor.TimeIdPosition;
import com.hookrelay.common.pagination.Page;
import com.hookrelay.common.pagination.PageLimits;
import com.hookrelay.console.ConsoleAction;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.console.Role;
import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.notification.repository.EmailMessageRepository.DeliveryState;
import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditTargetType;
import com.hookrelay.organization.domain.Invitation;
import com.hookrelay.organization.domain.InvitationAddressLock;
import com.hookrelay.organization.domain.Organization;
import com.hookrelay.organization.domain.RoleChangePolicy;
import com.hookrelay.organization.repository.InvitationRepository;
import com.hookrelay.organization.repository.InvitationRepository.LockedUser;
import com.hookrelay.organization.repository.InvitationRepository.OpenInvitation;
import com.hookrelay.organization.repository.InvitationRepository.TokenInvitation;
import com.hookrelay.organization.repository.MembershipRepository;
import com.hookrelay.organization.repository.OrganizationRepository;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Invitations of an organization ({@code docs/AUTH_PLAN.md} step A.4, H; ADR-030 amendment): an
 * owner or admin invites an email address to a role it may grant; the person signed in with that
 * verified address accepts once, before the invitation expires.
 *
 * <ul>
 *   <li><b>Create</b> (H.1), one transaction: the organization's {@code invitation-create} quota
 *       (step A.8, charge-on-success), then the address's advisory lock, then the organization lock
 *       with the caller's role re-read ({@link OrganizationMutationGuard}); the rank rule on the
 *       new role; an address whose verified account is being deleted is refused; an active member's
 *       address is refused; an open invitation of the address is replaced only if the caller may
 *       revoke its role; the pending limit is counted after that revocation, so an authorized
 *       replacement at the limit succeeds and an expired one cannot exceed it.
 *   <li><b>Revoke</b> (H.2): the organization lock, then the open invitation's row lock and the
 *       rank rule on its role.
 *   <li><b>Accept</b> (H.3): the user's {@code invitation-accept} quota is charged first, in its
 *       own statement committed before the accept transaction begins (step A.8, charge-on-attempt:
 *       a failed token guess counts, and the request holds one pool connection at a time, never the
 *       accept transaction's and a second one). Then one transaction: the user row first (only an
 *       {@code ACTIVE} user with a verified address accepts, also on a repeat), then the token's
 *       organization (active) and invitation rows; every invalid state is the same 404, including
 *       an invitation whose creator may no longer grant its role (removed, lowered or deleted) and
 *       a repeat by a user who is no longer a member.
 * </ul>
 *
 * <p>Lock order (ADR-030, Section 5.6): the action-limit row (creation; committed before the
 * transaction for acceptance), user row (acceptance), address lock (creation), organization row,
 * invitation and membership rows. Every mutation records its audit rows in its transaction; the
 * address is never copied into the log.
 */
public class InvitationService {

  private static final String CURSOR_KIND = "invitations";

  /** The audit reason of an invitation revoked because a new one to its address replaced it. */
  static final String REPLACED = "replaced";

  private static final String ROLE = "role";

  private final InvitationRepository invitations;
  private final OrganizationRepository organizations;
  private final MembershipRepository memberships;
  private final OrganizationMutationGuard guard;
  private final OrganizationAuditService audit;
  private final InvitationTokens tokens;
  private final ConsoleProperties properties;
  private final ConsoleActionLimiter actionLimiter;
  private final TransactionTemplate transactions;
  private final InvitationMail mail;
  private final SecurityMail security;

  public InvitationService(
      InvitationRepository invitations,
      OrganizationRepository organizations,
      MembershipRepository memberships,
      OrganizationMutationGuard guard,
      OrganizationAuditService audit,
      InvitationTokens tokens,
      ConsoleProperties properties,
      ConsoleActionLimiter actionLimiter,
      TransactionTemplate transactions,
      InvitationMail mail,
      SecurityMail security) {
    this.invitations = invitations;
    this.organizations = organizations;
    this.memberships = memberships;
    this.guard = guard;
    this.audit = audit;
    this.tokens = tokens;
    this.properties = properties;
    this.actionLimiter = actionLimiter;
    this.transactions = transactions;
    this.mail = Objects.requireNonNull(mail, "mail");
    this.security = Objects.requireNonNull(security, "security");
  }

  /**
   * Invites {@code email} to {@code role} (H.1).
   *
   * @param email the validated, normalized (lower-case) address
   * @return the invitation; its token exists only inside the encrypted invitation and reminder
   *     emails queued in this transaction ({@code docs/EMAIL_PLAN.md} E3, decision D-E05)
   * @throws ConsoleRateLimitedException when the organization's creation quota, the inviter's
   *     invitation-email quota or one of the address's recipient caps is used
   * @throws OrganizationNotFoundException when the organization was deactivated, or the caller
   *     removed, after the permission check
   * @throws InsufficientRoleException when the caller may not grant {@code role}, or may not revoke
   *     the address's open invitation that this one would replace
   * @throws InvitationAddressUnavailableException while a verified account with the address is
   *     being deleted
   * @throws AlreadyMemberException when an active user with the address is a member
   * @throws InvitationLimitReachedException when the organization holds the most pending
   *     invitations allowed (a replaced invitation is restored by the rollback)
   */
  @Transactional
  public CreatedInvitation create(UUID organizationId, String email, Role role) {
    Objects.requireNonNull(email, "email");
    Objects.requireNonNull(role, "role");
    actionLimiter.acquire(ConsoleAction.INVITATION_CREATE, organizationId);
    actionLimiter.acquire(ConsoleAction.INVITATION_EMAIL_USER, ConsoleContext.require().userId());
    invitations.lockAddress(InvitationAddressLock.key(email));
    Role actor = guard.lockForCaller(organizationId);
    if (!RoleChangePolicy.mayInvite(actor, role)) {
      throw new InsufficientRoleException();
    }
    if (invitations.deletionPendingFor(email)) {
      throw new InvitationAddressUnavailableException();
    }
    if (invitations.activeMemberWithAddress(organizationId, email)) {
      throw new AlreadyMemberException();
    }
    UUID actorId = ConsoleContext.require().userId();
    Optional<OpenInvitation> replaced = invitations.lockOpenForAddress(organizationId, email);
    if (replaced.isPresent()) {
      requireMayRevoke(actor, replaced.get());
      revokeLocked(organizationId, replaced.get(), actorId);
      // A resend: the old link stops working, and so do its waiting mails (Section 8.4)
      mail.cancel(organizationId, List.of(replaced.get().id()), CancelReason.TOKEN_REPLACED);
      audit.record(
          organizationId,
          null,
          AuditAction.INVITATION_REVOKED,
          AuditTargetType.INVITATION,
          replaced.get().id(),
          Map.of(ROLE, roleOf(replaced.get()), "reason", REPLACED));
    }
    if (invitations.countPending(organizationId)
        >= properties.invitations().maxPendingPerOrganization()) {
      throw new InvitationLimitReachedException();
    }
    // The address's recipient caps, counted under its advisory lock (Section 15, R6); the replaced
    // invitation's cancelled mails no longer count, its sent ones do
    Optional<Duration> wait = mail.recipientLimit(organizationId, email);
    if (wait.isPresent()) {
      throw new ConsoleRateLimitedException(
          (int) Math.min(Integer.MAX_VALUE, Math.max(1, wait.get().toSeconds())));
    }
    String token = tokens.generate();
    Invitation created =
        invitations.insert(
            UUID.randomUUID(),
            organizationId,
            email,
            role,
            InvitationTokens.hash(token),
            actorId,
            properties.invitations().ttl());
    audit.record(
        organizationId,
        null,
        AuditAction.INVITATION_CREATED,
        AuditTargetType.INVITATION,
        created.id(),
        Map.of(ROLE, role.databaseValue()));
    String organizationName =
        organizations
            .findActive(organizationId)
            .map(Organization::name)
            .orElseThrow(OrganizationNotFoundException::new);
    mail.queue(created, organizationName, token, InvitationTokens.hash(token));
    return new CreatedInvitation(created);
  }

  /**
   * One page of the organization's open invitations (pending and expired), newest first.
   *
   * @throws com.hookrelay.common.pagination.InvalidCursorException for a cursor of another
   *     organization or list, or a malformed one
   */
  public Page<Invitation> list(UUID organizationId, Integer limit, String cursor) {
    int size = PageLimits.limit(limit);
    String scope = KeysetCursor.scope(CURSOR_KIND, organizationId);
    TimeIdPosition before = cursor == null ? null : KeysetCursor.decodeTimeId(cursor, scope);
    List<Invitation> rows = invitations.page(organizationId, before, size + 1);
    if (rows.size() <= size) {
      return new Page<>(rows, null);
    }
    List<Invitation> items = rows.subList(0, size);
    Invitation last = items.getLast();
    return new Page<>(
        items, KeysetCursor.encode(new TimeIdPosition(last.createdAt(), last.id()), scope));
  }

  /**
   * The delivery state of the newest invitation email of each of {@code invitationIds} in the
   * organization ({@code docs/EMAIL_PLAN.md} Section 10.1); absent when there is none.
   */
  public Map<UUID, DeliveryState> deliveries(UUID organizationId, List<UUID> invitationIds) {
    return mail.deliveryStates(organizationId, invitationIds);
  }

  /**
   * Revokes an open invitation (H.2).
   *
   * @throws OrganizationNotFoundException when the organization was deactivated, or the caller
   *     removed, after the permission check
   * @throws InvitationNotFoundException when it is not an open invitation of the organization
   * @throws InsufficientRoleException when the caller may not revoke an invitation of its role
   */
  @Transactional
  public void revoke(UUID organizationId, UUID invitationId) {
    Role actor = guard.lockForCaller(organizationId);
    OpenInvitation open =
        invitations
            .lockOpen(organizationId, invitationId)
            .orElseThrow(InvitationNotFoundException::new);
    requireMayRevoke(actor, open);
    revokeLocked(organizationId, open, ConsoleContext.require().userId());
    mail.cancel(organizationId, List.of(invitationId), CancelReason.INVITATION_CLOSED);
    audit.record(
        organizationId,
        null,
        AuditAction.INVITATION_REVOKED,
        AuditTargetType.INVITATION,
        invitationId,
        Map.of(ROLE, roleOf(open)));
  }

  /**
   * Accepts the invitation of {@code token} for the console request's user (H.3): the user's {@code
   * invitation-accept} quota is charged and committed first, then the acceptance runs in a
   * transaction of its own. Sequential, not nested: a {@code REQUIRES_NEW} charge would hold the
   * accept transaction's connection and user-row lock while taking a second pool connection.
   *
   * @param token a token of the documented shape
   * @return the organization joined and the role granted; the same answer again for a repeat by the
   *     user who accepted it while that user is still a member
   * @throws ConsoleRateLimitedException when the user's acceptance quota is used; nothing else ran
   * @throws IllegalStateException inside a transaction (the charge must commit on its own)
   * @throws ConsoleUserInactiveException when the user is no longer active (under its row lock)
   * @throws EmailNotVerifiedException when the user's stored address is no longer verified
   * @throws InvitationInvalidException for an unknown, expired, revoked or someone else's
   *     invitation, one of a deactivated organization, one whose creator may no longer grant its
   *     role, or a repeat by a user who has left the organization since
   * @throws InvitationEmailMismatchException when the user's verified address is not the invited
   *     one
   * @throws AlreadyMemberException when the user is a member already
   * @throws MembershipLimitReachedException when the user holds the most memberships allowed
   */
  public AcceptedInvitation accept(UUID userId, String token) {
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(token, "token");
    actionLimiter.acquire(ConsoleAction.INVITATION_ACCEPT, userId);
    return Objects.requireNonNull(
        transactions.execute(status -> acceptInTransaction(userId, token)), "accepted");
  }

  /** H.3's transaction, after the committed charge. */
  private AcceptedInvitation acceptInTransaction(UUID userId, String token) {
    LockedUser user =
        invitations
            .lockUser(userId)
            .filter(locked -> locked.status() == UserStatus.ACTIVE)
            .orElseThrow(ConsoleUserInactiveException::new);
    if (!user.emailVerified() || user.emailNormalized() == null) {
      throw new EmailNotVerifiedException();
    }
    String tokenHash = InvitationTokens.hash(token);
    UUID organizationId =
        invitations.organizationOfToken(tokenHash).orElseThrow(InvitationInvalidException::new);
    if (!organizations.lockActive(organizationId)) {
      throw new InvitationInvalidException();
    }
    TokenInvitation invitation =
        invitations
            .lockByToken(organizationId, tokenHash)
            .orElseThrow(InvitationInvalidException::new);
    Organization organization =
        organizations.findActive(organizationId).orElseThrow(InvitationInvalidException::new);
    AcceptedInvitation accepted =
        new AcceptedInvitation(organizationId, organization.name(), invitation.role());
    if (userId.equals(invitation.acceptedByUserId())) {
      if (memberships.findRole(organizationId, userId).isEmpty()) {
        // Accepted, then removed or left: the repeat grants nothing and reports nothing.
        throw new InvitationInvalidException();
      }
      return accepted;
    }
    if (invitation.acceptedByUserId() != null || invitation.revoked() || invitation.expired()) {
      throw new InvitationInvalidException();
    }
    if (!creatorMayGrant(organizationId, invitation)) {
      throw new InvitationInvalidException();
    }
    if (!user.emailNormalized().equals(invitation.email())) {
      throw new InvitationEmailMismatchException();
    }
    if (memberships.findRole(organizationId, userId).isPresent()) {
      throw new AlreadyMemberException();
    }
    if (memberships.countActive(userId) >= properties.memberships().maxPerUser()) {
      throw new MembershipLimitReachedException();
    }
    memberships.insert(organizationId, userId, invitation.role(), invitation.createdByUserId());
    invitations.markAccepted(organizationId, invitation.id(), userId);
    // The reminder, if still waiting (Section 8.4)
    mail.cancel(organizationId, List.of(invitation.id()), CancelReason.INVITATION_CLOSED);
    Map<String, String> details = Map.of(ROLE, invitation.role().databaseValue());
    audit.record(
        organizationId,
        null,
        AuditAction.INVITATION_ACCEPTED,
        AuditTargetType.INVITATION,
        invitation.id(),
        details);
    audit.record(
        organizationId,
        null,
        AuditAction.MEMBERSHIP_ADDED,
        AuditTargetType.MEMBERSHIP,
        userId,
        details);
    // The owners and admins are told (docs/EMAIL_PLAN.md E4); never fails the acceptance
    security.memberJoined(organizationId, userId, invitation.role());
    return accepted;
  }

  /**
   * Whether the invitation's creator, as a member now (read under the organization lock), may still
   * grant its role. Removals, lowered roles and account deletions revoke what the creator may no
   * longer grant; this repeats the rule at acceptance (defense in depth).
   */
  private boolean creatorMayGrant(UUID organizationId, TokenInvitation invitation) {
    return memberships
        .findRole(organizationId, invitation.createdByUserId())
        .filter(creator -> RoleChangePolicy.mayInvite(creator, invitation.role()))
        .isPresent();
  }

  /**
   * H.2's rank rule on the invitation's current role, for a revocation and for the replacement of
   * H.1 alike: an owner may revoke any invitation, an admin only a developer or viewer invitation.
   *
   * @throws InsufficientRoleException otherwise, before anything changed
   */
  private static void requireMayRevoke(Role actor, OpenInvitation invitation) {
    if (!RoleChangePolicy.mayRemove(actor, invitation.role(), false)) {
      throw new InsufficientRoleException();
    }
  }

  /** Revokes an invitation whose row lock the transaction holds; it is open under that lock. */
  private void revokeLocked(UUID organizationId, OpenInvitation open, UUID actorId) {
    if (!invitations.revoke(organizationId, open.id(), actorId)) {
      throw new IllegalStateException("A locked open invitation was not revoked");
    }
  }

  private static String roleOf(OpenInvitation invitation) {
    return invitation.role().databaseValue();
  }

  /**
   * A new invitation. The accept link is no longer returned: it goes to the invitee by email only
   * ({@code docs/EMAIL_PLAN.md} D-E05, D-E20).
   *
   * @param invitation the invitation
   */
  public record CreatedInvitation(Invitation invitation) {

    @Override
    public String toString() {
      return "CreatedInvitation[invitation=" + invitation.id() + "]";
    }
  }

  /**
   * The outcome of an acceptance.
   *
   * @param organizationId the organization joined
   * @param organizationName its name
   * @param role the role granted
   */
  public record AcceptedInvitation(UUID organizationId, String organizationName, Role role) {}
}
