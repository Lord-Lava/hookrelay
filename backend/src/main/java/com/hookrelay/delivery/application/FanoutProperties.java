package com.hookrelay.delivery.application;

import java.time.Instant;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Fan-out consumer settings ({@code hookrelay.fanout.*}, ADR-013).
 *
 * @param enabled whether the consumer runs
 * @param rolloutReviewed the operator's confirmation that the legacy backlog was reviewed
 * @param acceptEventsFrom events created before this instant are rejected as historical
 * @param concurrency listener threads, 1 to 8
 * @param prefetch unacknowledged messages per listener, 1 to 50
 * @param contentionMaxRedeliveries how often one instance requeues a message whose fan-out failed
 *     on database contention (a lock or statement timeout, a deadlock) before it rejects it as
 *     {@code CONTENTION_EXHAUSTED}; 1 to {@value #MAX_CONTENTION_REDELIVERIES}, default {@value
 *     #DEFAULT_CONTENTION_MAX_REDELIVERIES} (remediation step R5.5; approved 2026-12-02)
 */
@ConfigurationProperties("hookrelay.fanout")
public record FanoutProperties(
    boolean enabled,
    boolean rolloutReviewed,
    Instant acceptEventsFrom,
    int concurrency,
    int prefetch,
    Integer contentionMaxRedeliveries) {

  /** Default of {@code contention-max-redeliveries}. */
  public static final int DEFAULT_CONTENTION_MAX_REDELIVERIES = 10;

  /** Largest {@code contention-max-redeliveries}. */
  public static final int MAX_CONTENTION_REDELIVERIES = 100;

  public FanoutProperties {
    contentionMaxRedeliveries =
        contentionMaxRedeliveries == null
            ? DEFAULT_CONTENTION_MAX_REDELIVERIES
            : contentionMaxRedeliveries;
    if (concurrency < 1 || concurrency > 8 || prefetch < 1 || prefetch > 50)
      throw new IllegalArgumentException("Fan-out concurrency or prefetch outside bounds");
    if (contentionMaxRedeliveries < 1 || contentionMaxRedeliveries > MAX_CONTENTION_REDELIVERIES)
      throw new IllegalArgumentException(
          "hookrelay.fanout.contention-max-redeliveries must be from 1 to "
              + MAX_CONTENTION_REDELIVERIES);
    if (enabled && (!rolloutReviewed || acceptEventsFrom == null))
      throw new IllegalArgumentException("Fan-out requires reviewed rollout and an event cutoff");
  }
}
