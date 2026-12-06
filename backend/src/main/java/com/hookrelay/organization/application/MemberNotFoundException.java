package com.hookrelay.organization.application;

import java.io.Serial;

/**
 * The user named in the path is not a member of the authorized organization ({@code
 * docs/AUTH_PLAN.md} step A.3, H.3): 404 {@code about:blank} with the fixed detail {@value
 * #DETAIL}, also for a removal, so a mistyped ID is visible ({@code ApiExceptionHandler}).
 */
public class MemberNotFoundException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "Member not found";

  @Serial private static final long serialVersionUID = 1L;

  public MemberNotFoundException() {
    super(DETAIL);
  }
}
