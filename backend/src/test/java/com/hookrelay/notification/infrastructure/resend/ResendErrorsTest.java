package com.hookrelay.notification.infrastructure.resend;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.notification.application.EmailErrorCodes;
import com.hookrelay.notification.application.SendOutcome;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Unit tests of {@link ResendErrors}: the classification table of {@code docs/EMAIL_PLAN.md}
 * Section 7.3 (status first, then Resend's documented error name).
 */
class ResendErrorsTest {

  // ==================== THE TABLE ====================

  @ParameterizedTest(name = "{0} {1} -> {2} {3}")
  @CsvSource(
      delimiter = '|',
      nullValues = "-",
      textBlock =
          """
          200 | -                              | Accepted            | -
          201 | -                              | Accepted            | -
          401 | missing_api_key                | ProviderAuthFailure | PROVIDER_AUTH
          401 | validation_error               | ProviderAuthFailure | PROVIDER_AUTH
          401 | restricted_api_key             | ProviderAuthFailure | PROVIDER_AUTH
          403 | restricted_api_key             | ProviderAuthFailure | PROVIDER_AUTH
          403 | suspended_api_key              | ProviderAuthFailure | PROVIDER_AUTH
          403 | validation_error               | ProviderAuthFailure | PROVIDER_AUTH
          403 | -                              | ProviderAuthFailure | PROVIDER_AUTH
          408 | -                              | Retryable           | HTTP_408
          429 | rate_limit_exceeded            | RateLimited         | RATE_LIMITED
          429 | -                              | RateLimited         | RATE_LIMITED
          429 | daily_quota_exceeded           | QuotaExhausted      | DAILY_QUOTA_EXCEEDED
          429 | monthly_quota_exceeded         | QuotaExhausted      | MONTHLY_QUOTA_EXCEEDED
          409 | concurrent_idempotent_requests | ConcurrentRequest   | CONCURRENT_REQUEST
          409 | -                              | ConcurrentRequest   | CONCURRENT_REQUEST
          409 | invalid_idempotent_request     | Rejected            | IDEMPOTENCY_CONFLICT
          400 | validation_error               | Rejected            | VALIDATION_REJECTED
          400 | invalid_idempotency_key        | Rejected            | VALIDATION_REJECTED
          422 | missing_required_field         | Rejected            | VALIDATION_REJECTED
          404 | not_found                      | Rejected            | HTTP_4XX
          405 | method_not_allowed             | Rejected            | HTTP_4XX
          500 | application_error              | Retryable           | HTTP_5XX
          503 | service_unavailable            | Retryable           | HTTP_5XX
          503 | dns_lookup_failed              | Retryable           | HTTP_5XX
          502 | -                              | Retryable           | HTTP_5XX
          301 | -                              | Retryable           | HTTP_3XX
          """)
  void givenResendStatusAndName_whenClassified_thenOutcomeMatchesPlanTable(
      int status, String name, String outcome, String errorCode) {
    // Given
    ResendResponse response =
        new ResendResponse(status, status < 300 ? "id-1" : null, name, null, name == null);

    // When
    SendOutcome classified = ResendErrors.classify(response);

    // Then
    assertThat(classified.getClass().getSimpleName()).isEqualTo(outcome);
    assertThat(classified.errorCode()).isEqualTo(errorCode);
  }

  @ParameterizedTest
  @EnumSource(ResendExchange.Failure.class)
  void givenNoAnswer_whenClassified_thenCountedRetryWithItsCause(ResendExchange.Failure failure) {
    // When
    SendOutcome classified = ResendErrors.classify(new ResendExchange.Unanswered(failure));

    // Then
    assertThat(classified).isInstanceOf(SendOutcome.Retryable.class);
    assertThat(EmailErrorCodes.TRANSIENT).contains(classified.errorCode());
  }

  // ==================== DETAILS ====================

  @Test
  void givenRateLimitWithRetryAfter_whenClassified_thenRetryAfterKept() {
    // Given
    ResendResponse response =
        new ResendResponse(429, null, "rate_limit_exceeded", Duration.ofSeconds(7), false);

    // When
    SendOutcome classified = ResendErrors.classify(response);

    // Then
    assertThat(classified).isEqualTo(new SendOutcome.RateLimited(Duration.ofSeconds(7)));
  }

  @Test
  void givenQuotaExhaustion_whenClassified_thenWindowNamed() {
    // When
    SendOutcome daily =
        ResendErrors.classify(new ResendResponse(429, null, "daily_quota_exceeded", null, false));
    SendOutcome monthly =
        ResendErrors.classify(new ResendResponse(429, null, "monthly_quota_exceeded", null, false));

    // Then
    assertThat(daily).isEqualTo(new SendOutcome.QuotaExhausted(SendOutcome.QuotaWindow.DAY));
    assertThat(monthly).isEqualTo(new SendOutcome.QuotaExhausted(SendOutcome.QuotaWindow.MONTH));
  }

  @Test
  void givenAcceptedWithUnreadableBody_whenClassified_thenAcceptedWithoutId() {
    // When
    SendOutcome classified = ResendErrors.classify(new ResendResponse(200, null, null, null, true));

    // Then
    assertThat(classified).isEqualTo(new SendOutcome.Accepted(null));
  }

  @Test
  void givenUnauthorizedWithUnreadableBody_whenClassified_thenStillProviderAuth() {
    // When
    SendOutcome classified = ResendErrors.classify(new ResendResponse(401, null, null, null, true));

    // Then
    assertThat(classified).isEqualTo(new SendOutcome.ProviderAuthFailure(401));
  }
}
