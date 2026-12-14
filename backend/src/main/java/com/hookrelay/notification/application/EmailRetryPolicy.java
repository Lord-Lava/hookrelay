package com.hookrelay.notification.application;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.random.RandomGenerator;

/**
 * Delays and holds of the dispatch loop ({@code docs/EMAIL_PLAN.md} Sections 7.3 and 7.5; decisions
 * D-E09, D-E36, D-E48). Pure: the time and the randomness are inputs.
 *
 * <ul>
 *   <li>Counted failure {@code n}: the nominal step {@code min(cap, base x 2^(n-1))} with equal
 *       jitter, a delay drawn uniformly from {@code [step / 2, step x 3 / 2]} (ADR-018's form).
 *   <li>Rate limit: the provider's {@code retry-after} within {@code [1 s, max-retry-after]}, else
 *       1 s plus up to 1 s of jitter; not counted.
 *   <li>Concurrent request of the same key: 5 s plus up to 5 s of jitter; not counted.
 *   <li>Daily quota: held until the next 00:00 UTC plus up to 60 s of jitter; monthly quota:
 *       re-checked after {@code holds.quota-recheck}.
 *   <li>Provider authentication failure {@code n}: paused {@code min(auth-pause x 2^(n-1),
 *       auth-pause-max)}.
 * </ul>
 */
public final class EmailRetryPolicy {

  static final Duration RATE_LIMIT_FLOOR = Duration.ofSeconds(1);
  static final Duration CONCURRENT_REQUEST_DELAY = Duration.ofSeconds(5);
  static final Duration DAILY_RESET_JITTER = Duration.ofSeconds(60);

  private final NotificationEmailProperties.Retry retry;
  private final NotificationEmailProperties.Holds holds;
  private final RandomGenerator random;

  public EmailRetryPolicy(
      NotificationEmailProperties.Retry retry,
      NotificationEmailProperties.Holds holds,
      RandomGenerator random) {
    this.retry = Objects.requireNonNull(retry, "retry");
    this.holds = Objects.requireNonNull(holds, "holds");
    this.random = Objects.requireNonNull(random, "random");
  }

  /**
   * When a message is due again after its counted failure {@code failures} (1-based) at {@code
   * now}.
   */
  public Instant afterCountedFailure(int failures, Instant now) {
    Duration step = retry.step(failures);
    long stepMillis = step.toMillis();
    long delay = stepMillis / 2 + (stepMillis == 0 ? 0 : random.nextLong(stepMillis + 1));
    return now.plusMillis(delay);
  }

  /**
   * When a rate-limited message is due again: the provider's {@code retryAfter} clamped to {@code
   * [1 s, max-retry-after]}, or 1 s plus jitter without one.
   */
  public Instant afterRateLimit(Duration retryAfter, Instant now) {
    if (retryAfter == null) {
      return now.plus(RATE_LIMIT_FLOOR)
          .plusMillis(random.nextLong(RATE_LIMIT_FLOOR.toMillis() + 1));
    }
    Duration ceiling =
        retry.maxRetryAfter().compareTo(RATE_LIMIT_FLOOR) < 0
            ? RATE_LIMIT_FLOOR
            : retry.maxRetryAfter();
    Duration clamped = retryAfter.compareTo(RATE_LIMIT_FLOOR) < 0 ? RATE_LIMIT_FLOOR : retryAfter;
    return now.plus(clamped.compareTo(ceiling) > 0 ? ceiling : clamped);
  }

  /** When a message refused as a concurrent request of the same key is due again. */
  public Instant afterConcurrentRequest(Instant now) {
    return now.plus(CONCURRENT_REQUEST_DELAY)
        .plusMillis(random.nextLong(CONCURRENT_REQUEST_DELAY.toMillis() + 1));
  }

  /** The end of a daily quota hold that starts at {@code now}: the next 00:00 UTC plus jitter. */
  public Instant dailyQuotaHoldEnd(Instant now) {
    Instant midnight = now.truncatedTo(ChronoUnit.DAYS).plus(Duration.ofDays(1));
    return midnight.plusMillis(random.nextLong(DAILY_RESET_JITTER.toMillis() + 1));
  }

  /** The end of a monthly quota hold that starts at {@code now}: the next re-check. */
  public Instant monthlyQuotaHoldEnd(Instant now) {
    return now.plus(holds.quotaRecheck());
  }

  /** The pause after provider-authentication failure {@code failures} (1-based) in a row. */
  public Duration authPause(int failures) {
    if (failures < 1) {
      throw new IllegalArgumentException("failures must be at least 1");
    }
    Duration pause = holds.authPause();
    for (int doubling = 1;
        doubling < failures && pause.compareTo(holds.authPauseMax()) < 0;
        doubling++) {
      pause = pause.multipliedBy(2);
    }
    return pause.compareTo(holds.authPauseMax()) > 0 ? holds.authPauseMax() : pause;
  }

  /**
   * Whether {@code countedFailures} (the backoff's counted failures, {@code retry_step}, with the
   * one being recorded) reached the safety stop {@code max-attempts}. Uncounted outcomes (rate
   * limits, concurrent requests, holds) never reach it; the deadline bounds them (review L1).
   */
  public boolean countedFailuresExhausted(int countedFailures) {
    return countedFailures >= retry.maxAttempts();
  }
}
