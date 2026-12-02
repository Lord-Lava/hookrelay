package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.Serial;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link RetryScheduler} (retry policy v2, ADR-018): the explicit step
 * schedule, equal jitter, Retry-After bounds and the clamp to the cycle deadline. A {@link
 * BoundRecordingRandom} makes the jitter deterministic and records the range the scheduler asked
 * for.
 */
@ExtendWith(MockitoExtension.class)
class RetrySchedulerTest {

  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant FAR_DEADLINE = NOW.plus(Duration.ofHours(24));

  /**
   * Returns the lower ({@code LOW}), upper ({@code HIGH}) or a fixed value of the requested range
   * and records the range.
   */
  private static final class BoundRecordingRandom extends Random {
    @Serial private static final long serialVersionUID = 1L;

    static final long LOW = -1;
    static final long HIGH = -2;

    private final long choice;
    long origin;
    long bound;

    BoundRecordingRandom(long choice) {
      this.choice = choice;
    }

    @Override
    public long nextLong(long origin, long bound) {
      this.origin = origin;
      this.bound = bound;
      if (choice == LOW) return origin;
      if (choice == HIGH) return bound - 1;
      return choice;
    }
  }

  private static RetryScheduler scheduler(BoundRecordingRandom random) {
    return new RetryScheduler(RetryPolicyProperties.defaults(), random);
  }

  private static long delaySeconds(Instant next) {
    return Duration.between(NOW, next).toSeconds();
  }

  // ==================== SCHEDULE TESTS ====================

  @ParameterizedTest(name = "attempt {0}: step {1} s, delay in [{2}, {3}] s")
  @CsvSource({
    "1, 10, 5, 15",
    "2, 60, 30, 90",
    "3, 300, 150, 450",
    "4, 1800, 900, 2700",
    "5, 7200, 3600, 10800",
    "6, 18000, 9000, 27000",
    "7, 36000, 18000, 54000"
  })
  void givenDefaultSchedule_whenAttemptNFails_thenDelayIsStepNWithinPlusMinusFiftyPercent(
      int cycleAttemptNumber, long stepSeconds, long lowest, long highest) {
    // Given
    BoundRecordingRandom low = new BoundRecordingRandom(BoundRecordingRandom.LOW);
    BoundRecordingRandom high = new BoundRecordingRandom(BoundRecordingRandom.HIGH);

    // When
    Instant earliest = scheduler(low).nextAttemptAt(cycleAttemptNumber, null, NOW, FAR_DEADLINE);
    Instant latest = scheduler(high).nextAttemptAt(cycleAttemptNumber, null, NOW, FAR_DEADLINE);

    // Then: equal jitter over [step/2, step + step/2] whole seconds
    assertThat(low.origin).isEqualTo(stepSeconds / 2);
    assertThat(low.bound).isEqualTo(stepSeconds + stepSeconds / 2 + 1);
    assertThat(delaySeconds(earliest)).isEqualTo(lowest);
    assertThat(delaySeconds(latest)).isEqualTo(highest);
  }

  @ParameterizedTest
  @ValueSource(ints = {8, 9, 50, Integer.MAX_VALUE})
  void givenAttemptBeyondScheduleLength_whenComputing_thenLastStepRepeats(int cycleAttemptNumber) {
    // Given: a persisted cycle whose max_attempts exceeds this policy's schedule
    BoundRecordingRandom random = new BoundRecordingRandom(BoundRecordingRandom.LOW);

    // When
    Instant next = scheduler(random).nextAttemptAt(cycleAttemptNumber, null, NOW, FAR_DEADLINE);

    // Then: step 7 (10 h)
    assertThat(random.origin).isEqualTo(18000);
    assertThat(random.bound).isEqualTo(54001);
    assertThat(delaySeconds(next)).isEqualTo(18000);
  }

  @Test
  void givenDefaultPolicy_whenInspected_thenSevenStepsAndEightAttempts() {
    // Given
    RetryScheduler scheduler = new RetryScheduler(RetryPolicyProperties.defaults());

    // When / Then
    assertThat(scheduler.schedule())
        .containsExactly(
            Duration.ofSeconds(10),
            Duration.ofMinutes(1),
            Duration.ofMinutes(5),
            Duration.ofMinutes(30),
            Duration.ofHours(2),
            Duration.ofHours(5),
            Duration.ofHours(10));
    assertThat(scheduler.maxAttempts()).isEqualTo(8);
    assertThat(scheduler.schedule().stream().mapToLong(Duration::toSeconds).sum())
        .as("nominal seconds to the last attempt (about 17.6 h)")
        .isEqualTo(63_370);
  }

