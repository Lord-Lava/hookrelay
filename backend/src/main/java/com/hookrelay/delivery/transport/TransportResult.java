package com.hookrelay.delivery.transport;

import com.hookrelay.delivery.domain.AttemptOutcome;
import java.time.Instant;

/**
 * Result of one webhook delivery attempt.
 *
 * <p>{@link SsrfSafeWebhookTransport} returns it when an HTTP response arrived. The delivery worker
 * also builds one, with status code {@code 0} and no body, from a classified {@link
 * TransportException}. The transport reads and holds at most {@link
 * WebhookTransportProperties#maxResponseBodyBytes()} bytes of a response body, as received (never
 * decoded), and aborts the exchange without reading the rest of a longer one. Nothing downstream
 * uses the body: the delivery worker neither stores nor logs it, the attempts table refuses one
 * ({@code ck_attempt_response} of migration V10) and no API returns one.
 *
 * @param statusCode HTTP status code, or {@code 0} when no response was received
 * @param body the response body as read, cut at the byte cap and then marked {@code [truncated]},
 *     or {@code null} when none was read
 * @param sentAt instant the request was handed to the HTTP client (before connect and TLS)
 * @param outcome attempt outcome; for a response it follows the status code
 * @param durationMs for a response, milliseconds from {@code sentAt} until the status line and
 *     headers arrived (time to headers; the bounded body read is not included); for a transport
 *     failure, the time until the failure
 * @param errorCode reason code matching {@code [A-Z0-9_]{1,80}}. For a response: {@link
 *     #errorCodeOf(int)} ({@code null} for 2xx), {@link #RESPONSE_READ_FAILED} when the body could
 *     not be read, or {@code TOTAL_DEADLINE_EXCEEDED} when the total deadline expired during the
 *     body read. For a transport failure: the {@link TransportException#failureCategory()}
 * @param retryAt retry hint parsed from {@code Retry-After} for retryable responses (delay-seconds
 *     counted from the receipt of the response, RFC 9110 section 10.2.3), or {@code null}. It comes
 *     from the headers, so it is kept when the body read fails or outlasts the deadline
 */
public record TransportResult(
    int statusCode,
    String body,
    Instant sentAt,
    AttemptOutcome outcome,
    Long durationMs,
    String errorCode,
    Instant retryAt) {

  /** Error code of a 3xx response: redirects are never followed (permanent). */
  public static final String HTTP_3XX = "HTTP_3XX";

  /**
   * Error code of every other non-2xx status outside 408, 429 and 5xx, normally a 4xx (permanent).
   */
  public static final String HTTP_4XX = "HTTP_4XX";

  /** Error code of a 408 Request Timeout response (retryable). */
  public static final String HTTP_408 = "HTTP_408";

  /** Error code of a 429 Too Many Requests response (retryable). */
  public static final String HTTP_429 = "HTTP_429";

  /** Error code of a 5xx response (retryable). */
  public static final String HTTP_5XX = "HTTP_5XX";

  /**
   * Error code of a response whose body could not be read; the outcome stays the status-derived
   * one.
   */
  public static final String RESPONSE_READ_FAILED = "RESPONSE_READ_FAILED";

  /** 2xx succeeds; 408, 429 and 5xx are retryable; every other status is permanent. */
  public static AttemptOutcome outcomeOf(int statusCode) {
    if (statusCode >= 200 && statusCode < 300) {
      return AttemptOutcome.SUCCEEDED;
    }
    if (statusCode == 408 || statusCode == 429 || (statusCode >= 500 && statusCode < 600)) {
      return AttemptOutcome.RETRYABLE_FAILURE;
    }
    return AttemptOutcome.PERMANENT_FAILURE;
  }

  /**
   * Reason code for an HTTP response: {@code null} for 2xx; redirects are never followed, so 3xx is
   * {@link #HTTP_3XX}; any other non-2xx status outside 408, 429 and 5xx is {@link #HTTP_4XX}.
   */
  public static String errorCodeOf(int statusCode) {
    if (statusCode >= 200 && statusCode < 300) {
      return null;
    }
    if (statusCode == 408) {
      return HTTP_408;
    }
    if (statusCode == 429) {
      return HTTP_429;
    }
    if (statusCode >= 500 && statusCode < 600) {
      return HTTP_5XX;
    }
    if (statusCode >= 300 && statusCode < 400) {
      return HTTP_3XX;
    }
    return HTTP_4XX;
  }
}
