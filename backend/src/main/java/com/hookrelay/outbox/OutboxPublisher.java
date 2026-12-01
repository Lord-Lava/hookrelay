package com.hookrelay.outbox;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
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

  static final String BACKLOG_METRIC = "hookrelay.outbox.backlog";
  static final String OLDEST_PENDING_AGE_METRIC = "hookrelay.outbox.oldest_pending_age_seconds";
  static final String PUBLISHED_METRIC = "hookrelay.outbox.published";
  static final String PUBLISH_FAILURES_METRIC = "hookrelay.outbox.publish_failures";
  static final String BATCH_METRIC = "hookrelay.outbox.batch";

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
  private final Timer batchTimer;
  private final AtomicReference<BacklogSample> lastSample = new AtomicReference<>();
  private volatile long lastSampleNanos;

  public OutboxPublisher(
      OutboxStore outboxStore,
      RabbitTemplate rabbitTemplate,
      OutboxProperties properties,
      MeterRegistry meterRegistry,
      @Value("${hookrelay.rabbitmq.exchange}") String exchange,
      @Value("${hookrelay.rabbitmq.routing-key}") String routingKey) {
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
    registerBacklogGauge(meterRegistry, "PENDING", BacklogSample::pending);
    registerBacklogGauge(meterRegistry, "IN_FLIGHT", BacklogSample::inFlight);
    Gauge.builder(
            OLDEST_PENDING_AGE_METRIC,
            lastSample,
            sample -> value(sample, BacklogSample::oldestPendingAgeSeconds))
        .description("Seconds the oldest due PENDING outbox row has waited (NaN before a sample)")
        .register(meterRegistry);
  }

  /**
   * Scheduled entry point. Gated by {@code hookrelay.outbox.scheduling-enabled} so integration
   * tests can disable automatic execution while invoking {@link #publishPendingMessages()}
   * deterministically.
   */
  @Scheduled(fixedDelayString = "${hookrelay.outbox.poll-interval:1000}")
  public void scheduledPublish() {
    if (!properties.schedulingEnabled()) {
      return;
    }
    publishPendingMessages();
  }

  /**
   * One poll: lease recovery, then up to {@code max-batches-per-poll} batches, then a backlog
   * sample when one is due.
   *
   * @return the number of rows published (confirmed and marked) by this poll
   */
  public int publishPendingMessages() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "The outbox publisher must not run inside a database transaction");
    }
    int recovered = outboxStore.recoverExpiredLeases(properties.batchSize());
    if (recovered > 0) {
      log.warn("Outbox lease recovery returned {} expired rows to PENDING", recovered);
    }
    int published = 0;
    for (int batch = 0; batch < properties.maxBatchesPerPoll(); batch++) {
      List<OutboxMessage> claimed =
          outboxStore.claimBatch(lockOwner, properties.leaseSeconds(), properties.batchSize());
      if (claimed.isEmpty()) {
        break;
      }
      BatchResult result = publishBatch(claimed);
      published += result.published();
      if (result.sendFailed()
          || result.published() == 0
          || claimed.size() < properties.batchSize()
          || Thread.currentThread().isInterrupted()) {
        break;
      }
    }
    sampleBacklogIfDue();
    return published;
  }

  /** Samples the backlog now and updates the gauges. Runs on the caller's thread. */
  BacklogSample sampleBacklog() {
    BacklogSample sample = outboxStore.backlogSample();
    lastSample.set(sample);
    lastSampleNanos = System.nanoTime();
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
    List<UUID> marked =
        send.acknowledged().isEmpty()
            ? List.of()
            : outboxStore.markPublished(send.acknowledged(), lockOwner);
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
        failed.add(Failed.sendFailed(row, sendFailure, "not sent after an earlier send failed"));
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
      } else {
        failed.add(
            new Failed(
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
        failureCounters.get(PublishFailure.LEASE_LOST).increment();
        log.warn(
            "Outbox row not marked published: outboxId={} reason={}; another owner holds it and"
                + " it will be published again",
            id,
            PublishFailure.LEASE_LOST.code());
      }
    }
  }

  /**
   * Releases each failed row for a retry with backoff. When a release fails (the database is
   * unavailable) the remaining rows are left to lease recovery.
   */
  private void release(List<Failed> failed) {
    boolean storeAvailable = true;
    for (Failed row : failed) {
      failureCounters.get(row.reason()).increment();
      long delay = retryDelaySeconds(row.message().publishAttempts());
      if (storeAvailable) {
        try {
          outboxStore.releaseForRetry(row.message().id(), lockOwner, delay, row.reason());
        } catch (DataAccessException releaseFailure) {
          storeAvailable = false;
          log.error(
              "Could not release failed outbox rows ({}); their leases will expire",
              releaseFailure.getClass().getSimpleName());
        }
      }
      log.warn(
          "Outbox row not published: outboxId={} reason={} cause={} detail=[{}] retryInSeconds={}",
          row.message().id(),
          row.reason().code(),
          row.cause(),
          row.detail(),
          delay);
    }
  }

  private void sampleBacklogIfDue() {
    long sinceLast = System.nanoTime() - lastSampleNanos;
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

  private record Sent(OutboxMessage message, CorrelationData correlation) {}

  private record Failed(OutboxMessage message, PublishFailure reason, String cause, String detail) {

    static Failed sendFailed(OutboxMessage message, AmqpException failure, String detail) {
      return new Failed(message, PublishFailure.SEND_FAILED, failure.getClass().getName(), detail);
    }
  }

  private record BatchSend(List<UUID> acknowledged, List<Failed> failed, boolean sendFailed) {

    static BatchSend unsent(List<OutboxMessage> rows, AmqpException failure) {
      String detail = rootCauseMessage(failure);
      List<Failed> failed = new ArrayList<>(rows.size());
      for (OutboxMessage row : rows) {
        failed.add(Failed.sendFailed(row, failure, detail));
      }
      return new BatchSend(List.of(), failed, true);
    }
  }
}
