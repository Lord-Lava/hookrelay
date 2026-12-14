package com.hookrelay.notification.infrastructure.resend;

import java.time.Duration;

/**
 * One answer of Resend, reduced to what classification needs ({@code docs/EMAIL_PLAN.md} Section
 * 7.3): never the message text of an error, which may echo the request.
 *
 * @param status the HTTP status
 * @param messageId the {@code id} of a 2xx body, or null
 * @param errorName the {@code name} of an error body, or null
 * @param retryAfter the {@code retry-after} header in whole seconds, or null when absent or invalid
 * @param bodyUnusable whether the body was cut off, oversized or not the expected JSON
 */
public record ResendResponse(
    int status, String messageId, String errorName, Duration retryAfter, boolean bodyUnusable) {

  /** Whether the status is 2xx. */
  public boolean successful() {
    return status >= 200 && status <= 299;
  }
}
