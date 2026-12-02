package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/** Pure unit tests for {@link LogThrottle} on a controlled monotonic clock. */
@ExtendWith(MockitoExtension.class)
class LogThrottleTest {

  private static final Duration INTERVAL = Duration.ofMinutes(1);

  private final AtomicLong nanos =
      new AtomicLong(Long.MAX_VALUE - Duration.ofSeconds(30).toNanos());

  // ==================== THROTTLING TESTS ====================

  @Test
  void givenFreshThrottle_whenFirstEvent_thenPassesWithNothingHeldBack() {
    // Given
    LogThrottle throttle = new LogThrottle(INTERVAL, nanos::get);

    // When / Then
    assertThat(throttle.tryPass()).isZero();
  }

  @Test
  void givenEventPassed_whenMoreEventsWithinTheInterval_thenHeldBackAndReportedByTheNextPass() {
    // Given: the clock starts 30 s before the long range wraps, so the interval crosses it
    LogThrottle throttle = new LogThrottle(INTERVAL, nanos::get);
    assertThat(throttle.tryPass()).isZero();

    // When: three events inside the interval, then one at exactly its end
    nanos.addAndGet(Duration.ofSeconds(1).toNanos());
    long second = throttle.tryPass();
    nanos.addAndGet(Duration.ofSeconds(30).toNanos());
    long third = throttle.tryPass();
    nanos.addAndGet(Duration.ofSeconds(28).toNanos());
    long fourth = throttle.tryPass();
    nanos.addAndGet(Duration.ofSeconds(1).toNanos());
    long fifth = throttle.tryPass();

    // Then
    assertThat(second).isEqualTo(LogThrottle.HELD_BACK);
    assertThat(third).isEqualTo(LogThrottle.HELD_BACK);
    assertThat(fourth).isEqualTo(LogThrottle.HELD_BACK);
    assertThat(fifth).as("three held back since the last pass").isEqualTo(3);
    assertThat(throttle.tryPass()).isEqualTo(LogThrottle.HELD_BACK);
  }

  // ==================== CONCURRENCY TESTS ====================

  @Test
  void givenConcurrentEvents_whenThrottled_thenEachPassReportsExactlyTheEventsHeldBackBeforeIt()
      throws Exception {
    // Given: a logical clock that advances one tick per reading. The throttle reads it once per
    // event, so the first event passes at tick 1, the next at tick 1 + interval, and so on, and an
    // exact throttle reports interval - 1 held-back events at every pass after the first (PR #26
    // review 2, nit 4: hand-backs right after a pass were counted towards it)
    long interval = 1_000;
    int threads = 16;
    int eventsPerThread = 25_000;
    AtomicLong ticks = new AtomicLong();
    LogThrottle throttle = new LogThrottle(Duration.ofNanos(interval), ticks::getAndIncrement);
    Queue<Long> reports = new ConcurrentLinkedQueue<>();
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(threads);
    List<Future<?>> tasks = new ArrayList<>();

    // When
    try {
      for (int thread = 0; thread < threads; thread++) {
        tasks.add(
            executor.submit(() -> {
              start.await();
              for (int event = 0; event < eventsPerThread; event++) {
                long reported = throttle.tryPass();
                if (reported != LogThrottle.HELD_BACK) {
                  reports.add(reported);
                }
              }
              return null;
            }));
      }
      start.countDown();
      for (Future<?> task : tasks) {
        task.get(30, TimeUnit.SECONDS);
      }
    } finally {
      BoundedShutdown.stopOrFail(executor, Duration.ofSeconds(10), tasks);
    }

    // Then: one pass per interval; the first reports nothing, every other one exactly the events
    // since the previous pass
    long events = (long) threads * eventsPerThread;
    assertThat(reports).hasSize((int) (events / interval));
    assertThat(reports.stream().filter(reported -> reported != interval - 1))
        .as("passes reporting another count than %d", interval - 1)
        .containsExactly(0L);
  }

  // ==================== VALIDATION TESTS ====================

  @ParameterizedTest
  @ValueSource(longs = {0, -1})
  void givenNonPositiveInterval_whenCreated_thenRejected(long seconds) {
    // When / Then
    assertThatThrownBy(() -> new LogThrottle(Duration.ofSeconds(seconds), nanos::get))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
