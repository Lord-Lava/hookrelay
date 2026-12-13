package com.hookrelay.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Unit tests of {@link EmailRetryPolicy} ({@code docs/EMAIL_PLAN.md} Sections 7.3 and 7.5) with the
 * default settings and controlled randomness.
 */
class EmailRetryPolicyTest {

  private static final Instant NOW = Instant.parse("2026-12-14T10:15:30Z");

  private final NotificationEmailProperties.Retry retry =
      new NotificationEmailProperties.Retry(null, null, null, null, null);
  private final NotificationEmailProperties.Holds holds =
      new NotificationEmailProperties.Holds(null, null, null);

  // ==================== BACKOFF TESTS ====================

  @ParameterizedTest(name = "failure {0}: step {1} s")
  @CsvSource({"1, 30", "2, 60", "3, 120", "6, 960", "7, 1920", "8, 3600", "30, 3600", "1000, 3600"})
  void givenRetrySteps_whenBackoffComputed_thenWithinJitterBoundsAndCapped(
      int failures, long stepSeconds) {
    // Given: the smallest and the largest draw of the jitter
    EmailRetryPolicy smallest = new EmailRetryPolicy(retry, holds, fixed(0));
    EmailRetryPolicy largest = new EmailRetryPolicy(retry, holds, fixed(Long.MAX_VALUE));

    // When
    Instant earliest = smallest.afterCountedFailure(failures, NOW);
    Instant latest = largest.afterCountedFailure(failures, NOW);

    // Then: uniform over [step / 2, step x 3 / 2]
    assertThat(Duration.between(NOW, earliest)).isEqualTo(Duration.ofMillis(stepSeconds * 500));
    assertThat(Duration.between(NOW, latest)).isEqualTo(Duration.ofMillis(stepSeconds * 1500));
  }

  @Test
  void givenDefaults_whenStepsFittedIntoMaxAge_thenBelowMaxAttempts() {
    // When
    int attempts = retry.attemptsWithinMaxAge();

    // Then: max-age governs (D-E09)
    assertThat(attempts).isEqualTo(29);
    EmailRetryPolicy policy = new EmailRetryPolicy(retry, holds, fixed(0));
    assertThat(policy.countedFailuresExhausted(attempts)).isFalse();
    assertThat(policy.countedFailuresExhausted(39)).isFalse();
    assertThat(policy.countedFailuresExhausted(40)).isTrue();
  }

  // ==================== RATE LIMIT AND CONCURRENT REQUEST TESTS ====================

  @ParameterizedTest(name = "retry-after {0} s -> {1} s")
  @CsvSource({"0, 1", "1, 1", "30, 30", "3599, 3599", "3600, 3600", "3601, 3600", "86400, 3600"})
  void givenRetryAfterAboveMax_whenComputed_thenClamped(long retryAfterSeconds, long expected) {
    // Given
    EmailRetryPolicy policy = new EmailRetryPolicy(retry, holds, fixed(0));

    // When
    Instant due = policy.afterRateLimit(Duration.ofSeconds(retryAfterSeconds), NOW);

    // Then: within [1 s, max-retry-after (1 h)]
    assertThat(Duration.between(NOW, due)).isEqualTo(Duration.ofSeconds(expected));
  }

  @Test
  void givenRateLimitWithoutRetryAfter_whenComputed_thenOneSecondPlusJitter() {
    // When
    Instant earliest = new EmailRetryPolicy(retry, holds, fixed(0)).afterRateLimit(null, NOW);
    Instant latest =
        new EmailRetryPolicy(retry, holds, fixed(Long.MAX_VALUE)).afterRateLimit(null, NOW);

    // Then
    assertThat(Duration.between(NOW, earliest)).isEqualTo(Duration.ofSeconds(1));
    assertThat(Duration.between(NOW, latest)).isEqualTo(Duration.ofSeconds(2));
  }

  @Test
  void givenConcurrentRequest_whenComputed_thenFiveSecondsPlusJitter() {
    // When
    Instant earliest = new EmailRetryPolicy(retry, holds, fixed(0)).afterConcurrentRequest(NOW);
    Instant latest =
        new EmailRetryPolicy(retry, holds, fixed(Long.MAX_VALUE)).afterConcurrentRequest(NOW);

    // Then
    assertThat(Duration.between(NOW, earliest)).isEqualTo(Duration.ofSeconds(5));
    assertThat(Duration.between(NOW, latest)).isEqualTo(Duration.ofSeconds(10));
  }

  // ==================== HOLD TESTS ====================

  @ParameterizedTest(name = "{0} -> {1}")
  @CsvSource({
    "2026-12-14T10:15:30Z, 2026-12-15T00:00:00Z",
    "2026-12-14T23:59:59.999Z, 2026-12-15T00:00:00Z",
    "2026-12-31T00:00:00Z, 2027-01-01T00:00:00Z"
  })
  void givenDailyQuota_whenComputed_thenNextUtcMidnight(Instant now, Instant midnight) {
    // When
    Instant earliest = new EmailRetryPolicy(retry, holds, fixed(0)).dailyQuotaHoldEnd(now);
    Instant latest =
        new EmailRetryPolicy(retry, holds, fixed(Long.MAX_VALUE)).dailyQuotaHoldEnd(now);

    // Then: Resend resets the daily quota at 00:00 UTC; up to 60 s of jitter (D-E48)
    assertThat(earliest).isEqualTo(midnight);
    assertThat(latest).isEqualTo(midnight.plusSeconds(60));
  }

  @Test
  void givenMonthlyQuota_whenComputed_thenRecheckedAfterTheInterval() {
    // When
    Instant end = new EmailRetryPolicy(retry, holds, fixed(0)).monthlyQuotaHoldEnd(NOW);

    // Then
    assertThat(end).isEqualTo(NOW.plus(Duration.ofHours(1)));
  }

  @ParameterizedTest(name = "failure {0}: {1} min")
  @CsvSource({"1, 5", "2, 10", "3, 20", "4, 30", "5, 30", "100, 30"})
  void givenAuthFailuresInARow_whenPaused_thenFiveTenTwentyThenThirtyMinutes(
      int failures, long minutes) {
    // When
    Duration pause = new EmailRetryPolicy(retry, holds, fixed(0)).authPause(failures);

    // Then: approved 2026-12-12 (Q-E06)
    assertThat(pause).isEqualTo(Duration.ofMinutes(minutes));
  }

  @Test
  void givenNoFailure_whenPauseAsked_thenRefused() {
    // When / Then
    EmailRetryPolicy policy = new EmailRetryPolicy(retry, holds, fixed(0));
    assertThatThrownBy(() -> policy.authPause(0)).isInstanceOf(IllegalArgumentException.class);
  }

  // ==================== HELPERS ====================

  /**
   * A generator whose {@code nextLong(bound)} answers 0 or {@code bound - 1}: the two ends of every
   * uniform draw.
   */
  private static RandomGenerator fixed(long draw) {
    return new RandomGenerator() {
      @Override
      public long nextLong() {
        return draw;
      }

      @Override
      public long nextLong(long bound) {
        return draw == 0 ? 0 : bound - 1;
      }
    };
  }
}
