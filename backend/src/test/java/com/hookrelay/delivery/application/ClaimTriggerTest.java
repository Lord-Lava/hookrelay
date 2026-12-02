package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link ClaimTrigger} (remediation step R5.4b, finding F2): a worker freed
 * since the last claim ends the wait at once, completions coalesce, a completion while a claim runs
 * is never lost, the first wait after opening does not block, and closing ends every wait. Waits
 * that must end early run under a JUnit timeout far below their own bound of one hour.
 */
@ExtendWith(MockitoExtension.class)
class ClaimTriggerTest {

  private static final Duration HOUR = Duration.ofHours(1);

  // ==================== WAKE-UP TESTS ====================

  @ParameterizedTest
  @ValueSource(ints = {1, 3, 50})
  @Timeout(value = 5, unit = TimeUnit.SECONDS)
  void givenWorkersFreedWhileTheClaimRan_whenAwait_thenReturnsTrueAtOnce(int completions) {
    // Given: a claim starts, then attempts finish before the loop waits (the lost-wake-up window)
    ClaimTrigger trigger = new ClaimTrigger();
    trigger.claimStarting();
    for (int index = 0; index < completions; index++) {
      trigger.workerFreed();
    }

    // When
    boolean freed = trigger.awaitWorkerFreed(HOUR);

    // Then: any number of completions ends one wait
    assertThat(freed).isTrue();
  }

  @Test
  @Timeout(value = 5, unit = TimeUnit.SECONDS)
  void givenWaitingLoop_whenAWorkerFrees_thenWaitEndsWithTrue() throws Exception {
    // Given: a loop parked in its wait on its own thread after a claim
    ClaimTrigger trigger = new ClaimTrigger();
    trigger.claimStarting();
    AtomicReference<Thread> loopThread = new AtomicReference<>();
    CountDownLatch started = new CountDownLatch(1);
    ExecutorService loop = Executors.newSingleThreadExecutor();
    Future<Boolean> wait = null;
    try {
      wait =
          loop.submit(() -> {
            loopThread.set(Thread.currentThread());
            started.countDown();
            return trigger.awaitWorkerFreed(HOUR);
          });
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      // The loop is blocked in the wait, so the event below must wake it (not pre-empt it)
      awaitParkedInWait(loopThread.get());

      // When
      trigger.workerFreed();

      // Then
      assertThat(wait.get(5, TimeUnit.SECONDS)).isTrue();
    } finally {
      BoundedShutdown.stopOrFail(loop, Duration.ofSeconds(5), wait);
    }
  }

  @Test
  void givenWorkerFreedBeforeTheClaim_whenAwaitWithZeroTimeout_thenFalse() {
    // Given: the completion was taken by the claim that started after it
    ClaimTrigger trigger = new ClaimTrigger();
    trigger.workerFreed();
    trigger.claimStarting();

    // When
    boolean freed = trigger.awaitWorkerFreed(Duration.ZERO);

    // Then
    assertThat(freed).isFalse();
  }

  @Test
  void givenNoCompletionSinceTheClaim_whenAwaitTimesOut_thenFalseAfterTheTimeout() {
    // Given
    ClaimTrigger trigger = new ClaimTrigger();
    trigger.claimStarting();

    // When
    long start = System.nanoTime();
    boolean freed = trigger.awaitWorkerFreed(Duration.ofMillis(20));
    Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

    // Then
    assertThat(freed).isFalse();
    assertThat(elapsed).isGreaterThanOrEqualTo(Duration.ofMillis(20));
  }

  // ==================== LIFECYCLE TESTS ====================

  @Test
  @Timeout(value = 5, unit = TimeUnit.SECONDS)
  void givenNewOrReopenedTrigger_whenAwait_thenFirstClaimDoesNotWait() {
    // Given: a trigger that has seen a claim, then a stop and a restart
    ClaimTrigger trigger = new ClaimTrigger();
    boolean firstWait = trigger.awaitWorkerFreed(HOUR);
    trigger.claimStarting();
    trigger.close();
    trigger.open();

    // When
    boolean afterRestart = trigger.awaitWorkerFreed(HOUR);

    // Then: neither the first round nor the first round after a restart waits
    assertThat(firstWait).isTrue();
    assertThat(afterRestart).isTrue();
  }

  @Test
  @Timeout(value = 5, unit = TimeUnit.SECONDS)
  void givenClosedTrigger_whenAwait_thenReturnsFalseAtOnce() {
    // Given
    ClaimTrigger trigger = new ClaimTrigger();
    trigger.claimStarting();
    trigger.close();

    // When
    boolean freed = trigger.awaitWorkerFreed(HOUR);

    // Then
    assertThat(freed).isFalse();
  }

  @Test
  @Timeout(value = 5, unit = TimeUnit.SECONDS)
  void givenWaitingLoop_whenClosed_thenWaitEnds() throws Exception {
    // Given
    ClaimTrigger trigger = new ClaimTrigger();
    trigger.claimStarting();
    AtomicReference<Thread> loopThread = new AtomicReference<>();
    CountDownLatch started = new CountDownLatch(1);
    ExecutorService loop = Executors.newSingleThreadExecutor();
    Future<Boolean> wait = null;
    try {
      wait =
          loop.submit(() -> {
            loopThread.set(Thread.currentThread());
            started.countDown();
            return trigger.awaitWorkerFreed(HOUR);
          });
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      // The loop is blocked in the wait, so the event below must wake it (not pre-empt it)
      awaitParkedInWait(loopThread.get());

      // When
      trigger.close();

      // Then
      assertThat(wait.get(5, TimeUnit.SECONDS)).isFalse();
    } finally {
      BoundedShutdown.stopOrFail(loop, Duration.ofSeconds(5), wait);
    }
  }

  // ==================== HELPERS ====================

  /**
   * Waits, bounded, until {@code thread} is parked in the timed condition wait of {@link
   * ClaimTrigger#awaitWorkerFreed}. Before it parks the thread can only block on the lock, which is
   * an untimed park, so {@code TIMED_WAITING} inside that method means the loop is waiting.
   */
  private static void awaitParkedInWait(Thread thread) {
    await()
        .atMost(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(5))
        .until(() ->
            thread.getState() == Thread.State.TIMED_WAITING
                && Arrays.stream(thread.getStackTrace())
                    .anyMatch(frame ->
                        frame.getClassName().equals(ClaimTrigger.class.getName())
                            && frame.getMethodName().equals("awaitWorkerFreed")));
  }

  @Test
  void givenReopenedTriggerAfterItsFirstClaim_whenAwait_thenWaitsForTheTimeoutAgain() {
    // Given
    ClaimTrigger trigger = new ClaimTrigger();
    trigger.close();
    trigger.open();
    trigger.claimStarting();

    // When
    long start = System.nanoTime();
    boolean freed = trigger.awaitWorkerFreed(Duration.ofMillis(20));

    // Then
    assertThat(freed).isFalse();
    assertThat(Duration.ofNanos(System.nanoTime() - start))
        .isGreaterThanOrEqualTo(Duration.ofMillis(20));
  }

  @Test
  void givenInterruptedLoop_whenAwait_thenFalseAndInterruptStatusKept() {
    // Given
    ClaimTrigger trigger = new ClaimTrigger();
    trigger.claimStarting();
    Thread.currentThread().interrupt();
    try {
      // When
      boolean freed = trigger.awaitWorkerFreed(HOUR);

      // Then
      assertThat(freed).isFalse();
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }
}