  @Test
  void givenThreadLocalSource_whenComputing_thenDelayStaysWithinStepRange() {
    // Given: the production constructor (ThreadLocalRandom of the calling thread)
    RetryScheduler scheduler = new RetryScheduler(RetryPolicyProperties.defaults());

    // When / Then
    for (int run = 0; run < 200; run++) {
      assertThat(delaySeconds(scheduler.nextAttemptAt(1, null, NOW, FAR_DEADLINE)))
          .isBetween(5L, 15L);
    }
  }

  // ==================== RETRY-AFTER TESTS ====================

  @ParameterizedTest
  @ValueSource(ints = {3601, 7200, 86_400, Integer.MAX_VALUE})
  void givenRetryAfterAboveMaxRetryAfter_whenComputing_thenClampedToOneHour(int retryAfter) {
    // Given
    RetryScheduler scheduler = scheduler(new BoundRecordingRandom(BoundRecordingRandom.HIGH));

    // When
    Instant next = scheduler.nextAttemptAt(1, retryAfter, NOW, FAR_DEADLINE);

    // Then
    assertThat(delaySeconds(next)).isEqualTo(3600);
  }

  @Test
  void givenRetryAfterAboveJitter_whenComputing_thenRetryAfterWins() {
    // Given
    RetryScheduler scheduler = scheduler(new BoundRecordingRandom(7));

    // When
    Instant next = scheduler.nextAttemptAt(1, 300, NOW, FAR_DEADLINE);

    // Then
    assertThat(delaySeconds(next)).isEqualTo(300);
  }

