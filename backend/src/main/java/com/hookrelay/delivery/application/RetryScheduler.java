package com.hookrelay.delivery.application;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

/**
 * Retry scheduling policy v2 (ADR-018): an explicit step schedule with equal jitter, bounded
 * Retry-After, and the persisted cycle deadline as a hard limit.
 *
 * <p>Retry {@code n} of a cycle (the cycle's attempt {@code n} just failed, 1-based) waits {@code
 * step = schedule[min(n, schedule.size()) - 1]}: a cycle whose persisted {@code max_attempts}
 * exceeds the schedule repeats the last step. The delay is drawn uniformly from {@code [ceil(step /
 * 2), step + floor(step / 2) - margin]} whole seconds: equal jitter of +/-50 % with a margin left
 * out at the top, {@code margin = min(ceil(step / 4), 5)} seconds. The delay counts from the
 * failure, while D-04's tolerance (and a receiver) measures from one attempt's start to the next,
 * which adds the failed attempt's duration and the retry's lateness: an endpoint's attempts run one
 * at a time, so a retry waits while earlier due work of its endpoint is sent. The margin is for
 * both, so whenever they take no longer than it together the start-to-start gap stays within {@code
 * [step / 2, step + step / 2]} (before a longer Retry-After raises the delay or the deadline clamp
 * applies; staging defects R9.2-GD2-ISOLATION and R9.2-GD3-C5A-GAPS; ADR-018 amendments of
 * 2026-12-15 and 2026-12-29). Steps are at least 2 s, so the range is never empty. A positive
 * Retry-After hint, shortened to {@code maxRetryAfter}, raises the delay when it is longer. The
 * result is clamped to {@code cycleDeadline - deadlineMargin}, so the jitter never costs a cycle
 * its last attempt; when that instant is not after {@code now} no retry fits and the result is
 * {@code null}.
 *
 * <p>The attempt number is always relative to the delivery's current cycle, never its lifetime
 * attempt count (audit M-08), and the deadline is the cycle's persisted {@code cycle_deadline}.
 *
 * <p>Jitter source: the public constructor draws from {@link ThreadLocalRandom#current()} on the
 * calling thread at every computation. Holding an instance obtained on another thread, as the
 * pre-v2 configuration did, uses the caller thread's uninitialised seed, which makes the sequence
 * depend only on the thread id and puts every instance's retries in lockstep. The package-private
 * constructor takes a fixed {@link Random} for deterministic tests.
 */
public class RetryScheduler {

  /** The start margin is one {@code START_MARGIN_DIVISOR}th of the step, rounded up. */
  private static final long START_MARGIN_DIVISOR = 4;

  /** Longest start margin: a longer step does not make its retry start later. */
  private static final long MAX_START_MARGIN_SECONDS = 5;

  private final RetryPolicyProperties policy;
  private final Supplier<? extends RandomGenerator> random;

  public RetryScheduler(RetryPolicyProperties policy) {
    this(policy, ThreadLocalRandom::current);
  }

  RetryScheduler(RetryPolicyProperties policy, Random random) {
    this(policy, constant(random));
  }

  private RetryScheduler(RetryPolicyProperties policy, Supplier<? extends RandomGenerator> random) {
    this.policy = Objects.requireNonNull(policy, "policy");
    this.random = random;
  }

  /**
   * Computes when the next attempt of a cycle is due after a retryable failure.
   *
   * @param cycleAttemptNumber the 1-based number, within the current cycle, of the attempt that
   *     just failed
   * @param retryAfterSeconds the receiver's Retry-After hint in seconds, or null; zero and negative
   *     values are ignored
   * @param now the instant the failure was observed
   * @param cycleDeadline the delivery's persisted cycle deadline
   * @return the due time, never later than {@code cycleDeadline - deadlineMargin}, or {@code null}
   *     when that instant is not after {@code now} (no retry fits: dead-letter)
   */
  public Instant nextAttemptAt(
      int cycleAttemptNumber, Integer retryAfterSeconds, Instant now, Instant cycleDeadline) {
    if (cycleAttemptNumber < 1) {
      throw new IllegalArgumentException("Cycle attempt number must be positive");
    }
    Objects.requireNonNull(now, "now");
    Objects.requireNonNull(cycleDeadline, "cycleDeadline");

    List<Duration> schedule = policy.schedule();
    long stepSeconds = schedule.get(Math.min(cycleAttemptNumber, schedule.size()) - 1).toSeconds();
    long shortest = Math.ceilDiv(stepSeconds, 2);
    long longest = stepSeconds + stepSeconds / 2 - startMarginSeconds(stepSeconds);
    long delaySeconds = random.get().nextLong(shortest, longest + 1);
    if (retryAfterSeconds != null && retryAfterSeconds > 0) {
      long retryAfter = Math.min(retryAfterSeconds, policy.maxRetryAfter().toSeconds());
      delaySeconds = Math.max(delaySeconds, retryAfter);
    }

    Instant latest = cycleDeadline.minus(policy.deadlineMargin());
    if (!latest.isAfter(now)) {
      return null;
    }
    Instant candidate = now.plusSeconds(delaySeconds);
    return candidate.isAfter(latest) ? latest : candidate;
  }

  /** Attempts per cycle under this policy: one more than the schedule has steps. */
  public int maxAttempts() {
    return policy.maxAttempts();
  }

  /** The retry steps, in order. */
  public List<Duration> schedule() {
    return policy.schedule();
  }

  /** The seconds left out at the top of a step's jitter range, for a retry that starts late. */
  private static long startMarginSeconds(long stepSeconds) {
    return Math.min(Math.ceilDiv(stepSeconds, START_MARGIN_DIVISOR), MAX_START_MARGIN_SECONDS);
  }

  private static Supplier<RandomGenerator> constant(Random random) {
    Objects.requireNonNull(random, "random");
    return () -> random;
  }
}
