package com.hookrelay.notification.application;

import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.notification.domain.EmailKind;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The send-time check of a claimed message ({@code docs/EMAIL_PLAN.md} Section 8.2, decision
 * D-E13): after the claim and before the provider call, whether the reason for the mail still holds
 * (the invitation is open with the same token, the organization is active, the recipient is still
 * eligible). It is the backstop of the transactional cancellation of Section 8.4 and covers
 * operator SQL. Declared here and implemented by the module that owns the facts, so {@code
 * notification} depends on no feature module.
 *
 * <p>No production instance runs without that implementation: with email enabled, start-up fails
 * unless the organization module's policy is the unique bean (D-E64). {@link #securityKindsOnly()}
 * is a fail-closed policy for tests of the notification module on its own: it allows security kinds
 * and refuses invitation kinds.
 */
@FunctionalInterface
public interface EmailSendPolicy {

  /**
   * Decides whether {@code message} may be sent now, with a few short read-only statements (the
   * organization's policy reads the invitation, or the recipient, the organization and the
   * membership; for a reminder also the recipient caps). They run outside any transaction, between
   * the claim and the provider call, so they must stay bounded: the lease is checked again after
   * them.
   */
  Decision decide(EmailSendContext message);

  /**
   * A fail-closed policy for tests without the organization module: invitation kinds are refused.
   */
  static EmailSendPolicy securityKindsOnly() {
    return message ->
        message.kind().invitation()
            ? new Decision.Refuse(CancelReason.INVITATION_CLOSED)
            : Decision.ALLOW;
  }

  /**
   * What the check may look at: identifiers, the address and the invitation token's hash; never the
   * content.
   */
  record EmailSendContext(
      UUID messageId,
      EmailKind kind,
      UUID organizationId,
      UUID recipientUserId,
      String recipientAddress,
      UUID subjectId,
      String subjectFingerprint,
      Instant now) {

    public EmailSendContext {
      Objects.requireNonNull(messageId, "messageId");
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(now, "now");
    }

    @Override
    public String toString() {
      return "EmailSendContext[messageId=" + messageId + ", kind=" + kind + "]";
    }
  }

  /** The decision. */
  sealed interface Decision {

    /** The shared allowing decision. */
    Allow ALLOW = new Allow();

    /** Send it. */
    record Allow() implements Decision {}

    /** Do not send it: cancel it with {@code reason}. */
    record Refuse(CancelReason reason) implements Decision {

      public Refuse {
        Objects.requireNonNull(reason, "reason");
      }
    }
  }
}
