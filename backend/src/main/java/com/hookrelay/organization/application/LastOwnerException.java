package com.hookrelay.organization.application;

import java.io.Serial;

/**
 * The change would leave an active organization without an owner (decision D-A10, step A.3 of
 * {@code docs/AUTH_PLAN.md}): 409 {@code urn:hookrelay:problem:last-owner} with the fixed detail
 * {@value #DETAIL} ({@code ApiExceptionHandler}, which gives a commit refused by the deferred
 * trigger {@code ck_organization_has_owner} the same answer).
 */
public class LastOwnerException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "An organization must keep at least one owner.";

  @Serial private static final long serialVersionUID = 1L;

  public LastOwnerException() {
    super(DETAIL);
  }
}
