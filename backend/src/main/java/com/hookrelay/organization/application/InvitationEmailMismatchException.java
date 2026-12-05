package com.hookrelay.organization.application;

import java.io.Serial;

/**
 * The accepting user's verified email is not the invited address ({@code docs/AUTH_PLAN.md} step
 * A.4, H.3 step 5); the invitation stays open. Answered 403 {@code
 * urn:hookrelay:problem:invitation-email-mismatch} with the fixed detail {@value #DETAIL} ({@code
 * ApiExceptionHandler}); neither address is named.
 */
public class InvitationEmailMismatchException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "This invitation is for a different email address.";

  @Serial private static final long serialVersionUID = 1L;

  public InvitationEmailMismatchException() {
    super(DETAIL);
  }
}
