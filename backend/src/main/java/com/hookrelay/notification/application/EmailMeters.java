package com.hookrelay.notification.application;

import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.notification.domain.FailureReason;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The lifecycle counter {@value HookRelayMeters#EMAIL_MESSAGES} ({@code docs/EMAIL_PLAN.md} Section
 * 13.1), shared by the enqueue service and the dispatch loop. Every tag value comes from a closed
 * set: an {@link EmailKind}, an {@link Outcome} and a reason code of an enum, lower-cased.
 *
 * <p>The counters of the two outcomes an alert reads ({@code failed} with every failure reason,
 * {@code enqueue_failed}) are registered at 0 for every kind when the instance starts, so a
 * Prometheus {@code increase()} sees the first failure; the others are registered on first use.
 */
public final class EmailMeters {

  /** The {@code outcome} of a lifecycle transition. */
  public enum Outcome {
    ENQUEUED,
    SENT,
    RETRIED,
    FAILED,
    CANCELLED,
    SUPPRESSED,
    ENQUEUE_FAILED;

    String tagValue() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  private final MeterRegistry registry;
  private final Map<String, Counter> counters = new ConcurrentHashMap<>();

  public EmailMeters(MeterRegistry registry) {
    this.registry = Objects.requireNonNull(registry, "registry");
    for (EmailKind kind : EmailKind.values()) {
      for (FailureReason reason : FailureReason.values()) {
        counter(kind, Outcome.FAILED, reason.tagValue());
      }
      counter(kind, Outcome.ENQUEUE_FAILED, HookRelayMeters.NONE);
    }
  }

  /** Counts one transition of a message of {@code kind}; {@code reason} null means none. */
  public void count(EmailKind kind, Outcome outcome, String reason) {
    counter(kind, outcome, reason == null ? HookRelayMeters.NONE : reason.toLowerCase(Locale.ROOT))
        .increment();
  }

  private Counter counter(EmailKind kind, Outcome outcome, String reasonTag) {
    String key = kind.tagValue() + '|' + outcome.tagValue() + '|' + reasonTag;
    return counters.computeIfAbsent(
        key,
        absent ->
            Counter.builder(HookRelayMeters.EMAIL_MESSAGES)
                .description("Transactional email lifecycle transitions")
                .tag(HookRelayMeters.KIND, kind.tagValue())
                .tag(HookRelayMeters.OUTCOME, outcome.tagValue())
                .tag(HookRelayMeters.REASON, reasonTag)
                .register(registry));
  }
}
