package com.hookrelay.auth.console;

import java.io.Serial;

/**
 * A console request beyond its user's request window ({@link ConsoleRateLimiter}) or a limited
 * console action beyond its subject's quota ({@link ConsoleActionLimiter}): answered 429 {@code
 * urn:hookrelay:problem:console-rate-limited} with {@code Retry-After} and {@code Cache-Control:
 * no-store} ({@code ApiExceptionHandler}; {@code docs/AUTH_PLAN.md} step A.8). The detail is fixed
 * and names no user, organization, project or action.
 */
public class ConsoleRateLimitedException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "Console rate limit exceeded";

  @Serial private static final long serialVersionUID = 1L;

  private final int retryAfterSeconds;

  /**
   * @param retryAfterSeconds seconds until the window ends, at least 1
   */
  public ConsoleRateLimitedException(int retryAfterSeconds) {
    super(DETAIL);
    if (retryAfterSeconds < 1) {
      throw new IllegalArgumentException("Retry-After must be at least one second");
    }
    this.retryAfterSeconds = retryAfterSeconds;
  }

  /** The {@code Retry-After} value: seconds until the window ends, at least 1. */
  public int retryAfterSeconds() {
    return retryAfterSeconds;
  }
}
