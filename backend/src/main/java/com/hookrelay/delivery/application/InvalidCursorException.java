package com.hookrelay.delivery.application;

import com.hookrelay.common.InvalidRequestException;
import java.io.Serial;

/**
 * A {@code cursor} query parameter that {@link KeysetCursor} cannot accept: malformed, altered, or
 * issued for another project, another filter set or another resource. Mapped to {@code 400} like
 * every {@link InvalidRequestException}; the detail is one fixed sentence whatever the reason, so
 * it reveals nothing about the cursor or about other tenants.
 */
public class InvalidCursorException extends InvalidRequestException {
  @Serial private static final long serialVersionUID = 1L;

  static final String DETAIL = "Invalid cursor";

  public InvalidCursorException() {
    super(DETAIL);
  }
}
