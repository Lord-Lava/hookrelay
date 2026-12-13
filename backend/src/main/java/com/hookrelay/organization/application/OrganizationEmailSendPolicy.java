package com.hookrelay.organization.application;

import com.hookrelay.auth.user.UserStatus;
import com.hookrelay.notification.application.EmailNotificationService;
import com.hookrelay.notification.application.EmailSendPolicy;
import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.organization.repository.EmailEligibilityRepository;
import com.hookrelay.organization.repository.EmailEligibilityRepository.Recipient;
import java.util.Objects;
import java.util.Optional;

/**
 * The send-time check of every claimed message ({@code docs/EMAIL_PLAN.md} Section 8.2, decisions
 * D-E13 and D-E64): the backstop of the transactional cancellation of Section 8.4, which also
 * catches operator SQL. Its reads run outside any transaction, between the claim and the provider
 * call, and narrow but cannot close the race with a change that commits during the call (such an
 * invitation link answers the uniform 404).
 *
 * <ul>
 *   <li>Invitation kinds: the invitation is open, unexpired, of an active organization, and still
 *       holds the token whose hash the message carries ({@code INVITATION_CLOSED}, {@code
 *       TOKEN_REPLACED}). A reminder must also stay within the address's recipient caps, counting
 *       itself as the next mail ({@code RECIPIENT_LIMIT}, R6, D-E47).
 *   <li>User-addressed kinds: the recipient is active, verified, unconflicted, and its stored
 *       address is still the message's ({@code RECIPIENT_INELIGIBLE}); the account-deletion notice
 *       goes to a user in any state.
 *   <li>Organization-scoped kinds other than {@code ORGANIZATION_DEACTIVATED}: the organization is
 *       active ({@code ORGANIZATION_DEACTIVATED}), and the recipient is still a member ({@code
 *       RECIPIENT_INELIGIBLE}, features review M2), except the removed user's own {@code
 *       MEMBER_REMOVED} notice (its subject is its recipient).
 * </ul>
 */
public class OrganizationEmailSendPolicy implements EmailSendPolicy {

  private final EmailEligibilityRepository eligibility;
  private final EmailNotificationService emails;

  public OrganizationEmailSendPolicy(
      EmailEligibilityRepository eligibility, EmailNotificationService emails) {
    this.eligibility = Objects.requireNonNull(eligibility, "eligibility");
    this.emails = Objects.requireNonNull(emails, "emails");
  }

  @Override
  public Decision decide(EmailSendContext message) {
    EmailKind kind = message.kind();
    if (kind.invitation()) {
      return invitation(message);
    }
    if (message.recipientUserId() == null || !eligible(message)) {
      return new Decision.Refuse(CancelReason.RECIPIENT_INELIGIBLE);
    }
    if (!kind.organizationScoped() || kind == EmailKind.ORGANIZATION_DEACTIVATED) {
      return Decision.ALLOW;
    }
    if (!eligibility.organizationActive(message.organizationId())) {
      return new Decision.Refuse(CancelReason.ORGANIZATION_DEACTIVATED);
    }
    if (!ownRemovalNotice(message)
        && !eligibility.member(message.organizationId(), message.recipientUserId())) {
      return new Decision.Refuse(CancelReason.RECIPIENT_INELIGIBLE);
    }
    return Decision.ALLOW;
  }

  /** The removed user's copy of {@code MEMBER_REMOVED}: its subject is its recipient. */
  private static boolean ownRemovalNotice(EmailSendContext message) {
    return message.kind() == EmailKind.MEMBER_REMOVED
        && message.recipientUserId().equals(message.subjectId());
  }

  private Decision invitation(EmailSendContext message) {
    if (message.organizationId() == null
        || message.subjectId() == null
        || message.subjectFingerprint() == null) {
      return new Decision.Refuse(CancelReason.INVITATION_CLOSED);
    }
    Optional<Boolean> sameToken =
        eligibility.openInvitationHasToken(
            message.organizationId(),
            message.subjectId(),
            message.subjectFingerprint(),
            message.now());
    if (sameToken.isEmpty()) {
      return new Decision.Refuse(CancelReason.INVITATION_CLOSED);
    }
    if (!sameToken.get()) {
      return new Decision.Refuse(CancelReason.TOKEN_REPLACED);
    }
    if (message.kind() == EmailKind.INVITATION_REMINDER
        && message.recipientAddress() != null
        && emails
            .invitationRecipientLimit(
                message.recipientAddress(), message.organizationId(), message.messageId())
            .isPresent()) {
      return new Decision.Refuse(CancelReason.RECIPIENT_LIMIT);
    }
    return Decision.ALLOW;
  }

  private boolean eligible(EmailSendContext message) {
    Optional<Recipient> recipient = eligibility.recipient(message.recipientUserId());
    if (recipient.isEmpty()) {
      return false;
    }
    if (message.kind() == EmailKind.ACCOUNT_DELETION_REQUESTED) {
      return true;
    }
    Recipient user = recipient.get();
    return user.status() == UserStatus.ACTIVE
        && user.emailVerified()
        && !user.emailClaimsConflicted()
        && user.emailNormalized() != null
        && user.emailNormalized().equals(message.recipientAddress());
  }
}
