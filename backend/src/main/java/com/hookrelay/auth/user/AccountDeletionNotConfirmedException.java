package com.hookrelay.auth.user;

import java.io.Serial;

/**
 * {@code DELETE /v1/console/me} without the exact confirmation header {@code X-Confirm-Delete:
 * delete-my-account} ({@code docs/AUTH_PLAN.md} step A.7, F and I): 400 {@code about:blank} with
 * the fixed detail {@value #DETAIL}, nothing changed. The header protects against a forged or
 * accidental call from the backend-for-frontend.
 */
public class AccountDeletionNotConfirmedException extends RuntimeException {

  /** The header that confirms a deletion. */
  public static final String HEADER = "X-Confirm-Delete";

  /** Its only accepted value. */
  public static final String VALUE = "delete-my-account";

  /** The fixed detail. */
  public static final String DETAIL =
      "The X-Confirm-Delete header must be delete-my-account to delete the account.";

  @Serial private static final long serialVersionUID = 1L;

  public AccountDeletionNotConfirmedException() {
    super(DETAIL);
  }
}
