package com.hookrelay.delivery.application;

import java.io.Serial;

/**
 * The {@code Idempotency-Key} was already used for this delivery with a different request
 * fingerprint (a different {@code reason}). Mapped to {@code 409}; nothing is written.
 */
public class ReplayKeyConflictException extends RuntimeException {
  @Serial private static final long serialVersionUID = 1L;

  public ReplayKeyConflictException() {
    super("Idempotency-Key was already used to replay this delivery with a different request");
  }
}
