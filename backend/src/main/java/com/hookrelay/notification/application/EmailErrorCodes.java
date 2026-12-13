package com.hookrelay.notification.application;

import java.util.Set;

/**
 * The bounded vocabulary of {@code email_messages.last_error_code} and of the {@code reason} tag of
 * the email meters ({@code docs/EMAIL_PLAN.md} Sections 7.1, 7.3 and 13.1). Every value matches the
 * column's check {@code ^[A-Z][A-Z0-9_]{2,47}$}; no value carries a provider's message text.
 */
public final class EmailErrorCodes {

  // ==================== PROVIDER ANSWERS ====================

  /** No connection (refused, unreachable, DNS failure). */
  public static final String CONNECTION_FAILED = "CONNECTION_FAILED";

  /** The TLS handshake or certificate check failed. */
  public static final String TLS_FAILURE = "TLS_FAILURE";

  /** The connection could not be set up in time; the request was not written. */
  public static final String CONNECT_TIMEOUT = "CONNECT_TIMEOUT";

  /** A response timeout after the request was written: the provider may have accepted it. */
  public static final String TIMEOUT = "TIMEOUT";

  /**
   * The connection broke after it was set up (reset, closed without an answer): the request may
   * have been written and accepted.
   */
  public static final String CONNECTION_LOST = "CONNECTION_LOST";

  /**
   * The request's total deadline passed before an answer; the request may have been written and
   * accepted.
   */
  public static final String TOTAL_DEADLINE_EXCEEDED = "TOTAL_DEADLINE_EXCEEDED";

  /** 408 Request Timeout. */
  public static final String HTTP_408 = "HTTP_408";

  /** A redirect, which is never followed. */
  public static final String HTTP_3XX = "HTTP_3XX";

  /** A server error. */
  public static final String HTTP_5XX = "HTTP_5XX";

  /** The provider's rate limit. */
  public static final String RATE_LIMITED = "RATE_LIMITED";

  /** Another request with the same idempotency key was in progress. */
  public static final String CONCURRENT_REQUEST = "CONCURRENT_REQUEST";

  /** The account's daily quota is used up. */
  public static final String DAILY_QUOTA_EXCEEDED = "DAILY_QUOTA_EXCEEDED";

  /** The account's monthly quota is used up. */
  public static final String MONTHLY_QUOTA_EXCEEDED = "MONTHLY_QUOTA_EXCEEDED";

  /** The credential or the sender identity was refused (401, 403). */
  public static final String PROVIDER_AUTH = "PROVIDER_AUTH";

  /** The request was refused as invalid (400, 422). */
  public static final String VALIDATION_REJECTED = "VALIDATION_REJECTED";

  /** The idempotency key was used before with another body. */
  public static final String IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT";

  /** Any other client error. */
  public static final String HTTP_4XX = "HTTP_4XX";

  /**
   * The dispatch loop met an unexpected exception while it processed a message (the policy check or
   * the sender); retried as a counted failure (review L5).
   */
  public static final String UNEXPECTED_FAILURE = "UNEXPECTED_FAILURE";

  /** Transient codes: retried with backoff. */
  public static final Set<String> TRANSIENT =
      Set.of(
          CONNECTION_FAILED,
          TLS_FAILURE,
          CONNECT_TIMEOUT,
          TIMEOUT,
          CONNECTION_LOST,
          TOTAL_DEADLINE_EXCEEDED,
          HTTP_408,
          HTTP_3XX,
          HTTP_5XX);

  /**
   * Transient codes whose request may have been accepted although no answer says so (core re-review
   * N1): the row's {@code outcome_unknown} is set and never cleared, because no later answer says
   * anything about that request. A FAILED or CANCELLED row with it counts against the sending
   * budget, and a waiting one is reserved like a SENDING row (D-E71).
   */
  public static final Set<String> OUTCOME_UNKNOWN =
      Set.of(TIMEOUT, CONNECTION_LOST, TOTAL_DEADLINE_EXCEEDED);

  /** Permanent codes: the message fails. */
  public static final Set<String> PERMANENT =
      Set.of(VALIDATION_REJECTED, IDEMPOTENCY_CONFLICT, HTTP_4XX);

  private EmailErrorCodes() {}
}
