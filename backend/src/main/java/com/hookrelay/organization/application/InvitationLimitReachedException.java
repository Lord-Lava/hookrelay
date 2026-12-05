package com.hookrelay.organization.application;

import java.io.Serial;

/**
 * The organization already holds {@code hookrelay.console.invitations.max-pending-per-organization}
 * pending invitations ({@code docs/AUTH_PLAN.md} step A.4, H.1). Answered 409 {@code about:blank}
 * with the fixed detail {@value #DETAIL} ({@code ApiExceptionHandler}).
 */
public class InvitationLimitReachedException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "Too many pending invitations";

  @Serial private static final long serialVersionUID = 1L;

  public InvitationLimitReachedException() {
    super(DETAIL);
  }
}
