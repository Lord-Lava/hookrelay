package com.hookrelay.notification.infrastructure.resend;

import com.hookrelay.notification.application.EmailSender;
import com.hookrelay.notification.application.OutgoingEmail;
import com.hookrelay.notification.application.SendOutcome;
import java.io.IOException;
import java.util.Objects;

/**
 * The Resend adapter of the {@link EmailSender} port ({@code docs/EMAIL_PLAN.md} Section 5.2,
 * decision D-E02): one {@code POST /emails} per attempt, with the message ID as the {@code
 * Idempotency-Key} and the body built from the frozen envelope, then Resend's answer classified by
 * {@link ResendErrors}. Every provider-specific fact (paths, headers, error names) stays in this
 * package. Closing it closes the client's connection pool (Spring calls {@link #close()} at
 * shutdown).
 */
public final class ResendEmailSender implements EmailSender, AutoCloseable {

  /** The {@code email_messages.provider} value of this adapter. */
  public static final String PROVIDER = "resend";

  private final ResendClient client;

  public ResendEmailSender(ResendClient client) {
    this.client = Objects.requireNonNull(client, "client");
  }

  @Override
  public String provider() {
    return PROVIDER;
  }

  @Override
  public SendOutcome send(OutgoingEmail email) {
    byte[] body = ResendSendRequest.of(email.envelope()).bytes();
    return ResendErrors.classify(client.send(body, email.idempotencyKey()));
  }

  @Override
  public void close() throws IOException {
    client.close();
  }
}
