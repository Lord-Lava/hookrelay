package com.hookrelay.auth.apikey;

import java.io.Serial;

/**
 * The API key of a console route is not a key of the authorized project ({@code docs/AUTH_PLAN.md}
 * step A.5, H.4): unknown and another project's or organization's key answer alike, 404 {@code
 * about:blank} with the fixed detail {@value #DETAIL} ({@code ApiExceptionHandler}).
 */
public class ApiKeyNotFoundException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "API key not found";

  @Serial private static final long serialVersionUID = 1L;

  public ApiKeyNotFoundException() {
    super(DETAIL);
  }
}
