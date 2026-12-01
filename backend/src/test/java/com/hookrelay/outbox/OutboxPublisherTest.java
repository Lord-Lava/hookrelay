package com.hookrelay.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.ConnectException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.connection.CorrelationData.Confirm;
import org.springframework.amqp.rabbit.core.RabbitOperations.OperationsCallback;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Pure unit tests for {@link OutboxPublisher}: the confirm deadline, failure classification, the
 * poll loop and its stop rules. Store and template are mocked; broker behaviour (confirms, returns,
 * nacks, refused connections) is proven against the real broker in {@code OutboxIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class OutboxPublisherTest {

  private static final String EXCHANGE = "hookrelay.events";
  private static final String ROUTING_KEY = "events.ingested";

  @Mock private OutboxStore store;
  @Mock private RabbitTemplate rabbitTemplate;

  private SimpleMeterRegistry registry;

  @BeforeEach
  void setUp() {
    registry = new SimpleMeterRegistry();
  }

  @AfterEach
  void tearDown() {
    registry.close();
  }

  // ==================== CONFIRM DEADLINE TESTS ====================

  @Test
  void givenConfirmNeverCompletes_whenPublishBatch_thenReleasedWithConfirmTimeoutWithinDeadline() {
    // Given: sends that never receive a confirm, and a 1 s confirm deadline
    OutboxPublisher publisher = publisher(25, 1);
    List<OutboxMessage> rows = rows(2);
    when(store.claimBatch(anyString(), eq(30), eq(25))).thenReturn(rows);
    runCallbacksOnTemplate();
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0));

    // When
    long started = System.nanoTime();
    int published = publisher.publishPendingMessages();
    Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

    // Then: one wait of about the deadline for the whole batch, every row released as timed out
    assertThat(published).isZero();
    assertThat(elapsed).isBetween(Duration.ofMillis(950), Duration.ofMillis(2500));
    verify(rabbitTemplate, times(2))
        .send(eq(EXCHANGE), eq(ROUTING_KEY), any(Message.class), any(CorrelationData.class));
    for (OutboxMessage row : rows) {
      verify(store)
          .releaseForRetry(
              eq(row.id()), anyString(), anyLong(), eq(PublishFailure.CONFIRM_TIMEOUT));
    }
    assertThat(failures("confirm_timeout")).isEqualTo(2.0);
    // Then: a batch that published nothing ends the poll
    verify(store, times(1)).claimBatch(anyString(), anyInt(), anyInt());
  }

  // ==================== CLASSIFICATION TESTS ====================

  @ParameterizedTest(name = "{displayName} [confirm={0}, returned={1} -> {2}]")
  @CsvSource({
    "ACK, false, published",
    "NACK, false, negative_confirm",
    "ACK, true, unroutable_return",
    "NACK, true, unroutable_return",
    "NONE, false, confirm_timeout",
    "NONE, true, unroutable_return"
  })
  void givenAckNackReturnedAndTimeout_whenClassify_thenBoundedReasonCodes(
      String confirmState, boolean returned, String expected) {
    // Given
    Confirm confirm =
        switch (confirmState) {
          case "ACK" -> new Confirm(true, null);
          case "NACK" -> new Confirm(false, "synthetic nack");
          default -> null;
        };
    ReturnedMessage returnedMessage =
        returned
            ? new ReturnedMessage(new Message(new byte[0]), 312, "NO_ROUTE", EXCHANGE, "unbound")
            : null;

    // When
    Optional<PublishFailure> failure = OutboxPublisher.classify(confirm, returnedMessage);

    // Then: either published or one of the bounded codes
    assertThat(failure.map(PublishFailure::code).orElse("published")).isEqualTo(expected);
    assertThat(Arrays.stream(PublishFailure.values()).map(PublishFailure::code))
        .containsExactly(
            "negative_confirm", "unroutable_return", "confirm_timeout", "send_failed", "lease_lost")
        .allSatisfy(code -> assertThat(code).matches("[a-z_]{1,40}"));
  }

  // ==================== POLL LOOP TESTS ====================

  @Test
  void givenFullBatchesConfirmed_whenPublishPendingMessages_thenLoopsUntilShortBatch() {
    // Given: batch size 2; the store returns a full batch, then a short one
    OutboxPublisher publisher = publisher(2, 5);
    List<OutboxMessage> first = rows(2);
    List<OutboxMessage> second = rows(1);
    when(store.claimBatch(anyString(), eq(30), eq(2))).thenReturn(first).thenReturn(second);
    runCallbacksOnTemplate();
    confirmEverySend(true);
    when(store.markPublished(any(), anyString())).thenAnswer(call -> call.getArgument(0));
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0));

    // When
    int published = publisher.publishPendingMessages();

    // Then: two batches, every row marked, no third claim after the short batch
    assertThat(published).isEqualTo(3);
    verify(store, times(2)).claimBatch(anyString(), anyInt(), anyInt());
    verify(store, never()).releaseForRetry(any(), anyString(), anyLong(), any());
    assertThat(registry.get(OutboxPublisher.PUBLISHED_METRIC).counter().count()).isEqualTo(3.0);
    assertThat(registry.get(OutboxPublisher.BATCH_METRIC).timer().count()).isEqualTo(2);
  }

  @Test
  void givenMaxBatchesPerPollReached_whenEveryBatchFull_thenPollStopsAtTheCap() {
    // Given: batch size 1, at most 20 batches per poll, an endless backlog
    OutboxPublisher publisher = publisher(1, 5);
    when(store.claimBatch(anyString(), eq(30), eq(1))).thenAnswer(call -> rows(1));
    runCallbacksOnTemplate();
    confirmEverySend(true);
    when(store.markPublished(any(), anyString())).thenAnswer(call -> call.getArgument(0));
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0));

    // When
    int published = publisher.publishPendingMessages();

    // Then
    assertThat(published).isEqualTo(20);
    verify(store, times(20)).claimBatch(anyString(), anyInt(), anyInt());
  }

  @Test
  void givenFirstSendFails_whenPublishBatch_thenRemainingRowsNotSentAndPollStops() {
    // Given: a full batch of 25 and a broker that refuses the first send
    OutboxPublisher publisher = publisher(25, 5);
    List<OutboxMessage> rows = rows(25);
    when(store.claimBatch(anyString(), eq(30), eq(25))).thenReturn(rows);
    runCallbacksOnTemplate();
    doThrow(new AmqpConnectException(new ConnectException("Connection refused")))
        .when(rabbitTemplate)
        .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0));

    // When
    int published = publisher.publishPendingMessages();

    // Then: one send attempt, every row released as send_failed, no second claim
    assertThat(published).isZero();
    verify(rabbitTemplate, times(1))
        .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    verify(store, times(25))
        .releaseForRetry(any(), anyString(), anyLong(), eq(PublishFailure.SEND_FAILED));
    verify(store, times(1)).claimBatch(anyString(), anyInt(), anyInt());
    assertThat(failures("send_failed")).isEqualTo(25.0);
  }

  @Test
  void givenNoChannelAvailable_whenPublishBatch_thenEveryRowReleasedAsSendFailed() {
    // Given: the template cannot open a channel at all
    OutboxPublisher publisher = publisher(25, 5);
    List<OutboxMessage> rows = rows(3);
    when(store.claimBatch(anyString(), eq(30), eq(25))).thenReturn(rows);
    when(rabbitTemplate.invoke(any()))
        .thenThrow(new AmqpConnectException(new ConnectException("Connection refused")));
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0));

    // When
    int published = publisher.publishPendingMessages();

    // Then
    assertThat(published).isZero();
    verify(store, times(3))
        .releaseForRetry(any(), anyString(), anyLong(), eq(PublishFailure.SEND_FAILED));
  }

  @Test
  void givenLeaseLostBeforeMark_whenPublishBatch_thenLossCountedAndRowNotReleased() {
    // Given: both rows confirmed, but only the first is still leased at mark time
    OutboxPublisher publisher = publisher(25, 5);
    List<OutboxMessage> rows = rows(2);
    when(store.claimBatch(anyString(), eq(30), eq(25))).thenReturn(rows);
    runCallbacksOnTemplate();
    confirmEverySend(true);
    when(store.markPublished(any(), anyString())).thenReturn(List.of(rows.getFirst().id()));
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0));

    // When
    int published = publisher.publishPendingMessages();

    // Then: the lost row is counted, not released (another owner holds it)
    assertThat(published).isEqualTo(1);
    assertThat(failures("lease_lost")).isEqualTo(1.0);
    verify(store, never()).releaseForRetry(any(), anyString(), anyLong(), any());
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<UUID>> marked = ArgumentCaptor.forClass(List.class);
    verify(store).markPublished(marked.capture(), anyString());
    assertThat(marked.getValue()).containsExactly(rows.get(0).id(), rows.get(1).id());
  }

  @Test
  void givenActiveTransaction_whenPublishPendingMessages_thenRefusedBeforeAnyClaimOrSend() {
    // Given
    OutboxPublisher publisher = publisher(25, 5);
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      // When / Then
      assertThatThrownBy(publisher::publishPendingMessages)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("must not run inside a database transaction");
      verifyNoInteractions(store, rabbitTemplate);
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }

  // ==================== HELPERS ====================

  private OutboxPublisher publisher(int batchSize, int confirmTimeoutSeconds) {
    OutboxProperties properties =
        new OutboxProperties(true, false, null, batchSize, 20, 30, confirmTimeoutSeconds, 60, null);
    return new OutboxPublisher(store, rabbitTemplate, properties, registry, EXCHANGE, ROUTING_KEY);
  }

  /** {@code invoke} runs its callback against the mocked template, as one channel would. */
  private void runCallbacksOnTemplate() {
    when(rabbitTemplate.invoke(any()))
        .thenAnswer(call -> call.<OperationsCallback<?>>getArgument(0).doInRabbit(rabbitTemplate));
  }

  private void confirmEverySend(boolean ack) {
    doAnswer(
            call -> {
              CorrelationData correlation = call.getArgument(3);
              correlation.getFuture().complete(new Confirm(ack, null));
              return null;
            })
        .when(rabbitTemplate)
        .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
  }

  private static List<OutboxMessage> rows(int count) {
    return IntStream.range(0, count)
        .mapToObj(index -> new OutboxMessage(UUID.randomUUID(), "{\"synthetic\":true}", 1))
        .toList();
  }

  private double failures(String reason) {
    return registry
        .get(OutboxPublisher.PUBLISH_FAILURES_METRIC)
        .tag("reason", reason)
        .counter()
        .count();
  }
}
