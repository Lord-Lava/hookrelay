package com.hookrelay.organization.application;

import java.io.Serial;

/**
 * The user already owns {@code hookrelay.console.organizations.max-owned-per-user} active
 * organizations (step A.3 of {@code docs/AUTH_PLAN.md}, H.1): 409 {@code
 * urn:hookrelay:problem:organization-limit-reached} with the fixed detail {@value #DETAIL} ({@code
 * ApiExceptionHandler}).
 */
public class OrganizationLimitReachedException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "Organization limit reached";

  @Serial private static final long serialVersionUID = 1L;

  public OrganizationLimitReachedException() {
    super(DETAIL);
  }
}
