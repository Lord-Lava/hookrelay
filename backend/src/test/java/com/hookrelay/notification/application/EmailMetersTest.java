package com.hookrelay.notification.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.notification.application.EmailMeters.Outcome;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.notification.domain.FailureReason;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Pure unit tests for {@link EmailMeters} ({@code docs/EMAIL_PLAN.md} Section 13.1): the counters
 * an alert reads exist at 0 from the start, and every tag value comes from a closed set.
 */
class EmailMetersTest {

  private final MeterRegistry registry = new SimpleMeterRegistry();

  // ==================== REGISTRATION TESTS ====================

  @Test
  void givenNewInstance_whenStarted_thenEveryFailureCounterExistsAtZero() {
    // When
    new EmailMeters(registry);

    // Then: every kind with every failure reason, and enqueue_failed with no reason
    int kinds = EmailKind.values().length;
    List<Counter> failed = counters("failed");
    assertThat(failed).hasSize(kinds * FailureReason.values().length);
    assertThat(failed).allSatisfy(counter -> assertThat(counter.count()).isZero());
    assertThat(counters("enqueue_failed")).hasSize(kinds);
    assertThat(counters("enqueue_failed"))
        .allSatisfy(counter -> assertThat(counter.getId().getTag("reason")).isEqualTo("none"));
    assertThat(counters("sent")).isEmpty();
  }

  @Test
  void givenFirstFailureOfAKind_whenCounted_thenTheExistingCounterIsIncrementedFromZero() {
    // Given
    EmailMeters meters = new EmailMeters(registry);

    // When
    meters.count(EmailKind.API_KEY_CREATED, Outcome.FAILED, "EXPIRED");

    // Then: no new series, so a Prometheus increase() sees the first failure
    int before = counters("failed").size();
    assertThat(before).isEqualTo(EmailKind.values().length * FailureReason.values().length);
    assertThat(
            registry
                .get(HookRelayMeters.EMAIL_MESSAGES)
                .tags("kind", "api_key_created", "outcome", "failed", "reason", "expired")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  // ==================== TAG TESTS ====================

  @Test
  void givenOtherOutcomes_whenCounted_thenRegisteredOnFirstUseWithLowerCaseTags() {
    // Given
    EmailMeters meters = new EmailMeters(registry);

    // When
    meters.count(EmailKind.INVITATION, Outcome.SENT, null);
    meters.count(EmailKind.INVITATION, Outcome.SENT, null);
    meters.count(EmailKind.INVITATION, Outcome.CANCELLED, "TOKEN_REPLACED");

    // Then
    assertThat(
            registry
                .get(HookRelayMeters.EMAIL_MESSAGES)
                .tags("kind", "invitation", "outcome", "sent", "reason", "none")
                .counter()
                .count())
        .isEqualTo(2.0);
    assertThat(
            registry
                .get(HookRelayMeters.EMAIL_MESSAGES)
                .tags("kind", "invitation", "outcome", "cancelled", "reason", "token_replaced")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void givenEveryOutcome_whenTagged_thenLowerCaseAndWithinTheDocumentedSet() {
    // When
    List<String> tags = Arrays.stream(Outcome.values()).map(Outcome::tagValue).toList();

    // Then: the set of docs/observability.md
    assertThat(tags)
        .containsExactly(
            "enqueued", "sent", "retried", "failed", "cancelled", "suppressed", "enqueue_failed");
  }

  private List<Counter> counters(String outcome) {
    return registry.find(HookRelayMeters.EMAIL_MESSAGES).tag("outcome", outcome).counters().stream()
        .toList();
  }
}
