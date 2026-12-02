package com.hookrelay.delivery.application;

import java.io.Serial;

/**
 * The delivery's state does not allow the requested operation. Mapped to {@code 409}.
 *
 * <p>The detail is sent to the client verbatim: it must be a fixed sentence or contain only
 * server-side constants, never request content or identifiers.
 */
public class InvalidDeliveryStateException extends RuntimeException {
  @Serial private static final long serialVersionUID = 1L;

  /**
   * @param detail the client-safe problem detail
   */
  public InvalidDeliveryStateException(String detail) {
    super(detail);
  }
}
