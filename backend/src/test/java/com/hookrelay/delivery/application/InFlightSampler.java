package com.hookrelay.delivery.application;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Samples, every {@value #INTERVAL_MILLIS} ms on its own thread, how many deliveries are {@code
 * IN_PROGRESS} under one lease owner, and keeps the maximum (criterion H3). The query is the one
 * named by the acceptance criterion; it reads PostgreSQL, not the dispatcher's own counter.
 */
final class InFlightSampler implements AutoCloseable {

  private static final long INTERVAL_MILLIS = 20;

  private final JdbcTemplate jdbc;
  private final String leaseOwner;
  private final AtomicInteger maximum = new AtomicInteger();
  private final AtomicInteger samples = new AtomicInteger();
  private final AtomicReference<RuntimeException> failure = new AtomicReference<>();
  private final CountDownLatch stopped = new CountDownLatch(1);
  private final Thread sampler;

  private InFlightSampler(JdbcTemplate jdbc, String leaseOwner) {
    this.jdbc = jdbc;
    this.leaseOwner = leaseOwner;
    this.sampler = Thread.ofPlatform().daemon().name("in-flight-sampler").start(this::sample);
  }

  static InFlightSampler start(JdbcTemplate jdbc, String leaseOwner) {
    return new InFlightSampler(jdbc, leaseOwner);
  }

  /** Largest {@code IN_PROGRESS} count observed so far. */
  int maximum() {
    rethrowFailure();
    return maximum.get();
  }

  int samples() {
    return samples.get();
  }

  @Override
  public void close() {
    stopped.countDown();
    try {
      sampler.join(Duration.ofSeconds(5));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
    rethrowFailure();
  }

  private void sample() {
    try {
      do {
        Integer inProgress =
            jdbc.queryForObject(
                "SELECT count(*) FROM deliveries WHERE status='IN_PROGRESS' AND lease_owner=?",
                Integer.class,
                leaseOwner);
        maximum.accumulateAndGet(inProgress == null ? 0 : inProgress, Math::max);
        samples.incrementAndGet();
      } while (!stopped.await(INTERVAL_MILLIS, TimeUnit.MILLISECONDS));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException sqlFailure) {
      failure.set(sqlFailure);
    }
  }

  private void rethrowFailure() {
    RuntimeException sqlFailure = failure.get();
    if (sqlFailure != null) {
      throw new IllegalStateException("In-flight sampler failed", sqlFailure);
    }
  }
}
