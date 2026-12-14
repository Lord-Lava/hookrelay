package com.hookrelay.notification.domain;

import java.util.Locale;

/**
 * Why a message failed for good: its {@code last_error_code} ({@code docs/EMAIL_PLAN.md} Sections
 * 7.1 and 7.3). A failed message may or may not have reached the provider; it is never retried.
 */
public enum FailureReason {
  /** The provider refused the request permanently (a validation error or another 4xx). */
  PROVIDER_REJECTED,
  /**
   * The provider saw the idempotency key with another body; should be impossible (frozen envelope).
   */
  PROVIDER_IDEMPOTENCY_CONFLICT,
  /**
   * The message reached {@code retry.max-attempts} counted failures ({@code retry_step}: errors,
   * timeouts, unexpected failures, crashed attempts; rate limits and other uncounted outcomes do
   * not count, D-E66).
   */
  MAX_ATTEMPTS,
  /** The fixed deadline {@code expires_at} passed before a provider accepted the message. */
  EXPIRED,
  /** The stored content could not be decrypted (for example its key version was removed). */
  CONTENT_UNAVAILABLE;

  /** The value of the {@code reason} tag. */
  public String tagValue() {
    return name().toLowerCase(Locale.ROOT);
  }
}
