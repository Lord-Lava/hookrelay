package com.hookrelay.auth.console.api;

/**
 * The {@code 202} answer of {@code DELETE /v1/console/me} ({@code docs/openapi.yaml} schema {@code
 * AccountDeletionPending}; step A.7 of {@code docs/AUTH_PLAN.md}): the account is closed for the
 * console and its Keycloak deletion is retried by the offboarding job.
 *
 * @param status always {@value #DELETION_PENDING}
 */
public record AccountDeletionResponse(String status) {

  /** The only status of the answer. */
  public static final String DELETION_PENDING = "DELETION_PENDING";

  static AccountDeletionResponse pending() {
    return new AccountDeletionResponse(DELETION_PENDING);
  }
}
