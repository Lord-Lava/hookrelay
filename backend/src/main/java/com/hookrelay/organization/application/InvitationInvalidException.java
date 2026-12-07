package com.hookrelay.organization.application;

import java.io.Serial;

/**
 * The invitation token cannot be accepted: it is unknown, expired, revoked, accepted by another
 * user, or its organization is deactivated ({@code docs/AUTH_PLAN.md} step A.4, H.3). One answer
 * for every invalid state, so a token discloses nothing about why it fails: 404 {@code
 * urn:hookrelay:problem:invitation-invalid} with the fixed detail {@value #DETAIL} ({@code
 * ApiExceptionHandler}).
 */
public class InvitationInvalidException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "This invitation is not valid.";

  @Serial private static final long serialVersionUID = 1L;

  public InvitationInvalidException() {
    super(DETAIL);
  }
}
