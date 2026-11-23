package com.hookrelay.testsupport.concurrency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.testsupport.concurrency.Races.Outcome;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

/** Unit tests for {@link Races}. */
@ExtendWith(MockitoExtension.class)
class RacesTest {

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

  // ==================== VALIDATION TESTS ====================

  @Test
  void givenSingleRacer_whenRace_thenRejected() {
    // When / Then
    assertThatThrownBy(() -> Races.race(1, () -> "alone"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
