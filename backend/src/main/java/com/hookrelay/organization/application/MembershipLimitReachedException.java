package com.hookrelay.organization.application;

import java.io.Serial;

/**
 * The user already holds {@code hookrelay.console.memberships.max-per-user} memberships of active
 * organizations (step A.3 of {@code docs/AUTH_PLAN.md}, H.1): 409 with the problem type of {@link
 * OrganizationLimitReachedException}, {@code urn:hookrelay:problem:organization-limit-reached},
 * reused, and the fixed detail {@value #DETAIL} ({@code ApiExceptionHandler}).
 */
public class MembershipLimitReachedException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "Membership limit reached";

  @Serial private static final long serialVersionUID = 1L;

  public MembershipLimitReachedException() {
    super(DETAIL);
  }
}
