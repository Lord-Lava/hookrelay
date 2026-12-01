package com.hookrelay.delivery.application;

import java.io.Serial;

/**
 * The project used its replay quota for the current window ({@code hookrelay.replay.*}). Mapped to
 * {@code 429} with {@code Retry-After}.
 */
public class ReplayRateLimitedException extends RuntimeException {
  @Serial private static final long serialVersionUID = 1L;

  private final int retryAfterSeconds;

  /**
   * @param retryAfterSeconds seconds until the window ends, at least 1
   */
  public ReplayRateLimitedException(int retryAfterSeconds) {
    super("Project replay limit exceeded");
    if (retryAfterSeconds < 1) {
      throw new IllegalArgumentException("Retry-After must be at least one second");
    }
    this.retryAfterSeconds = retryAfterSeconds;
  }

  public int retryAfterSeconds() {
    return retryAfterSeconds;
  }
}
