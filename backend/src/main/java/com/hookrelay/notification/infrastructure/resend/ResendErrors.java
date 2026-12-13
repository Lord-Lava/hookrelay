package com.hookrelay.notification.infrastructure.resend;

import com.hookrelay.notification.application.EmailErrorCodes;
import com.hookrelay.notification.application.SendOutcome;

/**
 * Maps Resend's answers to provider-neutral {@link SendOutcome}s ({@code docs/EMAIL_PLAN.md}
 * Section 7.3, decisions D-E09, D-E36, D-E49): the **status first**, then Resend's documented error
 * {@code name} where the status alone is ambiguous (429, 409). An answer whose body could not be
 * read is classified by its status with the name unknown. The names are Resend's, verified on
 * 2026-12-12 at https://resend.com/docs/api-reference/errors.
 */
final class ResendErrors {

  static final String RATE_LIMIT_EXCEEDED = "rate_limit_exceeded";
  static final String DAILY_QUOTA_EXCEEDED = "daily_quota_exceeded";
  static final String MONTHLY_QUOTA_EXCEEDED = "monthly_quota_exceeded";
  static final String CONCURRENT_IDEMPOTENT_REQUESTS = "concurrent_idempotent_requests";
  static final String INVALID_IDEMPOTENT_REQUEST = "invalid_idempotent_request";

  private ResendErrors() {}

  /** The outcome of an exchange. */
  static SendOutcome classify(ResendExchange exchange) {
    return switch (exchange) {
      case ResendExchange.Answered answered -> classify(answered.response());
      case ResendExchange.Unanswered unanswered -> unanswered(unanswered.failure());
    };
  }

  /** The outcome of an answer. */
  static SendOutcome classify(ResendResponse response) {
    int status = response.status();
    if (response.successful()) {
      return new SendOutcome.Accepted(response.messageId());
    }
    String name = response.errorName();
    return switch (status) {
      case 401, 403 -> new SendOutcome.ProviderAuthFailure(status);
      case 408 -> new SendOutcome.Retryable(EmailErrorCodes.HTTP_408);
      case 429 -> quotaOrRate(name, response);
      case 409 ->
          INVALID_IDEMPOTENT_REQUEST.equals(name)
              ? new SendOutcome.Rejected(EmailErrorCodes.IDEMPOTENCY_CONFLICT)
              : new SendOutcome.ConcurrentRequest();
      case 400, 422 -> new SendOutcome.Rejected(EmailErrorCodes.VALIDATION_REJECTED);
      default -> byStatusClass(status);
    };
  }

  private static SendOutcome quotaOrRate(String name, ResendResponse response) {
    if (DAILY_QUOTA_EXCEEDED.equals(name)) {
      return new SendOutcome.QuotaExhausted(SendOutcome.QuotaWindow.DAY);
    }
    if (MONTHLY_QUOTA_EXCEEDED.equals(name)) {
      return new SendOutcome.QuotaExhausted(SendOutcome.QuotaWindow.MONTH);
    }
    // rate_limit_exceeded, and any 429 whose name is unknown: a short wait.
    return new SendOutcome.RateLimited(response.retryAfter());
  }

  private static SendOutcome byStatusClass(int status) {
    if (status >= 500 && status <= 599) {
      return new SendOutcome.Retryable(EmailErrorCodes.HTTP_5XX);
    }
    if (status >= 300 && status <= 399) {
      return new SendOutcome.Retryable(EmailErrorCodes.HTTP_3XX);
    }
    if (status >= 400 && status <= 499) {
      return new SendOutcome.Rejected(EmailErrorCodes.HTTP_4XX);
    }
    // 1xx or a status outside HTTP's range: no usable answer.
    return new SendOutcome.Retryable(EmailErrorCodes.CONNECTION_FAILED);
  }

  private static SendOutcome unanswered(ResendExchange.Failure failure) {
    return new SendOutcome.Retryable(
        switch (failure) {
          case CONNECTION -> EmailErrorCodes.CONNECTION_FAILED;
          case TLS -> EmailErrorCodes.TLS_FAILURE;
          case CONNECT_TIMEOUT -> EmailErrorCodes.CONNECT_TIMEOUT;
          case TIMEOUT -> EmailErrorCodes.TIMEOUT;
          case CONNECTION_LOST -> EmailErrorCodes.CONNECTION_LOST;
          case DEADLINE -> EmailErrorCodes.TOTAL_DEADLINE_EXCEEDED;
        });
  }
}