  @Test
  void givenRetryAfterBelowJitter_whenComputing_thenJitterWins() {
    // Given: jitter draws 9 s, the receiver asks for 2 s
    RetryScheduler scheduler = scheduler(new BoundRecordingRandom(9));

    // When
    Instant next = scheduler.nextAttemptAt(1, 2, NOW, FAR_DEADLINE);

    // Then
    assertThat(delaySeconds(next)).isEqualTo(9);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1, -5, Integer.MIN_VALUE})
  void givenNegativeOrZeroRetryAfter_whenComputing_thenIgnored(int retryAfter) {
    // Given
    RetryScheduler scheduler = scheduler(new BoundRecordingRandom(6));

    // When
    Instant next = scheduler.nextAttemptAt(1, retryAfter, NOW, FAR_DEADLINE);

    // Then
    assertThat(delaySeconds(next)).isEqualTo(6);
  }

  @Test
  void givenZeroMaxRetryAfter_whenRetryAfterGiven_thenHintIgnored() {
    // Given: an operator who disables Retry-After honouring
    RetryScheduler scheduler =
        new RetryScheduler(
            new RetryPolicyProperties(null, null, Duration.ZERO, null, null),
            new BoundRecordingRandom(6));

    // When
    Instant next = scheduler.nextAttemptAt(1, 600, NOW, FAR_DEADLINE);

    // Then
    assertThat(delaySeconds(next)).isEqualTo(6);
  }

  // ==================== DEADLINE TESTS ====================

  @Test
  void givenCandidateAfterDeadlineMinusMargin_whenComputing_thenClampedToDeadlineMinusMargin() {
    // Given: 10 minutes left in the cycle when attempt 7 fails (step 10 h, at least 5 h)
    Instant deadline = NOW.plus(Duration.ofMinutes(10));
    RetryScheduler scheduler = scheduler(new BoundRecordingRandom(BoundRecordingRandom.HIGH));

    // When
    Instant next = scheduler.nextAttemptAt(7, null, NOW, deadline);

    // Then
    assertThat(next).isEqualTo(deadline.minusSeconds(60));
  }

  @Test
  void givenRetryAfterCrossingDeadline_whenComputing_thenClampedToDeadlineMinusMargin() {
    // Given: 30 minutes left and a one-hour Retry-After
    Instant deadline = NOW.plus(Duration.ofMinutes(30));
    RetryScheduler scheduler = scheduler(new BoundRecordingRandom(BoundRecordingRandom.LOW));

    // When
    Instant next = scheduler.nextAttemptAt(1, 3600, NOW, deadline);

    // Then
    assertThat(next).isEqualTo(deadline.minusSeconds(60));
  }

  @Test
  void givenCandidateBeforeDeadlineMinusMargin_whenComputing_thenNotClamped() {
    // Given: step 1 (at most 15 s) and 76 s left, so latest = now + 16 s
    Instant deadline = NOW.plusSeconds(76);
    RetryScheduler scheduler = scheduler(new BoundRecordingRandom(BoundRecordingRandom.HIGH));

    // When
    Instant next = scheduler.nextAttemptAt(1, null, NOW, deadline);

    // Then
    assertThat(delaySeconds(next)).isEqualTo(15);
  }

  @ParameterizedTest
  @ValueSource(longs = {60, 59, 30, 0, -3600})
  void givenDeadlineMinusMarginNotAfterNow_whenComputing_thenReturnsNull(long secondsLeft) {
    // Given: at most the 60 s margin left in the cycle
    Instant deadline = NOW.plusSeconds(secondsLeft);
    RetryScheduler scheduler = scheduler(new BoundRecordingRandom(BoundRecordingRandom.LOW));

    // When
    Instant next = scheduler.nextAttemptAt(1, null, NOW, deadline);

    // Then: no retry fits; the store dead-letters with RETRY_HORIZON_EXPIRED
    assertThat(next).isNull();
  }

  @Test
  void givenWholeDefaultScheduleAtMaximumJitter_whenAccumulated_thenEveryAttemptFitsTheCycle() {
    // Given: a cycle started at NOW with the 24 h horizon; every step draws its maximum (+50 %),
    // 26.4 h in total, so the unclamped schedule would not fit
    Instant deadline = NOW.plus(Duration.ofHours(24));
    RetryScheduler scheduler = scheduler(new BoundRecordingRandom(BoundRecordingRandom.HIGH));

    // When: each retry is computed when the previous attempt fails, at its due time
    Instant due = NOW;
    int scheduled = 0;
    for (int attempt = 1; attempt < scheduler.maxAttempts(); attempt++) {
      Instant next = scheduler.nextAttemptAt(attempt, null, due, deadline);
      if (next == null) break;
      assertThat(next).isAfterOrEqualTo(due).isBeforeOrEqualTo(deadline.minusSeconds(60));
      due = next;
      scheduled++;
    }

    // Then: all 7 retries (8 attempts) fit; the last is clamped to deadline - 60 s
    assertThat(scheduled).isEqualTo(7);
    assertThat(due).isEqualTo(deadline.minusSeconds(60));
  }

  // ==================== ARGUMENT TESTS ====================

  @ParameterizedTest
  @ValueSource(ints = {0, -1, Integer.MIN_VALUE})
  void givenNonPositiveCycleAttemptNumber_whenComputing_thenThrows(int cycleAttemptNumber) {
    // Given
    RetryScheduler scheduler = new RetryScheduler(RetryPolicyProperties.defaults());

    // When / Then
    assertThatThrownBy(() -> scheduler.nextAttemptAt(cycleAttemptNumber, null, NOW, FAR_DEADLINE))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void givenNullNowOrDeadline_whenComputing_thenThrows() {
    // Given
    RetryScheduler scheduler = new RetryScheduler(RetryPolicyProperties.defaults());

    // When / Then
    assertThatThrownBy(() -> scheduler.nextAttemptAt(1, null, null, FAR_DEADLINE))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> scheduler.nextAttemptAt(1, null, NOW, null))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  void givenSingleOneSecondStep_whenComputing_thenDelayIsZeroOrOneSecond() {
    // Given: the execution suite's policy
    RetryPolicyProperties oneSecond =
        new RetryPolicyProperties(List.of(Duration.ofSeconds(1)), null, null, null, null);
    BoundRecordingRandom random = new BoundRecordingRandom(BoundRecordingRandom.HIGH);

    // When
    Instant next = new RetryScheduler(oneSecond, random).nextAttemptAt(5, null, NOW, FAR_DEADLINE);

    // Then
    assertThat(random.origin).isZero();
    assertThat(random.bound).isEqualTo(2);
    assertThat(delaySeconds(next)).isEqualTo(1);
  }
}
