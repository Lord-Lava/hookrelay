package com.hookrelay.organization.application;

import java.io.Serial;

/**
 * The invitation to revoke is not an open invitation of the organization: unknown, another
 * organization's, accepted or revoked already ({@code docs/AUTH_PLAN.md} step A.4, H.2). Answered
 * 404 {@code about:blank} with the fixed detail {@value #DETAIL}, like a member that is not one
 * ({@code ApiExceptionHandler}).
 */
public class InvitationNotFoundException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "Invitation not found";

  @Serial private static final long serialVersionUID = 1L;

  public InvitationNotFoundException() {
    super(DETAIL);
  }
}
