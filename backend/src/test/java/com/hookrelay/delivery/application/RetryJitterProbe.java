package com.hookrelay.delivery.application;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Child-JVM probe for {@link RetryJitterSourceTest}: builds the retry scheduler exactly as Spring
 * does (the {@link RetrySchedulerConfiguration} bean method, on the main thread), then computes
 * {@value #SAMPLES} retry delays on a fresh worker thread, as the dispatcher's delivery workers and
 * housekeeping threads do, and prints them on one line prefixed with {@value #PREFIX}.
 */
final class RetryJitterProbe {

  static final String PREFIX = "JITTER";
  static final int SAMPLES = 16;

  /** Cycle attempt 4: step 30 min, so each delay is one of 1,801 values in [900 s, 2,700 s]. */
  static final int CYCLE_ATTEMPT = 4;

  private RetryJitterProbe() {}

  public static void main(String[] args) throws InterruptedException {
    RetryScheduler scheduler =
        new RetrySchedulerConfiguration().retryScheduler(RetryPolicyProperties.defaults());
    Instant now = Instant.parse("2026-01-01T00:00:00Z");
    Instant deadline = now.plusSeconds(86_400);
    List<Long> delays = new ArrayList<>();
    Thread worker =
        Thread.ofPlatform()
            .name("delivery-worker-0")
            .start(() -> {
              for (int sample = 0; sample < SAMPLES; sample++) {
                Instant next = scheduler.nextAttemptAt(CYCLE_ATTEMPT, null, now, deadline);
                delays.add(next.getEpochSecond() - now.getEpochSecond());
              }
            });
    worker.join();
    System.out.println(
        PREFIX + " " + delays.stream().map(String::valueOf).collect(Collectors.joining(" ")));
  }
}
