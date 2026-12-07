package com.hookrelay.organization.application;

import java.io.Serial;

/**
 * The invitee is already a member of the organization ({@code docs/AUTH_PLAN.md} step A.4): an
 * invitation to the address of an active member (H.1), or an acceptance by a member (H.3 step 6).
 * Answered 409 {@code urn:hookrelay:problem:already-member} with the fixed detail {@value #DETAIL}
 * ({@code ApiExceptionHandler}).
 */
public class AlreadyMemberException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "The invitee is already a member of this organization.";

  @Serial private static final long serialVersionUID = 1L;

  public AlreadyMemberException() {
    super(DETAIL);
  }
}
