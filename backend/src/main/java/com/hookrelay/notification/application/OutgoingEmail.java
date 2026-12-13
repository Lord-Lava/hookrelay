package com.hookrelay.notification.application;

import com.hookrelay.notification.domain.EmailEnvelope;
import java.util.Objects;
import java.util.UUID;

/**
 * One provider request: the message's ID and its frozen envelope ({@code docs/EMAIL_PLAN.md}
 * Section 7.4). The ID is the request's idempotency key, so every attempt of one message carries
 * the same key and the same envelope (decision D-E38).
 *
 * @param messageId the {@code email_messages.id}
 * @param envelope the rendered message
 */
public record OutgoingEmail(UUID messageId, EmailEnvelope envelope) {

  public OutgoingEmail {
    Objects.requireNonNull(messageId, "messageId");
    Objects.requireNonNull(envelope, "envelope");
  }

  /** The idempotency key of every attempt: the message ID in its canonical form. */
  public String idempotencyKey() {
    return messageId.toString();
  }

  @Override
  public String toString() {
    return "OutgoingEmail[messageId=" + messageId + "]";
  }
}
