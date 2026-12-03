package com.hookrelay.delivery.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.application.EventFanoutService;
import com.hookrelay.delivery.application.FanoutProperties;
import com.hookrelay.delivery.repository.FanoutStore;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;

/**
 * Pure unit tests for the meters {@link FanoutConsumer} registers when it is built. Message
 * handling against a real broker and database is covered by {@code FanoutIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class FanoutConsumerTest {

  @Mock private ConnectionFactory connectionFactory;
  @Mock private EventNotificationParser parser;
  @Mock private EventFanoutService service;
  @Mock private FanoutStore store;

  private SimpleMeterRegistry meters;
  private FanoutConsumer consumer;

  @BeforeEach
  void createConsumer() {
    meters = new SimpleMeterRegistry();
    consumer =
        new FanoutConsumer(
            connectionFactory,
            parser,
            service,
            store,
            new FanoutProperties(true, true, Instant.EPOCH, 1, 1, null),
            meters,
            "hookrelay.events.ingested.v1",
            2);
  }

  @AfterEach
  void destroyConsumer() {
    consumer.destroy();
  }

  // ==================== METER REGISTRATION TESTS ====================

  @ParameterizedTest
  @EnumSource(FanoutConsumer.Outcome.class)
  void givenNewConsumer_whenNothingHandled_thenOutcomeCounterRegisteredAtZero(
      FanoutConsumer.Outcome outcome) {
    // Given: the consumer built in setUp, never started

    // When
    Counter counter =
        meters.find(FanoutConsumer.MESSAGES_METRIC).tag("outcome", outcome.tag()).counter();

    // Then: the series exists before the first occurrence, so increase() sees that occurrence
    assertThat(counter).as(outcome.tag()).isNotNull();
    assertThat(counter.count()).isZero();
  }

  @Test
  void givenNewConsumer_whenMessageCountersListed_thenExactlyTheCataloguedOutcomes() {
    // Given: the outcomes docs/observability.md catalogues for hookrelay.fanout.messages
    String[] catalogued = {
      "created",
      "duplicate",
      "rejected",
      "transient_failure",
      "acknowledgement_failure",
      "contention_requeued",
      "rejection_record_failure",
      "requeue_count_evicted"
    };

    // When
    var registered =
        meters.find(FanoutConsumer.MESSAGES_METRIC).counters().stream()
            .map(counter -> counter.getId().getTag("outcome"))
            .toList();

    // Then
    assertThat(registered).containsExactlyInAnyOrder(catalogued);
    assertThat(Arrays.stream(FanoutConsumer.Outcome.values()).map(FanoutConsumer.Outcome::tag))
        .containsExactlyInAnyOrder(catalogued);
  }

  @Test
  void givenTrackingCapacityExceeded_whenAnotherMessageCounted_thenEvictionCallbackRuns() {
    // Given: room for two message IDs
    int[] evictions = {0};
    FanoutConsumer.RequeueCounts counts = new FanoutConsumer.RequeueCounts(2, () -> evictions[0]++);
    counts.increment("first");
    counts.increment("second");

    // When
    int third = counts.increment("third");

    // Then: the ID tracked longest is forgotten and the eviction is reported once
    assertThat(third).isOne();
    assertThat(evictions[0]).isOne();
    assertThat(counts.size()).isEqualTo(2);
    assertThat(counts.increment("first")).as("the evicted ID starts a fresh budget").isOne();
  }
}
