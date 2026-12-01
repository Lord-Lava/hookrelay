package com.hookrelay.testsupport.concurrency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

/** Pure unit tests for {@link BoundedShutdown} on real daemon threads. */
@ExtendWith(MockitoExtension.class)
class BoundedShutdownTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  // ==================== STOP TESTS ====================

  @Test
  void givenTaskBlockedInterruptibly_whenStop_thenCancelledAndExecutorTerminated()
      throws Exception {
    // Given: a task waiting on a latch that is never released
    ExecutorService executor = daemonExecutor();
    CountDownLatch running = new CountDownLatch(1);
    Future<?> task =
        executor.submit(() -> {
          running.countDown();
          new CountDownLatch(1).await();
          return null;
        });
    assertThat(running.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();

    // When
    boolean stopped = BoundedShutdown.stop(executor, BOUND, task, null);

    // Then
    assertThat(stopped).isTrue();
    assertThat(task.isCancelled()).isTrue();
    assertThat(executor.isTerminated()).isTrue();
  }

  @Test
  void givenThreadThatIgnoresInterrupts_whenStopOrFail_thenFailsWithinTheBoundInsteadOfWaiting()
      throws Exception {
    // Given: a thread that keeps waiting through interrupts until the test releases it
    ExecutorService executor = daemonExecutor();
    CountDownLatch running = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    executor.execute(() -> {
      running.countDown();
      boolean released = false;
      while (!released) {
        try {
          released = release.await(BOUND.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
          // deliberately ignores the interrupt, like a blocking socket read
        }
      }
    });
    assertThat(running.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    long startNanos = System.nanoTime();

    try {
      // When / Then
      assertThatThrownBy(
              () -> BoundedShutdown.stopOrFail(executor, Duration.ofMillis(200), List.of()))
          .isInstanceOf(AssertionError.class)
          .hasMessage("Test threads still running PT0.2S after shutdownNow");
      assertThat(Duration.ofNanos(System.nanoTime() - startNanos)).isLessThan(BOUND);
    } finally {
      release.countDown();
      assertThat(executor.awaitTermination(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    }
  }

  private static ExecutorService daemonExecutor() {
    return Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory());
  }
}
