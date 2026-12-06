package com.hookrelay.organization.application;

import java.io.Serial;

/**
 * The organization does not exist, is deactivated, or the caller is not a member: one answer for
 * all three, so a guessed ID discloses nothing ({@code docs/AUTH_PLAN.md} step A.3, F). Answered
 * 404 {@code about:blank} with the fixed detail {@value #DETAIL} ({@code ApiExceptionHandler}).
 */
public class OrganizationNotFoundException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "Organization not found";

  @Serial private static final long serialVersionUID = 1L;

  public OrganizationNotFoundException() {
    super(DETAIL);
  }
}
