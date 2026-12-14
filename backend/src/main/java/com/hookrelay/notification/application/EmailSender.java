package com.hookrelay.notification.application;

/**
 * The provider port ({@code docs/EMAIL_PLAN.md} Section 5.2, decision D-E02): sends one message and
 * says what happened, in provider-neutral terms ({@link SendOutcome}). Implementations are the
 * Resend adapter ({@code infrastructure.resend}) and, for local development and tests only, the
 * capture sender ({@code infrastructure.capture}).
 *
 * <p>Contract: an implementation never runs inside a database transaction (AGENTS.md rule 9) and
 * throws {@link IllegalStateException} when called inside one; it never logs an address, a subject,
 * a body or a credential; and it answers every provider or network failure with a {@link
 * SendOutcome}, throwing only for a programming error.
 */
public interface EmailSender {

  /** The {@code email_messages.provider} value of messages this sender handles. */
  String provider();

  /**
   * Sends {@code email} once, with its idempotency key.
   *
   * @return what the provider answered, classified
   * @throws IllegalStateException inside a database transaction
   */
  SendOutcome send(OutgoingEmail email);
}
