package com.hookrelay.outbox;

import com.hookrelay.common.LogThrottle;
import com.hookrelay.common.logging.LogContext;
import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.common.metrics.LoopMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.ToDoubleFunction;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.connection.CorrelationData.Confirm;
import org.springframework.amqp.rabbit.core.RabbitOperations;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Publishes outbox rows to RabbitMQ in batches (ADR-003, ADR-021; audit H-12, L-07).
 *
 * <p>One poll first returns expired leases to PENDING, then repeats, at most {@code
 * max-batches-per-poll} times: claim a batch (its own committed transaction), send every row of the
 * batch on one channel with a correlated publisher confirm each, wait for all confirms against one
 * deadline, mark the confirmed rows published in one statement fenced on the lease owner, and
 * release the others for a retry with a bounded reason code. The loop continues only while the
 * batch was full and published at least one row; a send failure ends the poll after one batch. No
 * database transaction is open while a message is sent or a confirm is awaited.
 *
 * <p>Adaptive cadence (remediation step R5.4b, finding F1). The scheduled entry point runs a round:
 * one poll, and then, while each poll was saturated (all {@code max-batches-per-poll} batches came
 * back full and every row was confirmed and marked), the next poll at once instead of after {@code
 * poll-interval}, at most {@code max-immediate-polls} times. A poll that was not saturated, that
 * took {@code poll-interval} or longer (the database or the broker is slow), that failed or that
 * was interrupted ends the round, so the fixed pause applies again. An idle or failing publisher
 * therefore polls exactly as before, and a backlog drains up to {@code 1 + max-immediate-polls}
 * polls per pause.
 *
 * <p>Failure logging (finding F5). Every row that is not published increments {@code
 * hookrelay.outbox.publish_failures{reason}}. Its log line is a WARN for the first row of each
 * reason in {@link #FAILURE_WARN_INTERVAL}, carrying the exact number of rows of that reason logged
 * at DEBUG since the previous WARN, and DEBUG otherwise, so a broker outage logs a few lines per
 * minute instead of one per row.
 *
 * <p>Retry delay (staging game day 2, defect R9.2-GD2-DRAIN). A row the broker answered (nack,
 * return, no confirm before the deadline), and the row whose own send threw, is released with the
 * exponential backoff of its {@code publish_attempts}: its failure may be specific to it. A row
 * that never reached the broker, because no channel could be obtained or an earlier send of the
 * batch failed, is released due at once: its failure says nothing about the row, and backing it off
 * kept it unpublished for up to {@code max-publish-backoff-seconds} after the broker was reachable
 * again. That is no hot loop: a send failure ends the poll and the round, so the broker is tried at
 * most once per {@code poll-interval}, one batch at a time, as before.
 *
 * <p>Delivery is at least once: a row whose confirm was lost, or whose mark failed, is published
 * again; consumers deduplicate.
 */
@Slf4j
@Component
@ConditionalOnProperty(
    prefix = "hookrelay.outbox",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = true)
public class OutboxPublisher {

  static final String BACKLOG_METRIC = HookRelayMeters.OUTBOX_BACKLOG;
  static final String OLDEST_UNPUBLISHED_AGE_METRIC = HookRelayMeters.OUTBOX_OLDEST_UNPUBLISHED_AGE;
  static final String PUBLISHED_METRIC = HookRelayMeters.OUTBOX_PUBLISHED;
  static final String PUBLISH_FAILURES_METRIC = HookRelayMeters.OUTBOX_PUBLISH_FAILURES;
  static final String BATCH_METRIC = HookRelayMeters.OUTBOX_BATCH;

  /** Shortest time between two WARN lines for rows not published with the same reason. */
  static final Duration FAILURE_WARN_INTERVAL = Duration.ofMinutes(1);

  private static final int MAX_DETAIL_LENGTH = 200;

  private final OutboxStore outboxStore;
  private final RabbitTemplate rabbitTemplate;
  private final OutboxProperties properties;
  private final String exchange;
  private final String routingKey;
  private final String lockOwner = UUID.randomUUID().toString();
  private final Duration confirmTimeout;
  private final Counter publishedCounter;
  private final Map<PublishFailure, Counter> failureCounters = new EnumMap<>(PublishFailure.class);
  private final Map<PublishFailure, LogThrottle> failureWarnings =
      new EnumMap<>(PublishFailure.class);
  private final Timer batchTimer;
  private final LoopMetrics loopMetrics;
  private final LongSupplier nanoTime;
  private final AtomicReference<BacklogSample> lastSample = new AtomicReference<>();
  private volatile long lastSampleNanos;

  @Autowired
  public OutboxPublisher(
      OutboxStore outboxStore,
      RabbitTemplate rabbitTemplate,
      OutboxProperties properties,
      MeterRegistry meterRegistry,
      @Value("${hookrelay.rabbitmq.exchange}") String exchange,
      @Value("${hookrelay.rabbitmq.routing-key}") String routingKey) {
    this(
        outboxStore,
        rabbitTemplate,
        properties,
        meterRegistry,
        exchange,
        routingKey,
        System::nanoTime);
  }

  /**
   * As the public constructor, with {@code nanoTime} as the monotonic clock of the round's
   * slow-poll rule, the failure-log throttle and the sample interval; unit tests pass a controlled
   * clock.
   */
  OutboxPublisher(
      OutboxStore outboxStore,
      RabbitTemplate rabbitTemplate,
      OutboxProperties properties,
      MeterRegistry meterRegistry,
      String exchange,
      String routingKey,
      LongSupplier nanoTime) {
    this.nanoTime = nanoTime;
    this.outboxStore = outboxStore;
    this.rabbitTemplate = rabbitTemplate;
    this.properties = properties;
    this.exchange = exchange;
    this.routingKey = routingKey;
    confirmTimeout = Duration.ofSeconds(properties.confirmTimeoutSeconds());
    publishedCounter =
        Counter.builder(PUBLISHED_METRIC)
            .description("Outbox rows confirmed by the broker and marked published")
            .register(meterRegistry);
    for (PublishFailure failure : PublishFailure.values()) {
      failureWarnings.put(failure, new LogThrottle(FAILURE_WARN_INTERVAL, nanoTime));
      failureCounters.put(
          failure,
          Counter.builder(PUBLISH_FAILURES_METRIC)
              .description("Outbox rows not marked published, by reason")
              .tag("reason", failure.code())
              .register(meterRegistry));
    }
    batchTimer =
        Timer.builder(BATCH_METRIC)
            .description("Send, confirm wait and mark of one outbox batch")
            .register(meterRegistry);
    loopMetrics = new LoopMetrics(meterRegistry, HookRelayMeters.LOOP_OUTBOX);
    registerBacklogGauge(meterRegistry, "PENDING", BacklogSample::pending);
    registerBacklogGauge(meterRegistry, "IN_FLIGHT", BacklogSample::inFlight);
    Gauge.builder(
            HookRelayMeters.OUTBOX_BACKLOG_DELAYED,
            lastSample,
            sample -> value(sample, BacklogSample::delayed))
        .description(
            "PENDING outbox rows not due yet (waiting out a publish backoff), saturating above "
                + OutboxStore.BACKLOG_COUNT_CAP
                + " (NaN before a sample)")
        .register(meterRegistry);
    Gauge.builder(
            OLDEST_UNPUBLISHED_AGE_METRIC,
            lastSample,
            sample -> value(sample, BacklogSample::oldestUnpublishedAgeSeconds))
        .description(
            "Seconds since the oldest unpublished (PENDING or IN_FLIGHT) outbox row was created"
                + " (NaN before a sample)")
        .register(meterRegistry);
  }

  /**
   * Scheduled entry point: one round ({@link #publishRound()}). Gated by {@code
   * hookrelay.outbox.scheduling-enabled} so integration tests can disable automatic execution while
   * invoking {@link #publishPendingMessages()} deterministically. {@code fixedDelay}: the pause of
   * {@code poll-interval} starts when the round returns. The round is the {@code outbox} loop of
   * {@code hookrelay.scheduler.loop.*}: a round whose exception propagates (the database is
   * unavailable) is a failure; rows the broker did not confirm are publish failures, not loop
   * failures.
   */
  @Scheduled(fixedDelayString = "${hookrelay.outbox.poll-interval:1000}")
  public void scheduledPublish() {
    if (!properties.schedulingEnabled()) {
      return;
    }
    long started = System.nanoTime();
    boolean succeeded = false;
    try (LogContext _ = LogContext.of(LogContext.LOOP, HookRelayMeters.LOOP_OUTBOX)) {
      publishRound();
      succeeded = true;
    } finally {
      loopMetrics.record(started, succeeded);
    }
  }

  /**
   * One round of the adaptive cadence: a poll, then up to {@code max-immediate-polls} further polls
   * at once while the previous one was saturated and took less than {@code poll-interval}. An
   * exception of a poll ends the round and propagates.
   *
   * @return the number of rows published by every poll of the round
   */
  int publishRound() {
    long slowPoll = properties.pollInterval().toNanos();
    int published = 0;
    for (int immediate = 0; ; immediate++) {
      long started = nanoTime.getAsLong();
      PollResult result = poll();
      published += result.published();
      boolean slow = nanoTime.getAsLong() - started >= slowPoll;
      if (!result.saturated()
          || slow
          || immediate >= properties.maxImmediatePolls()
          || Thread.currentThread().isInterrupted()) {
        return published;
      }
    }
  }

  /**
   * One poll: lease recovery, then up to {@code max-batches-per-poll} batches, then a backlog
   * sample when one is due.
   *
   * @return the number of rows published (confirmed and marked) by this poll
   */
  public int publishPendingMessages() {
    return poll().published();
  }

  private PollResult poll() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "The outbox publisher must not run inside a database transaction");
    }
    int recovered = outboxStore.recoverExpiredLeases(properties.batchSize());
    if (recovered > 0) {
      log.warn("Outbox lease recovery returned {} expired rows to PENDING", recovered);
    }
    int published = 0;
    int fullBatches = 0;
    for (int batch = 0; batch < properties.maxBatchesPerPoll(); batch++) {
      List<OutboxMessage> claimed =
          outboxStore.claimBatch(lockOwner, properties.leaseSeconds(), properties.batchSize());
      if (claimed.isEmpty()) {
        break;
      }
      BatchResult result = publishBatch(claimed);
      published += result.published();
      boolean full = claimed.size() == properties.batchSize();
      if (full && result.published() == claimed.size()) {
        fullBatches++;
      }
      if (result.sendFailed()
          || result.published() == 0
          || !full
          || Thread.currentThread().isInterrupted()) {
        break;
      }
    }
    sampleBacklogIfDue();
    return new PollResult(published, fullBatches == properties.maxBatchesPerPoll());
  }

  /** Samples the backlog now and updates the gauges. Runs on the caller's thread. */
  BacklogSample sampleBacklog() {
    BacklogSample sample = outboxStore.backlogSample();
    lastSample.set(sample);
    lastSampleNanos = nanoTime.getAsLong();
    return sample;
  }

  /**
   * The reason a sent row is not published, or empty when the broker confirmed it and did not
   * return it. {@code confirm} is null when no confirm arrived before the deadline. A return wins
   * over the confirm: it names the cause (no queue bound to the routing key).
   */
  static Optional<PublishFailure> classify(Confirm confirm, ReturnedMessage returned) {
    if (returned != null) {
      return Optional.of(PublishFailure.UNROUTABLE_RETURN);
    }
    if (confirm == null) {
      return Optional.of(PublishFailure.CONFIRM_TIMEOUT);
    }
    if (!confirm.ack()) {
      return Optional.of(PublishFailure.NEGATIVE_CONFIRM);
    }
    return Optional.empty();
  }

  private BatchResult publishBatch(List<OutboxMessage> rows) {
    long started = System.nanoTime();
    BatchSend send;
    try {
      send = rabbitTemplate.invoke(operations -> sendAndAwaitConfirms(operations, rows));
    } catch (AmqpException channelFailure) {
      // No channel could be obtained or used: nothing of this batch is known to be sent.
      send = BatchSend.unsent(rows, channelFailure);
    }
    List<UUID> marked;
    try {
      marked =
          send.acknowledged().isEmpty()
              ? List.of()
              : outboxStore.markPublished(send.acknowledged(), lockOwner);
    } catch (RuntimeException markFailure) {
      // The rows the broker failed are known; release them with their backoff and reason even
      // though marking the confirmed ones failed. The confirmed rows are left to lease recovery.
      try {
        release(send.failed());
      } catch (RuntimeException releaseFailure) {
        markFailure.addSuppressed(releaseFailure);
      }
      throw markFailure;
    }
    reportLostLeases(send.acknowledged(), marked);
    release(send.failed());
    publishedCounter.increment(marked.size());
    batchTimer.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
    log.debug(
        "Outbox batch: claimed={} published={} failed={} leaseLost={}",
        rows.size(),
        marked.size(),
        send.failed().size(),
        send.acknowledged().size() - marked.size());
    return new BatchResult(marked.size(), send.sendFailed());
  }

  /**
   * Sends every row on the channel bound to {@code operations} and waits, still on that channel,
   * until each confirm arrives or the batch deadline passes. After the first failed send the
   * remaining rows are not attempted: the broker is unreachable or the channel is gone.
   */
  private BatchSend sendAndAwaitConfirms(RabbitOperations operations, List<OutboxMessage> rows) {
    List<Sent> sent = new ArrayList<>(rows.size());
    List<Failed> failed = new ArrayList<>();
    AmqpException sendFailure = null;
    for (OutboxMessage row : rows) {
      if (sendFailure != null) {
        failed.add(Failed.neverSent(row, sendFailure, "not sent after an earlier send failed"));
        continue;
      }
      CorrelationData correlation = new CorrelationData(row.id().toString());
      try {
        operations.send(exchange, routingKey, message(row), correlation);
        sent.add(new Sent(row, correlation));
      } catch (AmqpException exception) {
        sendFailure = exception;
        failed.add(Failed.sendFailed(row, exception, rootCauseMessage(exception)));
      }
    }
    List<UUID> acknowledged = awaitConfirms(sent, failed);
    return new BatchSend(acknowledged, failed, sendFailure != null);
  }

  private List<UUID> awaitConfirms(List<Sent> sent, List<Failed> failed) {
    long deadline = System.nanoTime() + confirmTimeout.toNanos();
    boolean interrupted = false;
    List<UUID> acknowledged = new ArrayList<>(sent.size());
    for (Sent row : sent) {
      Confirm confirm;
      try {
        confirm =
            interrupted
                ? row.correlation().getFuture().getNow(null)
                : row.correlation()
                    .getFuture()
                    .get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
      } catch (TimeoutException timeout) {
        confirm = null;
      } catch (InterruptedException interruption) {
        // Shutting down: classify what has arrived, wait no longer.
        Thread.currentThread().interrupt();
        interrupted = true;
        confirm = row.correlation().getFuture().getNow(null);
      } catch (ExecutionException failure) {
        Throwable cause = failure.getCause() == null ? failure : failure.getCause();
        confirm = new Confirm(false, "confirm failed: " + cause.getClass().getName());
      }
      ReturnedMessage returned = row.correlation().getReturned();
      Optional<PublishFailure> failure = classify(confirm, returned);
      if (failure.isEmpty()) {
        acknowledged.add(row.message().id());
        log.atDebug()
            .setMessage("Outbox message confirmed")
            .addKeyValue(LogContext.OUTBOX_ID, row.message().id())
            .log();
      } else {
        failed.add(
            Failed.answered(
                row.message(),
                failure.get(),
                cause(failure.get()),
                detail(failure.get(), confirm, returned)));
      }
    }
    return acknowledged;
  }

  private void reportLostLeases(List<UUID> acknowledged, List<UUID> marked) {
    if (marked.size() == acknowledged.size()) {
      return;
    }
    Set<UUID> markedIds = new HashSet<>(marked);
    for (UUID id : acknowledged) {
      if (!markedIds.contains(id)) {
        reportLostLease(id);
      }
    }
  }

  /** Counts and logs a row this publisher could neither mark nor release: another owner has it. */
  private void reportLostLease(UUID id) {
    failureCounters.get(PublishFailure.LEASE_LOST).increment();
    logFailure(
        id,
        PublishFailure.LEASE_LOST,
        null,
        "Outbox row lease lost: outboxId={} reason={}; another owner holds it and it will be"
            + " published again; sameReasonNotLoggedAtWarn={}",
        id,
        PublishFailure.LEASE_LOST.code());
  }

  /**
   * Releases each failed row for a retry: due at once when it never reached the broker, otherwise
   * after the backoff of its attempts. The row's broker failure is counted either way. When a
   * release fails (the database is unavailable) the remaining rows are left to lease recovery; when
   * it updates no row, another owner holds the lease, which is counted and logged as {@code
   * lease_lost} and no retry delay is reported.
   */
  private void release(List<Failed> failed) {
    boolean storeAvailable = true;
    for (Failed row : failed) {
      failureCounters.get(row.reason()).increment();
      long delay = row.handedToBroker() ? retryDelaySeconds(row.message().publishAttempts()) : 0;
      String retry = "lease recovery";
      if (storeAvailable) {
        try {
          if (outboxStore.releaseForRetry(row.message().id(), lockOwner, delay, row.reason())) {
            retry = delay + " s";
          } else {
            retry = "none, lease lost";
            reportLostLease(row.message().id());
          }
        } catch (DataAccessException releaseFailure) {
          storeAvailable = false;
          log.error(
              "Could not release failed outbox rows ({}); their leases will expire",
              releaseFailure.getClass().getSimpleName());
        }
      }
      logFailure(
          row.message().id(),
          row.reason(),
          row.error(),
          "Outbox row not published: outboxId={} reason={} cause={} detail=[{}] retry=[{}]"
              + " sameReasonNotLoggedAtWarn={}",
          row.message().id(),
          row.reason().code(),
          row.cause(),
          row.detail(),
          retry);
    }
  }

  /**
   * Logs one row that was not published: at WARN for the first row of {@code reason} in {@link
   * #FAILURE_WARN_INTERVAL}, at DEBUG otherwise. The last placeholder of {@code message} receives
   * the exact number of rows of {@code reason} logged at DEBUG since the previous WARN (0 on a
   * DEBUG line); the counter of the reason counts every row either way. The line carries {@code
   * outboxId} in the MDC and, when the send threw, the exception as its last argument, so the ECS
   * format fills {@code error.type} and {@code error.stack_trace}.
   */
  private void logFailure(
      UUID outboxId, PublishFailure reason, Throwable error, String message, Object... arguments) {
    long heldBack = failureWarnings.get(reason).tryPass();
    Object[] withCount = Arrays.copyOf(arguments, arguments.length + (error == null ? 1 : 2));
    withCount[arguments.length] = Math.max(heldBack, 0);
    if (error != null) {
      withCount[arguments.length + 1] = error;
    }
    try (LogContext _ = LogContext.of(LogContext.OUTBOX_ID, outboxId)) {
      if (heldBack == LogThrottle.HELD_BACK) {
        log.debug(message, withCount);
      } else {
        log.warn(message, withCount);
      }
    }
  }

  private void sampleBacklogIfDue() {
    long sinceLast = nanoTime.getAsLong() - lastSampleNanos;
    if (lastSample.get() != null && sinceLast < properties.metricsSampleInterval().toNanos()) {
      return;
    }
    try {
      sampleBacklog();
    } catch (DataAccessException sampleFailure) {
      log.warn("Outbox backlog sample failed ({})", sampleFailure.getClass().getSimpleName());
    }
  }

  private void registerBacklogGauge(
      MeterRegistry meterRegistry, String status, ToDoubleFunction<BacklogSample> count) {
    Gauge.builder(BACKLOG_METRIC, lastSample, sample -> value(sample, count))
        .description(
            "Outbox rows by status, saturating above "
                + OutboxStore.BACKLOG_COUNT_CAP
                + " (NaN before a sample)")
        .tag("status", status)
        .register(meterRegistry);
  }

  private static double value(
      AtomicReference<BacklogSample> sample, ToDoubleFunction<BacklogSample> metric) {
    BacklogSample current = sample.get();
    return current == null ? Double.NaN : metric.applyAsDouble(current);
  }

  private Message message(OutboxMessage row) {
    MessageProperties messageProperties = new MessageProperties();
    messageProperties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
    messageProperties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
    messageProperties.setMessageId(row.id().toString());
    return new Message(row.payloadJson().getBytes(StandardCharsets.UTF_8), messageProperties);
  }

  private String cause(PublishFailure failure) {
    return switch (failure) {
      case NEGATIVE_CONFIRM -> "basic.nack";
      case UNROUTABLE_RETURN -> "basic.return";
      case CONFIRM_TIMEOUT -> TimeoutException.class.getSimpleName();
      case SEND_FAILED, LEASE_LOST -> failure.code();
    };
  }

  /** Broker-side diagnostics only; never the message body or headers. */
  private String detail(PublishFailure failure, Confirm confirm, ReturnedMessage returned) {
    return switch (failure) {
      case UNROUTABLE_RETURN ->
          "replyCode="
              + returned.getReplyCode()
              + " replyText="
              + truncate(returned.getReplyText())
              + " exchange="
              + returned.getExchange()
              + " routingKey="
              + returned.getRoutingKey();
      case NEGATIVE_CONFIRM -> "brokerReason=" + truncate(confirm.reason());
      case CONFIRM_TIMEOUT -> "no publisher confirm within " + confirmTimeout.toSeconds() + " s";
      case SEND_FAILED, LEASE_LOST -> failure.code();
    };
  }

  private long retryDelaySeconds(int attempts) {
    int maxBackoffSeconds = properties.maxPublishBackoffSeconds();
    int exponent = Math.clamp(attempts - 1, 0, 10);
    long base = Math.min(maxBackoffSeconds, 1L << exponent);
    long jitter = Math.max(0, Math.round(base * 0.2));
    return Math.min(
        maxBackoffSeconds,
        base + (jitter == 0 ? 0 : ThreadLocalRandom.current().nextLong(jitter + 1)));
  }

  private static String rootCauseMessage(Throwable failure) {
    Throwable root = failure;
    while (root.getCause() != null && root.getCause() != root) {
      root = root.getCause();
    }
    return root.getClass().getName() + ": " + truncate(root.getMessage());
  }

  private static String truncate(String text) {
    if (text == null) {
      return "none";
    }
    String singleLine = text.replaceAll("[\\r\\n\\t]", " ");
    return singleLine.length() <= MAX_DETAIL_LENGTH
        ? singleLine
        : singleLine.substring(0, MAX_DETAIL_LENGTH) + "...";
  }

  /** What one poll learns from one batch. */
  private record BatchResult(int published, boolean sendFailed) {}

  /**
   * What a round learns from one poll.
   *
   * @param saturated every one of the {@code max-batches-per-poll} batches was full and published
   *     completely, so more due rows are likely waiting
   */
  private record PollResult(int published, boolean saturated) {}

  private record Sent(OutboxMessage message, CorrelationData correlation) {}

  /**
   * A row that was not published. {@code error} is the exception of a failed send, null for a
   * broker answer (nack, return) or a confirm timeout. {@code handedToBroker} is false for a row
   * that never reached the broker (no channel, or an earlier send of the batch failed): it is due
   * again at once instead of after its backoff. The row whose own send threw counts as handed over,
   * although it may not have reached the broker, because its failure may be specific to it.
   */
  private record Failed(
      OutboxMessage message,
      PublishFailure reason,
      String cause,
      String detail,
      Throwable error,
      boolean handedToBroker) {

    /** A row the broker answered with a failure (nack, return) or did not confirm in time. */
    static Failed answered(
        OutboxMessage message, PublishFailure reason, String cause, String detail) {
      return new Failed(message, reason, cause, detail, null, true);
    }

    /** The row whose own send threw: its failure may be specific to it, so it keeps the backoff. */
    static Failed sendFailed(OutboxMessage message, AmqpException failure, String detail) {
      return new Failed(
          message, PublishFailure.SEND_FAILED, failure.getClass().getName(), detail, failure, true);
    }

    /** A row never handed to the broker because of {@code failure}. */
    static Failed neverSent(OutboxMessage message, AmqpException failure, String detail) {
      return new Failed(
          message,
          PublishFailure.SEND_FAILED,
          failure.getClass().getName(),
          detail,
          failure,
          false);
    }
  }

  private record BatchSend(List<UUID> acknowledged, List<Failed> failed, boolean sendFailed) {

    static BatchSend unsent(List<OutboxMessage> rows, AmqpException failure) {
      String detail = rootCauseMessage(failure);
      List<Failed> failed = new ArrayList<>(rows.size());
      for (OutboxMessage row : rows) {
        failed.add(Failed.neverSent(row, failure, detail));
      }
      return new BatchSend(List.of(), failed, true);
    }
  }
}
