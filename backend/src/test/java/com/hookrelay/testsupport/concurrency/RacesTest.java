package com.hookrelay.testsupport.concurrency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.hookrelay.testsupport.concurrency.Races.Outcome;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/** Unit tests for {@link Races}. */
@ExtendWith(MockitoExtension.class)
class RacesTest {

  private static final Duration SHORT_TIMEOUT = Duration.ofMillis(300);
  private static final Duration TERMINATION_BOUND = Duration.ofSeconds(5);
  private static final Duration PREEMPTIVE_BOUND = Duration.ofSeconds(10);

  // ==================== RACE TESTS ====================

  @Test
  void givenFourRacers_whenRace_thenEveryRacerStartsAfterTheBarrierAndAllResultsReturned()
      throws Exception {
    // Given
    CountDownLatch inFlight = new CountDownLatch(4);

    // When
    List<String> results =
        Races.race(
            4,
            () -> {
              inFlight.countDown();
              // Completes only if all four racers run at the same time.
              boolean allConcurrent = inFlight.await(5, TimeUnit.SECONDS);
              return Thread.currentThread().getName() + ":" + allConcurrent;
            });

    // Then
    assertThat(results).hasSize(4).allSatisfy(result -> assertThat(result).endsWith(":true"));
    assertThat(results.stream().map(result -> result.substring(0, result.lastIndexOf(':'))))
        .doesNotHaveDuplicates();
  }

  @Test
  void givenOneFailingRacer_whenRace_thenFirstFailurePropagates() {
    // Given
    AtomicInteger calls = new AtomicInteger();

    // When / Then
    assertThatThrownBy(() ->
            Races.race(
                3,
                () -> {
                  if (calls.incrementAndGet() == 1) {
                    throw new IllegalStateException("lost the race");
                  }
                  return "won";
                }))
        .isInstanceOf(ExecutionException.class)
        .hasCauseInstanceOf(IllegalStateException.class);
  }

  @Test
  void givenOneFailingRacer_whenRaceOutcomes_thenFailureIsCapturedNotThrown() throws Exception {
    // Given
    AtomicInteger calls = new AtomicInteger();

    // When
    List<Outcome<String>> outcomes =
        Races.raceOutcomes(
            4,
            () -> {
              if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("lost the race");
              }
              return "won";
            });

    // Then
    assertThat(outcomes).hasSize(4);
    assertThat(outcomes)
        .filteredOn(Outcome.Success.class::isInstance)
        .hasSize(3)
        .allSatisfy(
            outcome -> assertThat(((Outcome.Success<String>) outcome).value()).isEqualTo("won"));
    assertThat(outcomes)
        .filteredOn(Outcome.Failure.class::isInstance)
        .singleElement()
        .satisfies(outcome ->
            assertThat(((Outcome.Failure<String>) outcome).error())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("lost the race"));
  }

  // ==================== TEARDOWN TESTS ====================

  /**
   * A racer that never finishes must surface as the {@link TimeoutException} of its result within
   * the race's bound, and the racers must be interrupted and stopped before the call returns. An
   * executor closed by try-with-resources would instead wait for the racers indefinitely.
   */
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"race", "raceOutcomes"})
  void givenRacersThatNeverFinish_whenRacing_thenTimeoutPropagatesAndRacersAreStopped(String method)
      throws InterruptedException {
    // Given: two racers blocked on a latch nobody releases during the race
    CountDownLatch never = new CountDownLatch(1);
    AtomicInteger interrupted = new AtomicInteger();
    Callable<String> blocked =
        () -> {
          try {
            never.await();
          } catch (InterruptedException interruption) {
            interrupted.incrementAndGet();
            throw interruption;
          }
          return "finished";
        };

    try {
      // When / Then: the timeout propagates well inside the preemptive bound
      assertTimeoutPreemptively(
          PREEMPTIVE_BOUND,
          () ->
              assertThatThrownBy(() -> raceWith(method, blocked, SHORT_TIMEOUT, TERMINATION_BOUND))
                  .isInstanceOf(TimeoutException.class)
                  .hasNoSuppressedExceptions());

      // Then: both racers were interrupted and had stopped when the call returned
      assertThat(interrupted).hasValue(2);
    } finally {
      never.countDown();
    }
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"race", "raceOutcomes"})
  void givenRacersIgnoringInterrupts_whenRaceTimesOut_thenStillRunningIsReportedAsSuppressed(
      String method) {
    // Given: two racers that survive interruption until the test releases them
    CountDownLatch release = new CountDownLatch(1);
    Callable<String> stubborn =
        () -> {
          while (true) {
            try {
              if (release.await(1, TimeUnit.DAYS)) {
                return "released";
              }
            } catch (InterruptedException ignored) {
              // Deliberately ignored: this racer models a call that is not interruptible.
            }
          }
        };

    try {
      // When / Then: the timeout still propagates, carrying the unstopped racers as suppressed
      assertTimeoutPreemptively(
          PREEMPTIVE_BOUND,
          () ->
              assertThatThrownBy(() -> raceWith(method, stubborn, SHORT_TIMEOUT, SHORT_TIMEOUT))
                  .isInstanceOf(TimeoutException.class)
                  .satisfies(timeout ->
                      assertThat(timeout.getSuppressed())
                          .singleElement()
                          .isInstanceOf(IllegalStateException.class)
                          .extracting(Throwable::getMessage)
                          .asString()
                          .contains("still running")));
    } finally {
      release.countDown();
    }
  }

  // ==================== VALIDATION TESTS ====================

  @Test
  void givenSingleRacer_whenRace_thenRejected() {
    // When / Then
    assertThatThrownBy(() -> Races.race(1, () -> "alone"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ==================== HELPERS ====================

  private static Object raceWith(
      String method, Callable<String> racer, Duration timeout, Duration terminationBound)
      throws InterruptedException, ExecutionException, TimeoutException {
    return switch (method) {
      case "race" -> Races.race(2, racer, timeout, terminationBound);
      case "raceOutcomes" -> Races.raceOutcomes(2, racer, timeout, terminationBound);
      default -> throw new IllegalArgumentException(method);
    };
  }
}
