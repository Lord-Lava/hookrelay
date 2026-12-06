package com.hookrelay.auth.keycloak;

import java.io.Serial;

/**
 * The Keycloak Admin REST API could not answer the question ({@code docs/AUTH_PLAN.md} step A.7,
 * H.2): the client is not configured, the connection failed or timed out, or Keycloak answered with
 * a status other than success or {@code 404} (a {@code 401} after the one token refresh included).
 * The caller fails closed: an account deletion stays {@code DELETION_PENDING} and is retried by
 * {@code UserOffboardingJob}. The message is a fixed phrase; it never holds a secret, a token or a
 * response body.
 */
public class KeycloakAdminUnavailableException extends RuntimeException {

  @Serial private static final long serialVersionUID = 1L;

  public KeycloakAdminUnavailableException(String reason) {
    super("Keycloak admin API unavailable: " + reason);
  }

  public KeycloakAdminUnavailableException(String reason, Throwable cause) {
    super("Keycloak admin API unavailable: " + reason, cause);
  }
}
