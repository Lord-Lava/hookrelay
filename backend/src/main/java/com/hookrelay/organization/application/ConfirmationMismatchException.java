package com.hookrelay.organization.application;

import java.io.Serial;

/**
 * The deactivation's {@code confirmName} is missing or is not the organization's current name
 * (exact, after trimming; {@code docs/AUTH_PLAN.md} step A.7, F and H.3): 400 {@code about:blank}
 * with the fixed detail {@value #DETAIL} ({@code ApiExceptionHandler}), nothing changed. The detail
 * never echoes the name.
 */
public class ConfirmationMismatchException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "The confirmation does not match the organization name";

  @Serial private static final long serialVersionUID = 1L;

  public ConfirmationMismatchException() {
    super(DETAIL);
  }
}
