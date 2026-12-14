package com.hookrelay.delivery.messaging;

import com.hookrelay.common.logging.LogContext;
import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.delivery.application.DeliveryDispatcherProperties;
import com.hookrelay.delivery.application.EventFanoutService;
import com.hookrelay.delivery.application.EventNotification;
import com.hookrelay.delivery.application.FanoutProperties;
import com.hookrelay.delivery.application.RejectedNotification;
import com.hookrelay.delivery.domain.FanoutRejection;
import com.hookrelay.delivery.repository.FanoutStore;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ShutdownSignalException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.sql.SQLException;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.TransactionTimedOutException;

/**
 * The fan-out listener (ADR-013): a MANUAL-acknowledgement container that acknowledges a
 * notification only after {@link EventFanoutService#process} committed. A failure is classified
 * ({@link #classify}, remediation step R5.5, audit M-16):
 *
 * <ul>
 *   <li>{@link FailureClass#INFRASTRUCTURE} (the database cannot be reached, is shutting down or
 *       out of resources; a failed acknowledgement): the whole container pauses and restarts after
 *       an exponential 1-60 s delay with jitter, leaving the message unacknowledged;
 *   <li>{@link FailureClass#CONTENTION} (a lock, statement or transaction timeout, a deadlock):
 *       this message alone is requeued ({@code basicNack} with requeue), the other consumers keep
 *       running; after {@code contention-max-redeliveries} requeues on this instance it is rejected
 *       as {@code CONTENTION_EXHAUSTED};
 *   <li>{@link FailureClass#POISON} (anything else): rejected as {@code INVARIANT_FAILURE}.
 * </ul>
 *
 * <p>Every reject first writes a {@code fanout_rejections} row ({@link
 * FanoutStore#recordRejection}, committed in its own transaction); if that insert fails the message
 * stays unacknowledged and the container pauses, so no rejected notification is left without a
 * durable record (audit M-18). Logs and records carry reasons, IDs and exception class names, never
 * payloads, broker bodies, SQL or exception messages.
 *
 * <p>Settlement with the broker (game day R9.2-D9, failure-injection finding O1). An
 * acknowledgement, requeue or reject that cannot reach the broker, because the channel or the
 * connection closed under the listener (a broker stop or restart, a network cut) or the client
 * reports an I/O failure, leaves the message unacknowledged: the broker redelivers it once the
 * container has reconnected, and fan-out is idempotent, so the redelivery is a duplicate. That is
 * an expected, self-recovering condition, logged once at WARN with a bounded reason ({@link
 * #settlementFailureReason}), counted as {@code acknowledgement_failure} and followed by a pause.
 * The clients report it as {@link IOException} or as one of three runtime exceptions: the RabbitMQ
 * client's {@link ShutdownSignalException} (a closed connection or channel), and from Spring AMQP's
 * cached channel {@link AmqpException} (a closed publisher-callback channel, or {@code
 * AmqpConnectException} when the broker cannot be reached) and {@code IllegalStateException} (an
 * acknowledgement on a closed channel). The cached channel opens a replacement channel before it
 * rethrows, so whether the channel is open afterwards says nothing. Any other failure still reaches
 * the container's error handler, which logs it at ERROR with its cause chain (class names only), as
 * does a processing failure ({@link FailureClass#POISON}).
 *
 * <p>Meters (catalogue of remediation step R6.1, ADR-022): {@code
 * hookrelay.fanout.messages{outcome}} ({@link Outcome}), {@code
 * hookrelay.fanout.rejections{reason}} (the reason of every {@code outcome=rejected}, so the two
 * always agree) and the gauge {@code hookrelay.fanout.paused} (1 while the container is paused
 * after an infrastructure failure), all with bounded tags and every tag value registered at 0 when
 * the consumer is built.
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "hookrelay.fanout", name = "enabled", havingValue = "true")
public final class FanoutConsumer implements ChannelAwareMessageListener, SmartLifecycle {

  static final String MESSAGES_METRIC = HookRelayMeters.FANOUT_MESSAGES;
  static final String REJECTIONS_METRIC = HookRelayMeters.FANOUT_REJECTIONS;

  /** Most messages whose contention requeues one instance counts; the oldest is forgotten first. */
  static final int MAX_TRACKED_REQUEUES = 10_000;

  /**
   * The {@code outcome} values of {@code hookrelay.fanout.messages}. Every one is registered when
   * the consumer is built, so each series exists at 0 from the first scrape: an alert on {@code
   * increase(...)} of a rare outcome ({@code rejection_record_failure}, {@code
   * requeue_count_evicted}) then sees its first occurrence, which a series created by that
   * occurrence would hide (Prometheus has no earlier sample to compare it with).
   */
  enum Outcome {
    CREATED("created"),
    DUPLICATE("duplicate"),
    REJECTED("rejected"),
    TRANSIENT_FAILURE("transient_failure"),
    ACKNOWLEDGEMENT_FAILURE("acknowledgement_failure"),
    CONTENTION_REQUEUED("contention_requeued"),
    REJECTION_RECORD_FAILURE("rejection_record_failure"),
    REQUEUE_COUNT_EVICTED("requeue_count_evicted");

    private final String tag;

    Outcome(String tag) {
      this.tag = tag;
    }

    /** The bounded tag value. */
    String tag() {
      return tag;
    }
  }

  /** Bounds every cause walk, so a cyclic cause chain cannot loop forever. */
  private static final int MAX_CAUSE_DEPTH = 16;

  /** Lock timeout, deadlock, serialization failure, statement timeout. */
  private static final Set<String> CONTENTION_STATES = Set.of("55P03", "40P01", "40001", "57014");

  /** Administrator, crash and cannot-connect-now shutdowns. */
  private static final Set<String> INFRASTRUCTURE_STATES = Set.of("57P01", "57P02", "57P03");

  /** How a fan-out failure is handled. */
  enum FailureClass {
    /** The database or broker cannot serve any message: pause the container. */
    INFRASTRUCTURE,
    /** This message lost a race for a lock or time: requeue it, a bounded number of times. */
    CONTENTION,
    /** Retrying cannot change the outcome: reject the message with a durable record. */
    POISON
  }

  private final EventNotificationParser parser;
  private final EventFanoutService service;
  private final FanoutStore store;
  private final int contentionMaxRedeliveries;
  private final String instance = DeliveryDispatcherProperties.defaultInstanceId();
  private final RequeueCounts requeues;
  private final Map<Outcome, Counter> messages = new EnumMap<>(Outcome.class);
  private final Map<FanoutRejection.Reason, Counter> rejections =
      new EnumMap<>(FanoutRejection.Reason.class);
  private final SimpleMessageListenerContainer container;
  private final AtomicBoolean running = new AtomicBoolean();
  private final AtomicBoolean paused = new AtomicBoolean();
  private final AtomicInteger failures = new AtomicInteger();
  private final ScheduledExecutorService recovery =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().name("fanout-recovery").daemon(true).factory());

  @Autowired
  public FanoutConsumer(
      ConnectionFactory connectionFactory,
      EventNotificationParser parser,
      EventFanoutService service,
      FanoutStore store,
      FanoutProperties properties,
      MeterRegistry metrics,
      @Value("${hookrelay.rabbitmq.queue}") String queue) {
    this(
        connectionFactory,
        parser,
        service,
        store,
        properties,
        metrics,
        queue,
        MAX_TRACKED_REQUEUES);
  }

  /** Tracks at most {@code trackedRequeues} message IDs; tests use a small value. */
  FanoutConsumer(
      ConnectionFactory connectionFactory,
      EventNotificationParser parser,
      EventFanoutService service,
      FanoutStore store,
      FanoutProperties properties,
      MeterRegistry metrics,
      String queue,
      int trackedRequeues) {
    requeues = new RequeueCounts(trackedRequeues, () -> count(Outcome.REQUEUE_COUNT_EVICTED));
    this.parser = parser;
    this.service = service;
    this.store = store;
    contentionMaxRedeliveries = properties.contentionMaxRedeliveries();
    for (Outcome outcome : Outcome.values()) {
      messages.put(
          outcome,
          Counter.builder(MESSAGES_METRIC)
              .description("Fan-out notifications handled, by outcome")
              .tag(HookRelayMeters.OUTCOME, outcome.tag())
              .register(metrics));
    }
    for (FanoutRejection.Reason reason : FanoutRejection.Reason.values()) {
      rejections.put(
          reason,
          Counter.builder(REJECTIONS_METRIC)
              .description("Fan-out notifications rejected to the broker DLQ, by reason")
              .tag("reason", reason.name())
              .register(metrics));
    }
    Gauge.builder(HookRelayMeters.FANOUT_PAUSED, paused, flag -> flag.get() ? 1 : 0)
        .description("1 while the fan-out container is paused after an infrastructure failure")
        .register(metrics);
    container = new SimpleMessageListenerContainer(connectionFactory);
    container.setQueueNames(queue);
    container.setConcurrentConsumers(properties.concurrency());
    container.setMaxConcurrentConsumers(properties.concurrency());
    container.setPrefetchCount(properties.prefetch());
    container.setAcknowledgeMode(AcknowledgeMode.MANUAL);
    container.setDefaultRequeueRejected(false);
    container.setForceStop(true);
    container.setForceCloseChannel(true);
    container.setShutdownTimeout(2000);
    container.setReceiveTimeout(250);
    container.setRecoveryInterval(5000);
    container.setAutoStartup(false);
    container.setMessageListener(this);
    container.setErrorHandler(error -> {
      log.error("Fan-out container rejected an unhandled message failure ({})", causeChain(error));
      throw new AmqpRejectAndDontRequeueException("FANOUT_CONTAINER_FAILURE", true, null);
    });
    container.afterPropertiesSet();
  }

  /**
   * Handles one notification. Once it is parsed, every line logged for it carries its {@code
   * outboxId}, {@code projectId} and {@code eventId} in the MDC (ADR-022); for a notification that
   * is rejected these are the identifiers it claims, not verified ones. The listener threads are
   * pooled by the container, so the whole MDC is cleared when the message is done.
   */
  @Override
  public void onMessage(Message message, Channel channel) {
    // Leave buffered messages unacked while the supervisor closes the consumers.
    if (paused.get() || !running.get()) return;
    handle(message, channel);
  }

  /** {@link #onMessage} once the consumer runs and is not paused; tests call it directly. */
  void handle(Message message, Channel channel) {
    try {
      EventNotification notification;
      try {
        notification = parser.parse(message);
      } catch (RejectedNotification rejected) {
        reject(
            channel, message, null, FanoutRejection.Reason.valueOf(rejected.reason().name()), null);
        return;
      } catch (RuntimeException failure) {
        handleFailure(channel, message, null, failure);
        return;
      }
      try (LogContext _ =
          LogContext.of(LogContext.OUTBOX_ID, notification.outboxId())
              .and(LogContext.PROJECT_ID, notification.projectId())
              .and(LogContext.EVENT_ID, notification.eventId())) {
        try {
          process(channel, message, notification);
        } catch (SettlementFailure failure) {
          // Inside the notification's log context, so the WARN carries its identifiers
          settlementFailed(failure);
        }
      }
    } catch (SettlementFailure failure) {
      settlementFailed(failure);
    } finally {
      MDC.clear();
    }
  }

  /**
   * A settlement that did not reach the broker: the message stays unacknowledged, the broker
   * redelivers it once the container has reconnected, and the pause closes this consumer's channels
   * so that the redelivery happens even if the channel outlived the failure.
   */
  private void settlementFailed(SettlementFailure failure) {
    log.warn(
        "Fan-out could not settle a message with the broker ({}); left unacknowledged for"
            + " redelivery, pausing the consumer",
        failure.reason);
    count(Outcome.ACKNOWLEDGEMENT_FAILURE);
    pause();
  }

  /** Fans a parsed notification out, then acknowledges, rejects or requeues it. */
  private void process(Channel channel, Message message, EventNotification notification)
      throws SettlementFailure {
    EventFanoutService.Result result;
    try {
      result = service.process(notification);
    } catch (RejectedNotification rejected) {
      reject(
          channel,
          message,
          notification,
          FanoutRejection.Reason.valueOf(rejected.reason().name()),
          null);
      return;
    } catch (RuntimeException failure) {
      handleFailure(channel, message, notification, failure);
      return;
    }
    // process() owns its transaction; commit has succeeded before this network call.
    settle(() -> channel.basicAck(message.getMessageProperties().getDeliveryTag(), false));
    // Only after the acknowledgement succeeded: a failed one leaves the message unacknowledged.
    requeues.forget(message.getMessageProperties().getMessageId());
    count(result == EventFanoutService.Result.CREATED ? Outcome.CREATED : Outcome.DUPLICATE);
    failures.set(0);
  }

  private void handleFailure(
      Channel channel, Message message, EventNotification notification, RuntimeException failure)
      throws SettlementFailure {
    switch (classify(failure)) {
      case INFRASTRUCTURE -> {
        log.warn(
            "Fan-out infrastructure failure ({}, SQLSTATE {}); pausing the consumer",
            failure.getClass().getSimpleName(),
            sqlState(failure));
        count(Outcome.TRANSIENT_FAILURE);
        pause();
      }
      case CONTENTION -> {
        String messageId = message.getMessageProperties().getMessageId();
        int contended = requeues.increment(messageId);
        if (contended > contentionMaxRedeliveries) {
          // The count stays exhausted until the reject succeeded (reject() forgets it): a
          // failed record or reject leaves the message unacknowledged, and its redelivery to this
          // instance is rejected again instead of starting a fresh requeue budget.
          log.warn(
              "Fan-out contention outlasted {} requeues ({}, SQLSTATE {})",
              contentionMaxRedeliveries,
              failure.getClass().getSimpleName(),
              sqlState(failure));
          reject(
              channel,
              message,
              notification,
              FanoutRejection.Reason.CONTENTION_EXHAUSTED,
              FanoutRejection.detailOf(failure));
        } else {
          // Requeue this message only; the wait that failed (lock_timeout) throttles the retry.
          settle(() ->
              channel.basicNack(message.getMessageProperties().getDeliveryTag(), false, true));
          count(Outcome.CONTENTION_REQUEUED);
        }
      }
      case POISON -> {
        log.error("Fan-out persistence invariant failed ({})", failure.getClass().getSimpleName());
        reject(
            channel,
            message,
            notification,
            FanoutRejection.Reason.INVARIANT_FAILURE,
            FanoutRejection.detailOf(failure));
      }
    }
  }

  /**
   * Classifies a fan-out failure. A PostgreSQL SQLSTATE anywhere in the cause chain decides first,
   * because Spring's translation is coarser (it maps the whole class {@code 57}, including
   * statement timeouts, to a resource failure): {@code 08*}, {@code 53*}, {@code 57P01}, {@code
   * 57P02}, {@code 57P03} are infrastructure; {@code 40001}, {@code 40P01}, {@code 55P03}, {@code
   * 57014} are contention. Otherwise the exception types decide: {@link
   * CannotCreateTransactionException}, {@link DataAccessResourceFailureException}, {@link
   * TransactionSystemException} and {@link IOException} are infrastructure; {@link
   * TransientDataAccessException}, {@link RecoverableDataAccessException} and {@link
   * TransactionTimedOutException} are contention. Everything else is poison.
   */
  static FailureClass classify(Throwable failure) {
    int depth = 0;
    for (Throwable cause = failure;
        cause != null && depth < MAX_CAUSE_DEPTH;
        cause = cause.getCause(), depth++) {
      if (cause instanceof SQLException sql && sql.getSQLState() != null) {
        String state = sql.getSQLState();
        if (state.startsWith("08")
            || state.startsWith("53")
            || INFRASTRUCTURE_STATES.contains(state)) {
          return FailureClass.INFRASTRUCTURE;
        }
        if (CONTENTION_STATES.contains(state)) {
          return FailureClass.CONTENTION;
        }
      }
    }
    depth = 0;
    for (Throwable cause = failure;
        cause != null && depth < MAX_CAUSE_DEPTH;
        cause = cause.getCause(), depth++) {
      if (cause instanceof CannotCreateTransactionException
          || cause instanceof DataAccessResourceFailureException
          || cause instanceof TransactionSystemException
          || cause instanceof IOException) {
        return FailureClass.INFRASTRUCTURE;
      }
      if (cause instanceof TransientDataAccessException
          || cause instanceof RecoverableDataAccessException
          || cause instanceof TransactionTimedOutException) {
        return FailureClass.CONTENTION;
      }
    }
    return FailureClass.POISON;
  }

  /**
   * Records the rejection, then rejects the message without requeue (to the broker DLQ) and forgets
   * its contention count. A failed record leaves the message unacknowledged, its count untouched,
   * and pauses the container: the reject happens on a later delivery, once the record can be
   * written. A failed reject propagates as a {@link SettlementFailure} (the caller pauses) and also
   * keeps the count.
   */
  private void reject(
      Channel channel,
      Message message,
      EventNotification notification,
      FanoutRejection.Reason reason,
      String detail)
      throws SettlementFailure {
    MessageProperties properties = message.getMessageProperties();
    FanoutRejection rejection =
        new FanoutRejection(
            notification == null ? null : notification.projectId(),
            notification == null ? null : notification.outboxId(),
            notification == null ? null : notification.eventId(),
            properties.getMessageId(),
            reason,
            detail,
            message.getBody().length,
            Boolean.TRUE.equals(properties.getRedelivered()),
            instance);
    try {
      store.recordRejection(rejection);
    } catch (RuntimeException recordFailure) {
      log.warn(
          "Fan-out rejection ({}) not recorded ({}, SQLSTATE {}); message left unacknowledged,"
              + " pausing the consumer",
          reason,
          recordFailure.getClass().getSimpleName(),
          sqlState(recordFailure));
      count(Outcome.REJECTION_RECORD_FAILURE);
      pause();
      return;
    }
    log.warn("Fan-out notification rejected ({})", reason);
    settle(() -> channel.basicReject(properties.getDeliveryTag(), false));
    requeues.forget(properties.getMessageId());
    count(Outcome.REJECTED);
    rejections.get(reason).increment();
  }

  private void count(Outcome outcome) {
    messages.get(outcome).increment();
  }

  /** One acknowledgement, requeue or reject: a network call to the broker. */
  @FunctionalInterface
  private interface Settlement {
    void send() throws IOException;
  }

  /**
   * A settlement that did not reach the broker: the message stays unacknowledged. It carries only
   * the bounded {@link #settlementFailureReason}; the cause is kept for a debugger, never logged.
   */
  private static final class SettlementFailure extends Exception {
    private static final long serialVersionUID = 1L;

    private final String reason;

    private SettlementFailure(Throwable cause) {
      super(null, cause, false, false);
      this.reason = settlementFailureReason(cause);
    }
  }

  /**
   * Sends a settlement. The failures by which the clients report that it did not reach the broker
   * (see the class comment) become a {@link SettlementFailure}; any other runtime exception
   * propagates unchanged to the container's error handler (ERROR).
   */
  private static void settle(Settlement settlement) throws SettlementFailure {
    try {
      settlement.send();
    } catch (IOException
        | ShutdownSignalException
        | AmqpException
        | IllegalStateException failure) {
      throw new SettlementFailure(failure);
    }
  }

  /**
   * The bounded reason of a settlement failure for its WARN line: what closed (the connection or
   * the channel), who closed it and the AMQP reply code when the client reports a shutdown anywhere
   * in the cause chain, and the exception's class. Never the broker's reply text or an exception
   * message.
   */
  static String settlementFailureReason(Throwable failure) {
    String type = failure.getClass().getSimpleName();
    int depth = 0;
    for (Throwable cause = failure;
        cause != null && depth < MAX_CAUSE_DEPTH;
        cause = cause.getCause(), depth++) {
      if (cause instanceof ShutdownSignalException shutdown) {
        Object method = shutdown.getReason();
        String code =
            switch (method) {
              case AMQP.Connection.Close close -> ", reply code " + close.getReplyCode();
              case AMQP.Channel.Close close -> ", reply code " + close.getReplyCode();
              case null, default -> "";
            };
        return (shutdown.isHardError() ? "connection" : "channel")
            + " closed by "
            + (shutdown.isInitiatedByApplication() ? "the application" : "the broker")
            + code
            + " ("
            + type
            + ")";
      }
    }
    if (failure instanceof IOException) return "I/O failure (" + type + ")";
    if (failure instanceof AmqpConnectException) return "broker unreachable (" + type + ")";
    // Spring AMQP's cached channel throws exactly these two for a closed channel; another
    // AmqpException subtype (a timeout, an exhausted channel limit, a refused login) is named as is
    if (failure instanceof IllegalStateException || failure.getClass() == AmqpException.class) {
      return "channel closed (" + type + ")";
    }
    return "AMQP failure (" + type + ")";
  }

  /**
   * The simple class names of a failure's cause chain, outermost first ({@code
   * ListenerExecutionFailedException < IllegalStateException}): what an unhandled failure was,
   * without its messages.
   */
  static String causeChain(Throwable failure) {
    StringBuilder chain = new StringBuilder();
    int depth = 0;
    for (Throwable cause = failure;
        cause != null && depth < MAX_CAUSE_DEPTH;
        cause = cause.getCause(), depth++) {
      if (!chain.isEmpty()) chain.append(" < ");
      chain.append(cause.getClass().getSimpleName());
    }
    return chain.toString();
  }

  /** The SQLSTATE of the first {@link SQLException} in the cause chain, or {@code none}. */
  private static String sqlState(Throwable failure) {
    int depth = 0;
    for (Throwable cause = failure;
        cause != null && depth < MAX_CAUSE_DEPTH;
        cause = cause.getCause(), depth++) {
      if (cause instanceof SQLException sql && sql.getSQLState() != null) {
        return sql.getSQLState();
      }
    }
    return "none";
  }

  private void pause() {
    if (running.get() && paused.compareAndSet(false, true)) {
      // Exactly one queued stop/restart per outage. Never stop/join on a listener thread.
      try {
        recovery.execute(() -> {
          synchronized (this) {
            container.stop();
          }
          if (running.get()) {
            int exponent = Math.min(failures.getAndIncrement(), 6);
            long base = Math.min(60000, 1000L << exponent);
            long delay = Math.min(60000, base + ThreadLocalRandom.current().nextLong(base / 5 + 1));
            log.warn("Fan-out paused; retrying consumer in {} ms", delay);
            recovery.schedule(
                () -> {
                  synchronized (this) {
                    if (running.get()) {
                      paused.set(false);
                      try {
                        container.start();
                      } catch (RuntimeException startFailure) {
                        pause();
                      }
                    }
                  }
                },
                delay,
                TimeUnit.MILLISECONDS);
          }
        });
      } catch (RejectedExecutionException shutdown) {
        // Destruction can race the listener's last failure; channel closure redelivers it.
        if (running.get()) throw shutdown;
      }
    }
  }

  @Override
  public synchronized void start() {
    if (running.compareAndSet(false, true)) {
      paused.set(false);
      try {
        container.start();
      } catch (RuntimeException startFailure) {
        pause();
      }
    }
  }

  @Override
  public synchronized void stop() {
    running.set(false);
    container.stop();
  }

  @Override
  public boolean isRunning() {
    return running.get();
  }

  @Override
  public int getPhase() {
    return Integer.MAX_VALUE - 100;
  }

  @PreDestroy
  public synchronized void destroy() {
    running.set(false);
    recovery.shutdownNow();
    container.destroy();
  }

  /**
   * Contention requeues per AMQP message ID on this instance, at most {@code capacity} IDs; when
   * full, the ID tracked longest is forgotten and {@code onEviction} runs (the consumer counts
   * {@code hookrelay.fanout.messages{outcome=requeue_count_evicted}}). The map bounds memory, not
   * retries: an evicted message that is still contended starts a fresh budget on this instance, and
   * a requeued message may reach another instance, which counts it separately. The bound on
   * requeues is therefore {@code contention-max-redeliveries} per instance and per tracking period:
   * eviction needs more than {@code capacity} distinct contended messages on one instance since the
   * message was first counted, and a non-zero eviction count is the signal that this happened. A
   * durable count (a quorum queue's {@code x-delivery-count} with a {@code delivery-limit}) is the
   * recorded follow-up (ADR-013, R5.5 amendment).
   */
  static final class RequeueCounts {
    private final int capacity;
    private final Runnable onEviction;
    private final Map<String, Integer> counts = new LinkedHashMap<>();

    RequeueCounts(int capacity, Runnable onEviction) {
      this.capacity = capacity;
      this.onEviction = onEviction;
    }

    /** Counts one more contention failure of {@code messageId}; returns the new count. */
    int increment(String messageId) {
      int count;
      boolean evicted;
      synchronized (this) {
        count = counts.merge(messageId, 1, Integer::sum);
        evicted = counts.size() > capacity;
        if (evicted) {
          // Insertion order: the first key is the one tracked longest.
          counts.remove(counts.keySet().iterator().next());
        }
      }
      if (evicted) {
        onEviction.run();
      }
      return count;
    }

    synchronized void forget(String messageId) {
      counts.remove(messageId);
    }

    synchronized int size() {
      return counts.size();
    }
  }
}
