package com.hookrelay.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.ConnectException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.connection.CorrelationData.Confirm;
import org.springframework.amqp.rabbit.core.RabbitOperations.OperationsCallback;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Pure unit tests for {@link OutboxPublisher}: the confirm deadline, failure classification, the
 * poll loop and its stop rules, the adaptive round of remediation step R5.4b (finding F1) and the
 * throttled failure log (finding F5). Store and template are mocked and the round's clock is a
 * controlled counter; broker behaviour (confirms, returns, nacks, refused connections, an outage)
 * is proven against the real broker in {@code OutboxIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class OutboxPublisherTest {

  private static final String EXCHANGE = "hookrelay.events";
  private static final String ROUTING_KEY = "events.ingested";

  @Mock private OutboxStore store;
  @Mock private RabbitTemplate rabbitTemplate;

  private SimpleMeterRegistry registry;
  private final AtomicLong clock = new AtomicLong(1_000_000_000L);
  private final Logger publisherLogger = (Logger) LoggerFactory.getLogger(OutboxPublisher.class);
  private ListAppender<ILoggingEvent> logs;
  private Level previousLevel;

  @BeforeEach
  void setUp() {
    registry = new SimpleMeterRegistry();
    logs = new ListAppender<>();
    logs.start();
    previousLevel = publisherLogger.getLevel();
    publisherLogger.setLevel(Level.DEBUG);
    publisherLogger.addAppender(logs);
  }

  @AfterEach
  void tearDown() {
    publisherLogger.detachAppender(logs);
    publisherLogger.setLevel(previousLevel);
    logs.stop();
    registry.close();
  }

  // ==================== CONFIRM DEADLINE TESTS ====================

  @Test
  void givenConfirmNeverCompletes_whenPublishBatch_thenReleasedWithConfirmTimeoutWithinDeadline() {
    // Given: eight sends that never receive a confirm, and a 1 s confirm deadline; a wait of the
    // full deadline per row would take 8 s, far beyond the upper bound below
    OutboxPublisher publisher = publisher(25, 1);
    List<OutboxMessage> rows = rows(8);
    when(store.claimBatch(anyString(), eq(30), eq(25))).thenReturn(rows);
    runCallbacksOnTemplate();
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

    // When
    long started = System.nanoTime();
    int published = publisher.publishPendingMessages();
    Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

    // Then: one wait of about the deadline for the whole batch, every row released as timed out
    assertThat(published).isZero();
    assertThat(elapsed).isBetween(Duration.ofMillis(950), Duration.ofMillis(2500));
    verify(rabbitTemplate, times(8))
        .send(eq(EXCHANGE), eq(ROUTING_KEY), any(Message.class), any(CorrelationData.class));
    for (OutboxMessage row : rows) {
      verify(store)
          .releaseForRetry(
              eq(row.id()), anyString(), anyLong(), eq(PublishFailure.CONFIRM_TIMEOUT));
    }
    assertThat(failures("confirm_timeout")).isEqualTo(8.0);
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
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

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
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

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
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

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
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

    // When
    int published = publisher.publishPendingMessages();

    // Then
    assertThat(published).isZero();
    verify(store, times(3))
        .releaseForRetry(any(), anyString(), anyLong(), eq(PublishFailure.SEND_FAILED));
  }

  // ==================== RETRY DELAY TESTS (R9.2-GD2-DRAIN) ====================

  @Test
  void givenNoChannelObtainable_whenPublishingBatch_thenEveryRowReleasedWithZeroDelay() {
    // Given: three rows that already failed six times (their next backoff would be the 60 s cap)
    // and a template that cannot open a channel: the broker is unreachable, nothing was sent
    OutboxPublisher publisher = publisher(25, 5);
    List<OutboxMessage> rows = rows(3, 7);
    when(store.claimBatch(anyString(), eq(30), eq(25))).thenReturn(rows);
    when(rabbitTemplate.invoke(any()))
        .thenThrow(new AmqpConnectException(new ConnectException("Connection refused")));
    releaseSucceeds();
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

    // When
    int published = publisher.publishPendingMessages();

    // Then: every row is due again at once, still counted and recorded as send_failed
    assertThat(published).isZero();
    String owner = lockOwner();
    for (OutboxMessage row : rows) {
      verify(store).releaseForRetry(row.id(), owner, 0L, PublishFailure.SEND_FAILED);
    }
    assertThat(failures("send_failed")).isEqualTo(3.0);
    assertThat(lines(Level.WARN)).singleElement().asString().contains("retry=[0 s]");
  }

  @Test
  void givenSendFailsMidBatch_whenPublishing_thenUnsentRowsReleasedWithZeroDelay() {
    // Given: five rows at the backoff cap; the first two sends are confirmed, the third throws
    OutboxPublisher publisher = publisher(25, 5);
    List<OutboxMessage> rows = rows(5, 7);
    when(store.claimBatch(anyString(), eq(30), eq(25))).thenReturn(rows);
    runCallbacksOnTemplate();
    AtomicLong sends = new AtomicLong();
    doAnswer(
            call -> {
              if (sends.incrementAndGet() == 3) {
                throw new AmqpConnectException(new ConnectException("Connection reset"));
              }
              CorrelationData correlation = call.getArgument(3);
              correlation.getFuture().complete(new Confirm(true, null));
              return null;
            })
        .when(rabbitTemplate)
        .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    when(store.markPublished(any(), anyString())).thenAnswer(call -> call.getArgument(0));
    releaseSucceeds();
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

    // When
    int published = publisher.publishPendingMessages();

    // Then: the two confirmed rows are published; the row whose own send threw keeps its backoff
    // (its failure may be specific to it); the two rows never handed to the broker are due at once
    assertThat(published).isEqualTo(2);
    String owner = lockOwner();
    verify(store).releaseForRetry(rows.get(2).id(), owner, 60L, PublishFailure.SEND_FAILED);
    verify(store).releaseForRetry(rows.get(3).id(), owner, 0L, PublishFailure.SEND_FAILED);
    verify(store).releaseForRetry(rows.get(4).id(), owner, 0L, PublishFailure.SEND_FAILED);
    verify(store, times(3)).releaseForRetry(any(), anyString(), anyLong(), any());
    assertThat(failures("send_failed")).isEqualTo(3.0);
  }

  /** A broker answer for every send of a batch, and the reason it is recorded with. */
  enum BrokerAnswer {
    NACK(PublishFailure.NEGATIVE_CONFIRM),
    RETURN(PublishFailure.UNROUTABLE_RETURN),
    NO_CONFIRM(PublishFailure.CONFIRM_TIMEOUT);

    private final PublishFailure reason;

    BrokerAnswer(PublishFailure reason) {
      this.reason = reason;
    }
  }

  @ParameterizedTest
  @EnumSource(BrokerAnswer.class)
  void givenBrokerAnsweredWithFailure_whenPublishing_thenRowReleasedWithExponentialBackoff(
      BrokerAnswer answer) {
    // Given: one row at its first attempt and one at the backoff cap; the broker is reachable and
    // answers every send with a nack or a return, or with no confirm before the 1 s deadline
    OutboxPublisher publisher = publisher(25, 1);
    OutboxMessage first = rows(1, 1).getFirst();
    OutboxMessage capped = rows(1, 7).getFirst();
    when(store.claimBatch(anyString(), eq(30), eq(25))).thenReturn(List.of(first, capped));
    runCallbacksOnTemplate();
    doAnswer(
            call -> {
              CorrelationData correlation = call.getArgument(3);
              switch (answer) {
                case NACK -> correlation.getFuture().complete(new Confirm(false, "synthetic"));
                case RETURN -> {
                  correlation.setReturned(
                      new ReturnedMessage(
                          new Message(new byte[0]), 312, "NO_ROUTE", EXCHANGE, ROUTING_KEY));
                  correlation.getFuture().complete(new Confirm(true, null));
                }
                case NO_CONFIRM -> {
                  // the confirm never arrives
                }
              }
              return null;
            })
        .when(rabbitTemplate)
        .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    releaseSucceeds();
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

    // When
    publisher.publishPendingMessages();

    // Then: the backoff of row-specific failures is unchanged: 1 s after the first attempt, the
    // 60 s cap after the seventh
    String owner = lockOwner();
    verify(store).releaseForRetry(first.id(), owner, 1L, answer.reason);
    verify(store).releaseForRetry(capped.id(), owner, 60L, answer.reason);
  }

  @Test
  void givenBrokerUnreachable_whenPolling_thenOneBatchPerPollAndFailuresCounted() {
    // Given: an endless backlog of full batches, a round that may poll four more times at once,
    // and a broker that cannot be reached; every released row is due again at once
    OutboxPublisher publisher = roundPublisher(4);
    when(store.claimBatch(anyString(), eq(30), eq(2))).thenAnswer(call -> rows(2, 7));
    when(rabbitTemplate.invoke(any()))
        .thenThrow(new AmqpConnectException(new ConnectException("Connection refused")));
    releaseSucceeds();
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

    // When: three scheduled rounds, each of which the scheduler follows with poll-interval of rest
    publisher.scheduledPublish();
    publisher.scheduledPublish();
    publisher.scheduledPublish();

    // Then: no hot loop: each round claimed one batch and tried the broker once; every failed row
    // is counted (the input of HookRelayOutboxPublishFailureRatio) and none was published
    verify(store, times(3)).claimBatch(anyString(), anyInt(), anyInt());
    verify(store, times(3)).recoverExpiredLeases(2);
    verify(rabbitTemplate, times(3)).invoke(any());
    verify(store, times(6)).releaseForRetry(any(), anyString(), eq(0L), any());
    assertThat(failures("send_failed")).isEqualTo(6.0);
    assertThat(registry.get(OutboxPublisher.PUBLISHED_METRIC).counter().count()).isZero();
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
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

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
  void
      givenMarkFailsAfterAckAndNack_whenPublishBatch_thenNackedRowStillReleasedAndMarkFailurePropagates() {
    // Given: of two rows the first is confirmed and the second nacked; marking the first fails
    OutboxPublisher publisher = publisher(25, 5);
    List<OutboxMessage> rows = rows(2);
    when(store.claimBatch(anyString(), eq(30), eq(25))).thenReturn(rows);
    runCallbacksOnTemplate();
    AtomicLong sends = new AtomicLong();
    doAnswer(
            call -> {
              CorrelationData correlation = call.getArgument(3);
              correlation.getFuture().complete(new Confirm(sends.incrementAndGet() == 1, "nack"));
              return null;
            })
        .when(rabbitTemplate)
        .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    TransientDataAccessResourceException markFailure =
        new TransientDataAccessResourceException("mark failed");
    when(store.markPublished(any(), anyString())).thenThrow(markFailure);
    releaseSucceeds();

    // When / Then: the mark failure propagates, but the nacked row was released with its reason
    assertThatThrownBy(publisher::publishPendingMessages).isSameAs(markFailure);
    verify(store)
        .releaseForRetry(
            eq(rows.get(1).id()), anyString(), anyLong(), eq(PublishFailure.NEGATIVE_CONFIRM));
    verify(store, never()).releaseForRetry(eq(rows.get(0).id()), anyString(), anyLong(), any());
    assertThat(failures("negative_confirm")).isEqualTo(1.0);
  }

  @Test
  void givenReleaseUpdatesNoRow_whenPublishBatch_thenLeaseLostReportedAndNoRetryDelayLogged() {
    // Given: a nacked row whose lease another publisher took before the release
    OutboxPublisher publisher = publisher(25, 5);
    List<OutboxMessage> rows = rows(1);
    when(store.claimBatch(anyString(), eq(30), eq(25))).thenReturn(rows);
    runCallbacksOnTemplate();
    confirmEverySend(false);
    when(store.releaseForRetry(any(), anyString(), anyLong(), any())).thenReturn(false);
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

    // When
    publisher.publishPendingMessages();

    // Then: the broker failure keeps its count, the lost lease is counted separately, and the
    // failure line reports no retry delay
    assertThat(failures("negative_confirm")).isEqualTo(1.0);
    assertThat(failures("lease_lost")).isEqualTo(1.0);
    assertThat(lines(Level.WARN))
        .filteredOn(line -> line.startsWith("Outbox row not published"))
        .singleElement()
        .satisfies(line -> assertThat(line).contains("retry=[none, lease lost]"));
    assertThat(lines(Level.WARN))
        .anySatisfy(line -> assertThat(line).startsWith("Outbox row lease lost"));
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

  // ==================== ADAPTIVE ROUND TESTS ====================

  @Test
  void givenThreeSaturatedPollsOfBacklog_whenScheduledPublish_thenPollsAgainWithoutThePause() {
    // Given: batch size 2 and 20 batches per poll; 120 due rows, i.e. three full polls, then none
    OutboxPublisher publisher = roundPublisher(4);
    AtomicLong claims = new AtomicLong();
    when(store.claimBatch(anyString(), eq(30), eq(2)))
        .thenAnswer(call -> claims.incrementAndGet() <= 60 ? rows(2) : List.of());
    runCallbacksOnTemplate();
    confirmEverySend(true);
    when(store.markPublished(any(), anyString())).thenAnswer(call -> call.getArgument(0));
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

    // When: one scheduled invocation, which the scheduler follows with poll-interval of rest
    publisher.scheduledPublish();

    // Then: the three saturated polls and a fourth that found nothing ran back to back
    verify(store, times(61)).claimBatch(anyString(), anyInt(), anyInt());
    verify(store, times(4)).recoverExpiredLeases(2);
    assertThat(registry.get(OutboxPublisher.PUBLISHED_METRIC).counter().count()).isEqualTo(120.0);
  }

  /** Why a round of saturated polls ends, and the claims it made until then. */
  enum RoundEnd {
    /** Every poll saturated: the round stops after 1 + max-immediate-polls (2) polls. */
    MAX_IMMEDIATE_POLLS_REACHED(60),
    /** The second poll's first batch is short: no more due rows. */
    SHORT_BATCH(21),
    /** One row of the first poll's last batch is nacked: the broker is not keeping up. */
    FAILED_ROW(20),
    /** The first poll takes poll-interval: the database or broker is slow. */
    SLOW_POLL(20);

    private final int claims;

    RoundEnd(int claims) {
      this.claims = claims;
    }
  }

  @ParameterizedTest
  @EnumSource(RoundEnd.class)
  void givenStopCondition_whenScheduledPublish_thenRoundEndsThere(RoundEnd end) {
    // Given: an endless backlog of full batches of 2, at most 2 immediate polls
    OutboxPublisher publisher = roundPublisher(2);
    AtomicLong claims = new AtomicLong();
    when(store.claimBatch(anyString(), eq(30), eq(2)))
        .thenAnswer(call -> {
          long claim = claims.incrementAndGet();
          if (end == RoundEnd.SLOW_POLL && claim == 20) {
            clock.addAndGet(Duration.ofSeconds(1).toNanos());
          }
          return end == RoundEnd.SHORT_BATCH && claim == 21 ? rows(1) : rows(2);
        });
    runCallbacksOnTemplate();
    AtomicLong sends = new AtomicLong();
    doAnswer(
            call -> {
              CorrelationData correlation = call.getArgument(3);
              boolean nack = end == RoundEnd.FAILED_ROW && sends.incrementAndGet() == 40;
              correlation.getFuture().complete(new Confirm(!nack, nack ? "synthetic nack" : null));
              return null;
            })
        .when(rabbitTemplate)
        .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    when(store.markPublished(any(), anyString())).thenAnswer(call -> call.getArgument(0));
    lenient().when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

    // When
    publisher.scheduledPublish();

    // Then
    verify(store, times(end.claims)).claimBatch(anyString(), anyInt(), anyInt());
  }

  @Test
  void givenMaxImmediatePollsZero_whenScheduledPublish_thenOnePollPerRound() {
    // Given: the rollback setting and an endless backlog
    OutboxPublisher publisher = roundPublisher(0);
    when(store.claimBatch(anyString(), eq(30), eq(2))).thenAnswer(call -> rows(2));
    runCallbacksOnTemplate();
    confirmEverySend(true);
    when(store.markPublished(any(), anyString())).thenAnswer(call -> call.getArgument(0));
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

    // When
    publisher.scheduledPublish();

    // Then: exactly one poll of 20 batches, as before the adaptive round
    verify(store, times(20)).claimBatch(anyString(), anyInt(), anyInt());
  }

  @Test
  void givenSchedulingDisabled_whenScheduledPublish_thenNothingClaimed() {
    // Given
    OutboxPublisher publisher = publisher(2, 5);

    // When
    publisher.scheduledPublish();

    // Then
    verifyNoInteractions(store, rabbitTemplate);
  }

  // ==================== FAILURE LOG TESTS ====================

  @Test
  void
      givenFullBatchFailsWithOneReason_whenPublishedTwiceAMinuteApart_thenOneWarnPerMinuteWithExactHeldBackCount() {
    // Given: a broker that refuses every send, and 25 due rows per poll, each released for retry
    OutboxPublisher publisher = publisher(25, 5);
    when(store.claimBatch(anyString(), eq(30), eq(25))).thenAnswer(call -> rows(25));
    releaseSucceeds();
    when(rabbitTemplate.invoke(any()))
        .thenThrow(new AmqpConnectException(new ConnectException("Connection refused")));
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

    // When: two polls 59 s apart, then one a minute after the first
    publisher.publishPendingMessages();
    clock.addAndGet(Duration.ofSeconds(59).toNanos());
    publisher.publishPendingMessages();
    clock.addAndGet(Duration.ofSeconds(1).toNanos());
    publisher.publishPendingMessages();

    // Then: every row is counted, and logged once: two WARN lines, the second reporting exactly
    // the 49 rows logged at DEBUG since the first
    assertThat(failures("send_failed")).isEqualTo(75.0);
    assertThat(lines(Level.WARN))
        .hasSize(2)
        .allSatisfy(line -> assertThat(line).contains("reason=send_failed"));
    assertThat(lines(Level.WARN).get(0)).endsWith("sameReasonNotLoggedAtWarn=0");
    assertThat(lines(Level.WARN).get(1)).endsWith("sameReasonNotLoggedAtWarn=49");
    assertThat(lines(Level.DEBUG))
        .filteredOn(line -> line.startsWith("Outbox row not published"))
        .hasSize(73)
        .allSatisfy(line -> assertThat(line).contains("reason=send_failed"));
  }

  @Test
  void givenSendFailure_whenRowLogged_thenWarnCarriesOutboxIdInMdcAndExceptionAndMdcRestored() {
    // Given: a broker that refuses the send of one due row, which is then released for a retry
    OutboxPublisher publisher = publisher(25, 5);
    List<OutboxMessage> rows = rows(1);
    when(store.claimBatch(anyString(), eq(30), eq(25))).thenReturn(rows);
    AmqpConnectException refused =
        new AmqpConnectException(new ConnectException("Connection refused"));
    when(rabbitTemplate.invoke(any())).thenThrow(refused);
    releaseSucceeds();
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

    // When
    List<ILoggingEvent> warnings = warningsWithMdc(publisher::publishPendingMessages);

    // Then: the throttled WARN names the row in the MDC and carries the send's exception
    assertThat(warnings).hasSize(1);
    ILoggingEvent warning = warnings.getFirst();
    assertThat(warning.getMDCPropertyMap())
        .containsEntry("outboxId", rows.getFirst().id().toString());
    assertThat(warning.getThrowableProxy().getClassName())
        .isEqualTo(AmqpConnectException.class.getName());
    assertThat(warning.getFormattedMessage()).endsWith("sameReasonNotLoggedAtWarn=0");
    assertThat(MDC.get("outboxId")).isNull();
  }

  @Test
  void givenReleaseUpdatesNoRow_whenRowLogged_thenLeaseLostAndFailureWarnsBothCarryOutboxIdInMdc() {
    // Given: a nacked row whose lease another publisher took before the release (PR #32 M10)
    OutboxPublisher publisher = publisher(25, 5);
    List<OutboxMessage> rows = rows(1);
    when(store.claimBatch(anyString(), eq(30), eq(25))).thenReturn(rows);
    runCallbacksOnTemplate();
    confirmEverySend(false);
    when(store.releaseForRetry(any(), anyString(), anyLong(), any())).thenReturn(false);
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

    // When
    List<ILoggingEvent> warnings = warningsWithMdc(publisher::publishPendingMessages);

    // Then: one WARN per reason (each reason has its own throttle), both naming the row in the
    // MDC, and the MDC is restored afterwards
    assertThat(warnings)
        .extracting(ILoggingEvent::getFormattedMessage)
        .satisfiesExactly(
            leaseLost -> assertThat(leaseLost).startsWith("Outbox row lease lost"),
            notPublished ->
                assertThat(notPublished)
                    .startsWith("Outbox row not published")
                    .contains("retry=[none, lease lost]"));
    assertThat(warnings)
        .allSatisfy(line ->
            assertThat(line.getMDCPropertyMap())
                .containsEntry("outboxId", rows.getFirst().id().toString()));
    assertThat(MDC.get("outboxId")).isNull();
  }

  @Test
  void givenTwoReasonsInOneBatch_whenPublished_thenOneWarnLinePerReason() {
    // Given: of 4 rows the first two are nacked, the other two get no confirm before the deadline
    OutboxPublisher publisher = publisher(25, 1);
    when(store.claimBatch(anyString(), eq(30), eq(25))).thenReturn(rows(4));
    releaseSucceeds();
    runCallbacksOnTemplate();
    AtomicLong sends = new AtomicLong();
    doAnswer(
            call -> {
              CorrelationData correlation = call.getArgument(3);
              if (sends.incrementAndGet() <= 2) {
                correlation.getFuture().complete(new Confirm(false, "synthetic nack"));
              }
              return null;
            })
        .when(rabbitTemplate)
        .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    when(store.backlogSample()).thenReturn(new BacklogSample(0, 0, 0, 0));

    // When
    publisher.publishPendingMessages();

    // Then
    assertThat(failures("negative_confirm")).isEqualTo(2.0);
    assertThat(failures("confirm_timeout")).isEqualTo(2.0);
    assertThat(lines(Level.WARN))
        .hasSize(2)
        .anySatisfy(line -> assertThat(line).contains("reason=negative_confirm"))
        .anySatisfy(line -> assertThat(line).contains("reason=confirm_timeout"));
  }

  // ==================== HELPERS ====================

  /** Every release for retry updates its row (this publisher still holds the lease). */
  /** Runs {@code action} and returns the WARN lines it logged, each with its MDC captured. */
  private List<ILoggingEvent> warningsWithMdc(Runnable action) {
    ListAppender<ILoggingEvent> withContext =
        new ListAppender<>() {
          @Override
          protected void append(ILoggingEvent line) {
            line.prepareForDeferredProcessing();
            super.append(line);
          }
        };
    withContext.start();
    publisherLogger.addAppender(withContext);
    try {
      action.run();
      return withContext.list.stream().filter(line -> line.getLevel() == Level.WARN).toList();
    } finally {
      publisherLogger.detachAppender(withContext);
      withContext.stop();
    }
  }

  private void releaseSucceeds() {
    when(store.releaseForRetry(any(), anyString(), anyLong(), any())).thenReturn(true);
  }

  /**
   * A scheduled publisher (scheduling enabled, 1 s poll interval) with batch size 2, 20 batches per
   * poll and {@code maxImmediatePolls}, on the controlled clock.
   */
  private OutboxPublisher roundPublisher(int maxImmediatePolls) {
    OutboxProperties properties =
        new OutboxProperties(true, true, null, 2, 20, maxImmediatePolls, 30, 5, 60, null);
    return new OutboxPublisher(
        store, rabbitTemplate, properties, registry, EXCHANGE, ROUTING_KEY, clock::get);
  }

  private List<String> lines(Level level) {
    return logs.list.stream()
        .filter(event -> event.getLevel() == level)
        .map(ILoggingEvent::getFormattedMessage)
        .toList();
  }

  private OutboxPublisher publisher(int batchSize, int confirmTimeoutSeconds) {
    OutboxProperties properties =
        new OutboxProperties(
            true, false, null, batchSize, 20, null, 30, confirmTimeoutSeconds, 60, null);
    return new OutboxPublisher(
        store, rabbitTemplate, properties, registry, EXCHANGE, ROUTING_KEY, clock::get);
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
    return rows(count, 1);
  }

  /**
   * {@code count} claimed rows whose {@code publish_attempts}, the claim included, is {@code
   * attempts}.
   */
  private static List<OutboxMessage> rows(int count, int attempts) {
    return IntStream.range(0, count)
        .mapToObj(index -> new OutboxMessage(UUID.randomUUID(), "{\"synthetic\":true}", attempts))
        .toList();
  }

  /** The lease owner the publisher passed to its claims. */
  private String lockOwner() {
    ArgumentCaptor<String> owner = ArgumentCaptor.forClass(String.class);
    verify(store, atLeastOnce()).claimBatch(owner.capture(), anyInt(), anyInt());
    return owner.getValue();
  }

  private double failures(String reason) {
    return registry
        .get(OutboxPublisher.PUBLISH_FAILURES_METRIC)
        .tag("reason", reason)
        .counter()
        .count();
  }
}
