package com.hookrelay.auth.apikey;

import java.io.Serial;

/**
 * The project already holds {@code hookrelay.console.api-keys.max-active-per-project} active keys
 * ({@code docs/AUTH_PLAN.md} step A.5, H.3): 409 {@code
 * urn:hookrelay:problem:api-key-limit-reached} with the fixed detail {@value #DETAIL} ({@code
 * ApiExceptionHandler}).
 */
public class ApiKeyLimitReachedException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "API key limit reached";

  @Serial private static final long serialVersionUID = 1L;

  public ApiKeyLimitReachedException() {
    super(DETAIL);
  }
}
