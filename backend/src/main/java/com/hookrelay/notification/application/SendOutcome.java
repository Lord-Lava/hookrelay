package com.hookrelay.notification.application;

import java.time.Duration;
import java.util.Objects;

/**
 * What one provider request ended with, in provider-neutral terms ({@code docs/EMAIL_PLAN.md}
 * Sections 7.3 and 7.5, decisions D-E36 and D-E44): the adapter maps its provider's answers to
 * these values, and the dispatch loop alone decides what each means for the message and the loop.
 * No value depends on a provider plan's limits.
 */
public sealed interface SendOutcome {

  /** The bounded code written to {@code email_messages.last_error_code}, or null for success. */
  String errorCode();

  /**
   * The provider accepted the message. The provider's message ID may be missing when its answer
   * could not be read; the message is sent either way and never retried (review M6).
   *
   * @param providerMessageId the provider's ID of the message, at most 128 characters, or null
   */
  record Accepted(String providerMessageId) implements SendOutcome {

    @Override
    public String errorCode() {
      return null;
    }
  }

  /**
   * A transient failure that counts towards the backoff: no answer (connection, TLS, timeout), 408,
   * 3xx or 5xx.
   *
   * @param errorCode one of the transient codes of {@link EmailErrorCodes}
   */
  record Retryable(String errorCode) implements SendOutcome {

    public Retryable {
      Objects.requireNonNull(errorCode, "errorCode");
    }
  }

  /**
   * The provider's rate limit (a short wait, not counted towards the backoff).
   *
   * @param retryAfter the provider's {@code retry-after}, or null when it gave none
   */
  record RateLimited(Duration retryAfter) implements SendOutcome {

    @Override
    public String errorCode() {
      return EmailErrorCodes.RATE_LIMITED;
    }
  }

  /** Another request with the same idempotency key is in progress (not counted). */
  record ConcurrentRequest() implements SendOutcome {

    @Override
    public String errorCode() {
      return EmailErrorCodes.CONCURRENT_REQUEST;
    }
  }

  /**
   * The provider account's sending quota is used up for a window: the loop holds instance-wide and
   * releases the message unchanged (decision D-E36).
   *
   * @param window which quota window is exhausted
   */
  record QuotaExhausted(QuotaWindow window) implements SendOutcome {

    public QuotaExhausted {
      Objects.requireNonNull(window, "window");
    }

    @Override
    public String errorCode() {
      return window == QuotaWindow.DAY
          ? EmailErrorCodes.DAILY_QUOTA_EXCEEDED
          : EmailErrorCodes.MONTHLY_QUOTA_EXCEEDED;
    }
  }

  /**
   * The provider refused the credential or the sender identity (401, 403): the loop pauses
   * instance-wide and releases the message unchanged (review M1).
   *
   * @param status the HTTP status, for the log
   */
  record ProviderAuthFailure(int status) implements SendOutcome {

    @Override
    public String errorCode() {
      return EmailErrorCodes.PROVIDER_AUTH;
    }
  }

  /**
   * The provider refused this message for good (400, 422, other 4xx, or a conflicting reuse of the
   * idempotency key).
   *
   * @param errorCode one of the permanent codes of {@link EmailErrorCodes}
   */
  record Rejected(String errorCode) implements SendOutcome {

    public Rejected {
      Objects.requireNonNull(errorCode, "errorCode");
    }
  }

  /** The window of an exhausted quota. */
  enum QuotaWindow {
    /** A daily quota, reset at the start of the next UTC day. */
    DAY,
    /** A monthly quota, reset at a date the provider does not expose. */
    MONTH
  }
}
