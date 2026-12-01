package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;

/** Pure unit tests for {@link InFlightSampler}: {@code close()} reports what it cannot stop. */
@ExtendWith(MockitoExtension.class)
class InFlightSamplerTest {

  private static final String OWNER = "sampler-test-node";
  private static final Duration PREEMPTIVE_BOUND = Duration.ofSeconds(15);

  @Mock private JdbcTemplate jdbc;

  // ==================== CLOSE TESTS ====================

  @Test
  void givenSamplesSucceed_whenClose_thenMaximumKeptAndNoFailure() {
    // Given
    CountDownLatch sampled = new CountDownLatch(1);
    when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(OWNER)))
        .thenAnswer(invocation -> {
          sampled.countDown();
          return 3;
        });
    InFlightSampler sampler = InFlightSampler.start(jdbc, OWNER);

    // When
    awaitQuietly(sampled);
    sampler.close();

    // Then
    assertThat(sampler.maximum()).isEqualTo(3);
    assertThat(sampler.samples()).isPositive();
  }

  @Test
  void givenSampleQueryFails_whenClose_thenFailureRethrown() {
    // Given
    CountDownLatch failed = new CountDownLatch(1);
    when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(OWNER)))
        .thenAnswer(invocation -> {
          failed.countDown();
          throw new QueryTimeoutException("sample timed out");
        });
    InFlightSampler sampler = InFlightSampler.start(jdbc, OWNER);
    awaitQuietly(failed);

    // When / Then
    assertThatThrownBy(sampler::close)
        .isInstanceOf(IllegalStateException.class)
        .hasRootCauseInstanceOf(QueryTimeoutException.class);
  }

  @Test
  void givenSampleQueryNeverReturns_whenClose_thenStillRunningReportedWithinBound() {
    // Given: a sample query that ignores interrupts until the test releases it
    CountDownLatch inQuery = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(OWNER)))
        .thenAnswer(invocation -> {
          inQuery.countDown();
          awaitQuietly(release);
          return 0;
        });
    InFlightSampler sampler = InFlightSampler.start(jdbc, OWNER);
    awaitQuietly(inQuery);

    try {
      // When / Then
      assertTimeoutPreemptively(
          PREEMPTIVE_BOUND,
          () ->
              assertThatThrownBy(sampler::close)
                  .isInstanceOf(IllegalStateException.class)
                  .hasMessageContaining("still running"));
    } finally {
      release.countDown();
    }
  }

  // ==================== HELPERS ====================

  /**
   * Waits for {@code latch} for up to a minute, ignoring interrupts like a blocking driver call.
   */
  private static void awaitQuietly(CountDownLatch latch) {
    long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
    while (System.nanoTime() < deadline) {
      try {
        if (latch.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
          return;
        }
      } catch (InterruptedException ignored) {
        // Deliberately ignored: models a JDBC socket read, which an interrupt does not wake.
      }
    }
    throw new IllegalStateException("latch not released within a minute");
  }
}
