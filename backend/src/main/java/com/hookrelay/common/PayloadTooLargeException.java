package com.hookrelay.common;

import java.io.Serial;

/**
 * Request content that exceeds a configured size limit after it was read, for example serialized
 * event data. Mapped to {@code 413 Content Too Large} by {@code ApiExceptionHandler}. The request
 * body cap itself is enforced earlier, while reading, by {@link RequestBodySizeLimitFilter}.
 *
 * <p>The detail is sent to the client verbatim. It must be a fixed sentence or contain only
 * server-side constants such as the configured limit; never include request content.
 */
public class PayloadTooLargeException extends RuntimeException {
  @Serial private static final long serialVersionUID = 1L;

  /**
   * @param detail the client-safe problem detail
   */
  public PayloadTooLargeException(String detail) {
    super(detail);
  }
}
