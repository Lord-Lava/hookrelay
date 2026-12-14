package com.hookrelay.delivery.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hookrelay.common.logging.LogContext;
import com.hookrelay.delivery.application.EventFanoutService;
import com.hookrelay.delivery.application.EventNotification;
import com.hookrelay.delivery.application.FanoutProperties;
import com.hookrelay.delivery.repository.FanoutStore;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.AlreadyClosedException;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ShutdownSignalException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.AmqpTimeoutException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.dao.CannotAcquireLockException;

/**
 * Pure unit tests for the meters {@link FanoutConsumer} registers when it is built and for the log
 * level of a message it cannot settle with the broker (game day R9.2-D9). Message handling against
 * a real broker and database is covered by {@code FanoutIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class FanoutConsumerTest {

  @Mock private ConnectionFactory connectionFactory;
  @Mock private EventNotificationParser parser;
  @Mock private EventFanoutService service;
  @Mock private FanoutStore store;
  @Mock private Channel channel;

  /** The reply text RabbitMQ sends when it stops; never logged (the class logs no broker text). */
  private static final String BROKER_STOP_TEXT =
      "CONNECTION_FORCED - broker forced connection closure with reason 'shutdown'";

  private static final String BODY_MARKER = "payload-marker-never-logged";

  private final Logger consumerLogger = (Logger) LoggerFactory.getLogger(FanoutConsumer.class);
  private ListAppender<ILoggingEvent> logs;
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
    logs = new ListAppender<>();
    logs.start();
    consumerLogger.addAppender(logs);
  }

  @AfterEach
  void destroyConsumer() {
    consumerLogger.detachAppender(logs);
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

  // ==================== SETTLEMENT FAILURE TESTS (R9.2-D9) ====================

  /**
   * What a settlement that cannot reach the broker throws: Spring AMQP's cached channel refuses an
   * ack, nack or reject on a closed channel with {@code IllegalStateException}, on a closed
   * publisher-callback channel with {@link AmqpException} (what {@code
   * ConsumerCrashFailureInjectionTest} sees), and throws {@link AmqpConnectException} when it
   * cannot reopen the channel because the broker is down (a broker stop, as in GD-1); the RabbitMQ
   * client throws {@link AlreadyClosedException} for a closed connection and {@link
   * ShutdownSignalException} for a closed channel.
   */
  static Stream<Arguments> closedChannelFailures() {
    ShutdownSignalException brokerStop =
        new ShutdownSignalException(
            true,
            false,
            new AMQP.Connection.Close.Builder().replyCode(320).replyText(BROKER_STOP_TEXT).build(),
            "connection");
    ShutdownSignalException channelClosed =
        new ShutdownSignalException(
            false,
            false,
            new AMQP.Channel.Close.Builder()
                .replyCode(406)
                .replyText("PRECONDITION_FAILED - unknown delivery tag 7")
                .build(),
            "channel");
    return Stream.of(
        Arguments.of(
            new IllegalStateException("Channel closed; cannot ack/nack"),
            "channel closed (IllegalStateException)"),
        Arguments.of(
            new AmqpException("PublisherCallbackChannel is closed"),
            "channel closed (AmqpException)"),
        Arguments.of(
            new AmqpConnectException(new ConnectException("Connection refused")),
            "broker unreachable (AmqpConnectException)"),
        Arguments.of(new AmqpTimeoutException("timed out"), "AMQP failure (AmqpTimeoutException)"),
        Arguments.of(
            new AlreadyClosedException(brokerStop),
            "connection closed by the broker, reply code 320 (AlreadyClosedException)"),
        Arguments.of(
            channelClosed,
            "channel closed by the broker, reply code 406 (ShutdownSignalException)"),
        Arguments.of(
            new IOException("channel error", channelClosed),
            "channel closed by the broker, reply code 406 (IOException)"));
  }

  @ParameterizedTest
  @MethodSource("closedChannelFailures")
  void givenChannelClosedUnderTheListener_whenAcknowledgementFails_thenWarnsWithReasonNotError(
      Exception failure, String reason) throws IOException {
    // Given: the fan-out committed, then the broker closed the channel before the acknowledgement
    Message message = message();
    when(parser.parse(message)).thenReturn(notification());
    when(service.process(any())).thenReturn(EventFanoutService.Result.CREATED);
    doThrow(failure).when(channel).basicAck(7L, false);

    // When
    assertThatCode(() -> consumer.handle(message, channel)).doesNotThrowAnyException();

    // Then: one WARN with the bounded reason, no ERROR, no broker text or body, counted
    assertThat(lines(Level.ERROR)).isEmpty();
    assertThat(lines(Level.WARN))
        .singleElement()
        .satisfies(line ->
            assertThat(line)
                .contains(reason)
                .contains("left unacknowledged for redelivery")
                .doesNotContain(BROKER_STOP_TEXT, "PRECONDITION_FAILED", BODY_MARKER));
    assertThat(outcome("acknowledgement_failure")).isOne();
    assertThat(outcome("created")).isZero();
  }

  @Test
  void givenFannedOutNotification_whenAcknowledgementFails_thenWarnCarriesTheNotificationsIds()
      throws IOException {
    // Given
    Message message = message();
    EventNotification notification = notification();
    when(parser.parse(message)).thenReturn(notification);
    when(service.process(any())).thenReturn(EventFanoutService.Result.CREATED);
    doThrow(new AmqpException("PublisherCallbackChannel is closed"))
        .when(channel)
        .basicAck(7L, false);

    // When
    consumer.handle(message, channel);

    // Then: the WARN is logged inside the notification's log context (ADR-022)
    assertThat(logs.list)
        .filteredOn(line -> line.getLevel() == Level.WARN)
        .singleElement()
        .satisfies(line ->
            assertThat(line.getMDCPropertyMap())
                .containsEntry(LogContext.EVENT_ID, notification.eventId().toString())
                .containsEntry(LogContext.OUTBOX_ID, notification.outboxId().toString())
                .containsEntry(LogContext.PROJECT_ID, notification.projectId().toString()));
  }

  @Test
  void givenUnexpectedRuntimeFailure_whenAcknowledgementFails_thenFailurePropagatesForErrorLog()
      throws IOException {
    // Given: a failure that is not one the clients use for an unreachable broker
    Message message = message();
    when(parser.parse(message)).thenReturn(notification());
    when(service.process(any())).thenReturn(EventFanoutService.Result.CREATED);
    IllegalArgumentException unexpected = new IllegalArgumentException("unexpected");
    doThrow(unexpected).when(channel).basicAck(7L, false);

    // When / Then: it reaches the container's error handler, which logs it at ERROR
    assertThatThrownBy(() -> consumer.handle(message, channel)).isSameAs(unexpected);
    assertThat(lines(Level.WARN)).isEmpty();
    assertThat(outcome("acknowledgement_failure")).isZero();
  }

  @Test
  void givenIoExceptionOnAcknowledgement_whenHandled_thenWarnsAndCountsAcknowledgementFailure()
      throws IOException {
    // Given: the client's checked failure of a network call
    Message message = message();
    when(parser.parse(message)).thenReturn(notification());
    when(service.process(any())).thenReturn(EventFanoutService.Result.CREATED);
    doThrow(new IOException("connection reset")).when(channel).basicAck(7L, false);

    // When
    assertThatCode(() -> consumer.handle(message, channel)).doesNotThrowAnyException();

    // Then
    assertThat(lines(Level.ERROR)).isEmpty();
    assertThat(lines(Level.WARN))
        .singleElement()
        .satisfies(line ->
            assertThat(line)
                .contains("I/O failure (IOException)")
                .doesNotContain("connection reset"));
    assertThat(outcome("acknowledgement_failure")).isOne();
  }

  @Test
  void givenChannelClosed_whenContentionRequeueFails_thenWarnsNotError() throws IOException {
    // Given: a lock timeout asks for a requeue, and the channel closed meanwhile
    Message message = message();
    when(parser.parse(message)).thenReturn(notification());
    when(service.process(any())).thenThrow(new CannotAcquireLockException("lock timeout"));
    doThrow(new IllegalStateException("Channel closed; cannot ack/nack"))
        .when(channel)
        .basicNack(7L, false, true);

    // When
    assertThatCode(() -> consumer.handle(message, channel)).doesNotThrowAnyException();

    // Then
    assertThat(lines(Level.ERROR)).isEmpty();
    assertThat(lines(Level.WARN)).singleElement().asString().contains("channel closed");
    assertThat(outcome("acknowledgement_failure")).isOne();
    assertThat(outcome("contention_requeued")).isZero();
  }

  @Test
  void givenInvariantFailure_whenRejectFailsOnClosedChannel_thenInvariantStaysErrorAndCloseWarns()
      throws IOException {
    // Given: a real processing failure (poison), recorded, then the reject meets a closed channel
    Message message = message();
    when(parser.parse(message)).thenReturn(notification());
    when(service.process(any())).thenThrow(new IllegalArgumentException("invariant"));
    doThrow(new IllegalStateException("Channel closed; cannot ack/nack"))
        .when(channel)
        .basicReject(anyLong(), anyBoolean());

    // When
    assertThatCode(() -> consumer.handle(message, channel)).doesNotThrowAnyException();

    // Then: the processing failure keeps its ERROR; the closed channel adds a WARN
    verify(store).recordRejection(any());
    assertThat(lines(Level.ERROR))
        .singleElement()
        .asString()
        .contains("Fan-out persistence invariant failed");
    assertThat(lines(Level.WARN))
        .anySatisfy(line -> assertThat(line).contains("channel closed (IllegalStateException)"));
    assertThat(outcome("acknowledgement_failure")).isOne();
    assertThat(outcome("rejected")).isZero();
  }

  @Test
  void givenNestedFailure_whenCauseChainBuilt_thenClassNamesOnlyOutermostFirst() {
    // Given: messages that must never reach the ERROR line
    RuntimeException failure =
        new IllegalStateException(
            BODY_MARKER, new IllegalArgumentException(BROKER_STOP_TEXT, new IOException("x")));

    // When
    String chain = FanoutConsumer.causeChain(failure);

    // Then
    assertThat(chain).isEqualTo("IllegalStateException < IllegalArgumentException < IOException");
  }

  @Test
  void givenCyclicCauseChain_whenCauseChainBuilt_thenBoundedByTheMaximumDepth() {
    // Given: a cause chain that loops back to itself
    IllegalStateException outer = new IllegalStateException("outer");
    IllegalArgumentException inner = new IllegalArgumentException("inner", outer);
    outer.initCause(inner);

    // When
    String chain = FanoutConsumer.causeChain(outer);

    // Then: sixteen names, alternating, then it stops
    assertThat(chain.split(" < ")).hasSize(16);
  }

  private static Message message() {
    MessageProperties properties = new MessageProperties();
    properties.setDeliveryTag(7L);
    properties.setMessageId(UUID.randomUUID().toString());
    return new Message(
        ("{\"marker\":\"" + BODY_MARKER + "\"}").getBytes(StandardCharsets.UTF_8), properties);
  }

  private static EventNotification notification() {
    return new EventNotification(
        EventNotification.VERSION_THIN,
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        null,
        null);
  }

  private List<String> lines(Level level) {
    return logs.list.stream()
        .filter(line -> line.getLevel() == level)
        .map(ILoggingEvent::getFormattedMessage)
        .toList();
  }

  private double outcome(String tag) {
    return meters.find(FanoutConsumer.MESSAGES_METRIC).tag("outcome", tag).counter().count();
  }
}
