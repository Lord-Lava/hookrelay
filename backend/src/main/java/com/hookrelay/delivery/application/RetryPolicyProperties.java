package com.hookrelay.delivery.application;

import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Retry policy settings ({@code hookrelay.delivery.retry.*}, ADR-018); a null value takes the
 * default shown. Every rule is checked when the record is created, so an invalid policy aborts
 * startup. An unknown key under the prefix also fails startup.
 *
 * <p>A cycle makes {@code schedule.size() + 1} attempts: the first is due at once, retry {@code n}
 * waits about {@code schedule[n - 1]}. The defaults give 8 attempts and a nominal 17.6 h (63,370 s)
 * before the last attempt, inside the 24 h cycle horizon.
 *
 * @param schedule delay before each retry of a cycle, in order (default {@code 10s, 1m, 5m, 30m,
 *     2h, 5h, 10h}); 1 to 99 steps, each a whole number of seconds from 2 s to 24 h (a 1 s step
 *     leaves no room for the scheduler's start-to-start margin, {@link RetryScheduler}), summing to
 *     at most {@code cycleHorizon}
 * @param cycleHorizon length of a delivery cycle from its start to its deadline (default 24 h);
 *     whole seconds, from 1 s to 24 h (the {@code DeliveryPolicy} limit)
 * @param maxRetryAfter longest receiver {@code Retry-After} the scheduler honours (default 1 h); 0
 *     to 24 h, a longer hint is shortened to it
 * @param deadlineMargin time kept free before the cycle deadline (default 60 s): no retry is
 *     scheduled later than {@code deadline - deadlineMargin}, which leaves the dispatcher time to
 *     claim it; at least 0 and less than {@code cycleHorizon}
 * @param policyVersion label persisted with every new cycle (default {@code v2}), {@code
 *     [A-Za-z0-9_-]{1,32}}
 */
@ConfigurationProperties(prefix = "hookrelay.delivery.retry", ignoreUnknownFields = false)
public record RetryPolicyProperties(
    List<Duration> schedule,
    Duration cycleHorizon,
    Duration maxRetryAfter,
    Duration deadlineMargin,
    String policyVersion) {

  /** The default schedule of policy v2. */
  static final List<Duration> DEFAULT_SCHEDULE =
      List.of(
          Duration.ofSeconds(10),
          Duration.ofMinutes(1),
          Duration.ofMinutes(5),
          Duration.ofMinutes(30),
          Duration.ofHours(2),
          Duration.ofHours(5),
          Duration.ofHours(10));

  /** Most retry steps: a cycle may make at most 100 attempts ({@code max_attempts} CHECK). */
  static final int MAX_STEPS = 99;

  /**
   * Shortest step: the jitter range leaves out at least its top second as the start-to-start margin
   * ({@link RetryScheduler}), which needs at least 2 s.
   */
  static final Duration MIN_STEP = Duration.ofSeconds(2);

  /** Longest step, cycle horizon and Retry-After bound. */
  static final Duration MAX_DURATION = Duration.ofHours(24);

  private static final Pattern POLICY_VERSION = Pattern.compile("[A-Za-z0-9_-]{1,32}");

  public RetryPolicyProperties {
    schedule = schedule == null ? DEFAULT_SCHEDULE : schedule;
    cycleHorizon = cycleHorizon == null ? Duration.ofHours(24) : cycleHorizon;
    maxRetryAfter = maxRetryAfter == null ? Duration.ofHours(1) : maxRetryAfter;
    deadlineMargin = deadlineMargin == null ? Duration.ofSeconds(60) : deadlineMargin;
    policyVersion = policyVersion == null ? "v2" : policyVersion;

    if (schedule.isEmpty() || schedule.size() > MAX_STEPS) {
      throw new IllegalArgumentException(
          "hookrelay.delivery.retry.schedule must have 1 to " + MAX_STEPS + " steps");
    }
    Duration total = Duration.ZERO;
    for (Duration step : schedule) {
      if (step == null || !wholeSecondsWithin(step, MIN_STEP, MAX_DURATION)) {
        throw new IllegalArgumentException(
            "hookrelay.delivery.retry.schedule steps must be whole seconds from 2s to 24h");
      }
      total = total.plus(step);
    }
    if (!wholeSecondsWithin(cycleHorizon, Duration.ofSeconds(1), MAX_DURATION)) {
      throw new IllegalArgumentException(
          "hookrelay.delivery.retry.cycle-horizon must be whole seconds from 1s to 24h");
    }
    if (total.compareTo(cycleHorizon) > 0) {
      throw new IllegalArgumentException(
          "The sum of hookrelay.delivery.retry.schedule ("
              + total.toSeconds()
              + "s) must not exceed hookrelay.delivery.retry.cycle-horizon ("
              + cycleHorizon.toSeconds()
              + "s)");
    }
    if (maxRetryAfter.isNegative() || maxRetryAfter.compareTo(MAX_DURATION) > 0) {
      throw new IllegalArgumentException(
          "hookrelay.delivery.retry.max-retry-after must be from 0 to 24h");
    }
    if (deadlineMargin.isNegative() || deadlineMargin.compareTo(cycleHorizon) >= 0) {
      throw new IllegalArgumentException(
          "hookrelay.delivery.retry.deadline-margin must be at least 0 and less than"
              + " hookrelay.delivery.retry.cycle-horizon");
    }
    if (!POLICY_VERSION.matcher(policyVersion).matches()) {
      throw new IllegalArgumentException(
          "hookrelay.delivery.retry.policy-version must match [A-Za-z0-9_-]{1,32}");
    }
    schedule = List.copyOf(schedule);
  }

  /** The policy with every default: schedule {@code 10s..10h}, 24 h, 1 h, 60 s, {@code v2}. */
  public static RetryPolicyProperties defaults() {
    return new RetryPolicyProperties(null, null, null, null, null);
  }

  /** Attempts per cycle: the first attempt plus one per schedule step. */
  public int maxAttempts() {
    return schedule.size() + 1;
  }

  private static boolean wholeSecondsWithin(Duration value, Duration min, Duration max) {
    return value.getNano() == 0 && value.compareTo(min) >= 0 && value.compareTo(max) <= 0;
  }
}
