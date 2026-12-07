package com.hookrelay.common;

import java.io.Serial;

/**
 * A request that is well-formed HTTP but violates a validation rule the controller or application
 * service enforces. Mapped to {@code 400 Bad Request} by {@code ApiExceptionHandler}.
 *
 * <p>The detail is sent to the client verbatim. It must be a fixed sentence or contain only
 * server-side constants such as configured limits; never include request content, identifiers of
 * other tenants, secrets or internal state.
 */
public class InvalidRequestException extends RuntimeException {
  @Serial private static final long serialVersionUID = 1L;

  /**
   * @param detail the client-safe problem detail
   */
  public InvalidRequestException(String detail) {
    super(detail);
  }
}
