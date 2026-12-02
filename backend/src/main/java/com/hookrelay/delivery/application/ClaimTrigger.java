package com.hookrelay.delivery.application;

import java.time.Duration;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Wakes the dispatcher's claim loop when a delivery worker frees up (remediation step R5.4b,
 * finding F2).
 *
 * <p>Workers report each finished attempt with {@link #workerFreed()}. The loop waits in {@link
 * #awaitWorkerFreed} until a worker freed up since its last claim, the timeout passes or the
 * trigger is {@link #close() closed}, and calls {@link #claimStarting()} before it computes its
 * free workers and claims. Completions coalesce: any number of them since the last claim ends one
 * wait, and the next claim takes every worker free at that moment. A completion while a claim runs
 * is never lost: it was not seen by that claim, so the next wait returns at once. After {@link
 * #open()} the first wait returns at once, so a started dispatcher claims without delay.
 *
 * <p>Thread-safe; the flags are guarded by one lock that is held only for a few field accesses or
 * while waiting on its condition.
 */
final class ClaimTrigger {

  private final ReentrantLock lock = new ReentrantLock();
  private final Condition freed = lock.newCondition();

  /**
   * Whether a worker freed up (or the trigger opened) since the last {@link #claimStarting()};
   * guarded by {@link #lock}.
   */
  private boolean claimDue = true;

  /** Whether waits return at once (the dispatcher is stopping); guarded by {@link #lock}. */
  private boolean closed;

  /** Records one finished attempt and wakes the waiting loop. Called on worker threads. */
  void workerFreed() {
    lock.lock();
    try {
      claimDue = true;
      freed.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Records that a claim starts now: the workers freed so far are taken by it, and the next {@link
   * #awaitWorkerFreed} waits for a later one. Call before computing the free workers.
   */
  void claimStarting() {
    lock.lock();
    try {
      claimDue = false;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Waits until a worker freed up since the last {@link #claimStarting()}, at most {@code timeout},
   * returning at once when that already happened or the trigger is closed. Never a sleep: the wait
   * ends as soon as a worker reports.
   *
   * @return {@code true} when a worker freed up since the last claim (or the trigger was opened
   *     since); {@code false} on timeout, closure or interruption (the interrupt status is
   *     restored)
   */
  boolean awaitWorkerFreed(Duration timeout) {
    long remaining = timeout.toNanos();
    lock.lock();
    try {
      while (!claimDue && !closed && remaining > 0) {
        remaining = freed.awaitNanos(remaining);
      }
      return claimDue;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    } finally {
      lock.unlock();
    }
  }

  /** Lets waits block again (the dispatcher started); the first wait returns at once. */
  void open() {
    lock.lock();
    try {
      closed = false;
      claimDue = true;
    } finally {
      lock.unlock();
    }
  }

  /** Ends the current wait and makes later waits return at once (the dispatcher stops). */
  void close() {
    lock.lock();
    try {
      closed = true;
      freed.signalAll();
    } finally {
      lock.unlock();
    }
  }
}
