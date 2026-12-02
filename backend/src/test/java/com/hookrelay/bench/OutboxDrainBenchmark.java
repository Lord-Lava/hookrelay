package com.hookrelay.bench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.hookrelay.bench.BenchmarkReport.Floor;
import com.hookrelay.bench.BenchmarkSupport.Run;
import com.hookrelay.bench.BenchmarkSupport.RunResult;
import com.hookrelay.bench.BenchmarkSupport.Summary;
import com.hookrelay.outbox.OutboxProperties;
import com.hookrelay.outbox.OutboxPublisher;
import com.hookrelay.outbox.OutboxStore;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.rabbitmq.client.DeliverCallback;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import io.micrometer.core.instrument.distribution.ValueAtPercentile;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Benchmark B1, outbox drain (remediation step R5.4; audit H-12, section J P1-8): how fast one
 * instance's {@link OutboxPublisher} drains a backlog of due PENDING rows into RabbitMQ.
 *
 * <p>Real PostgreSQL and RabbitMQ (shared Testcontainers servers, this class's own database and
 * virtual host), the production topology declared by the application context, publisher confirms
 * and returns as in {@code application.yml}, and no consumer: fan-out is off and the queue has no
 * length policy, so every message stays queued and is counted. Each run truncates the outbox,
 * purges the queue, seeds the backlog with {@code scripts/bench/sql/seed_outbox.sql} (1 KiB
 * payloads), analyses the table and drives a fresh publisher until no PENDING or IN_FLIGHT row is
 * left. The publisher's settings are {@link OutboxProperties#defaults()} unless a benchmark varies
 * one.
 *
 * <p>Two cadences. {@code scheduled} is the production loop: {@link
 * OutboxPublisher#scheduledPublish()} under {@code @Scheduled(fixedDelay)} semantics, one round (a
 * poll, and up to {@code max-immediate-polls} more at once while each poll is saturated,
 * remediation step R5.4b), then {@code poll-interval} (1 s) of rest, emulated with {@link
 * ScheduledExecutorService#scheduleWithFixedDelay} exactly as Spring's scheduler runs it. {@code
 * back-to-back} starts the next poll as soon as the previous one returns: the publisher's own
 * capability, the bound of the adaptive round.
 */
@Tag(Tags.BENCH)
@Timeout(value = 60, unit = TimeUnit.MINUTES)
class OutboxDrainBenchmark extends AbstractHookRelayIntegrationTest {

  private static final Logger log = LoggerFactory.getLogger(OutboxDrainBenchmark.class);

  private static final String QUEUE = "hookrelay.events.ingested.v1";
  private static final String BATCH_TIMER = "hookrelay.outbox.batch";
  private static final String PUBLISH_FAILURES = "hookrelay.outbox.publish_failures";
  private static final UUID PROJECT = UUID.fromString("8b0c7a5e-5d6f-4c41-9a43-3f6f2f7f0b01");
  private static final int PAYLOAD_BYTES = 1024;
  private static final int TEN_THOUSAND = 10_000;
  private static final int HUNDRED_THOUSAND = 100_000;
  private static final double FLOOR_SECONDS = 60;
  private static final Duration DRAIN_BOUND = Duration.ofMinutes(15);
  private static final Duration QUEUE_COUNT_BOUND = Duration.ofSeconds(60);

  @DynamicPropertySource
  static void publisherWithoutSchedule(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.outbox.enabled", () -> "true");
    // The context's own publisher stays idle; each run drives a fresh one.
    registry.add("hookrelay.outbox.scheduling-enabled", () -> "false");
  }

  @Autowired private JdbcTemplate jdbc;
  @Autowired private RabbitTemplate rabbitTemplate;
  @Autowired private RabbitAdmin rabbitAdmin;
  @Autowired private OutboxStore outboxStore;

  @Value("${hookrelay.rabbitmq.exchange}")
  private String exchange;

  @Value("${hookrelay.rabbitmq.routing-key}")
  private String routingKey;

  @BeforeEach
  void declareTopology() {
    // Declares the production exchanges, queues and bindings of RabbitMqConfiguration.
    rabbitAdmin.initialize();
    assertThat(rabbitAdmin.getQueueInfo(QUEUE)).isNotNull();
  }

  // ==================== FLOOR ====================

  @Test
  void
      givenTenThousandPendingRows_whenDrainedBySingleInstance_thenCompletesWithinFloorAndReportsRate()
          throws Exception {
    // Given: 10,000 due PENDING rows per run, RabbitMQ without a consumer, production settings
    OutboxProperties properties = OutboxProperties.defaults();

    // When: one publisher on the production cadence drains the backlog, warm-up plus three runs
    List<Run> runs =
        BenchmarkSupport.measure(
            (index, warmup) -> drain(TEN_THOUSAND, properties, Cadence.SCHEDULED));

    // Then: the report is written first, so a failed floor still leaves its evidence
    Summary summary = BenchmarkSupport.summarise(runs);
    Floor floor =
        Floor.atMost(
            "10,000 rows drained in <= 60 s (>= 167 msg/s)", FLOOR_SECONDS, summary.median());
    Path file =
        report(
                "outbox-drain-10k",
                "B1: 10,000-row backlog drained by one publisher on the production schedule",
                TEN_THOUSAND,
                properties,
                Cadence.SCHEDULED,
                runs)
            .floor(floor)
            .target(">= 500 msg/s (10,000 rows in <= 20 s) on the reference environment")
            .write();
    log.info(
        "R5.4 B1 outbox-drain-10k: median {} s, floor met {}, {}",
        summary.median(),
        floor.met(),
        file);
    assertThat(floor.met())
        .as(
            "B1 floor: median drain of 10,000 rows %s s, limit %s s",
            summary.median(), FLOOR_SECONDS)
        .isTrue();
  }

  // ==================== INFORMATIONAL ====================

  @ParameterizedTest(name = "batch-size {0}")
  @ValueSource(ints = {25, 100, 500})
  void
      givenTenThousandPendingRows_whenDrainedBackToBackWithBatchSize_thenRateAndChannelChurnRecorded(
          int batchSize) throws Exception {
    // Given: the production settings with this batch size
    OutboxProperties properties =
        new OutboxProperties(true, false, null, batchSize, null, null, null, null, null, null);

    // When: polls run back to back (no poll-interval pause)
    List<Run> runs =
        BenchmarkSupport.measure(
            (index, warmup) -> drain(TEN_THOUSAND, properties, Cadence.BACK_TO_BACK));

    // Then: informational, no floor; one channel is opened per batch
    Summary summary = BenchmarkSupport.summarise(runs);
    Path file =
        report(
                "outbox-drain-10k-back-to-back-batch-" + batchSize,
                "B1 variant: publisher capability without the poll pause, batch-size " + batchSize,
                TEN_THOUSAND,
                properties,
                Cadence.BACK_TO_BACK,
                runs)
            .write();
    log.info("R5.4 B1 back-to-back batch {}: median {} s, {}", batchSize, summary.median(), file);
    assertThat(summary.measuredRuns()).isEqualTo(BenchmarkSupport.MEASURED_RUNS);
  }

  @Test
  void
      givenHundredThousandPendingRows_whenDrainedOnTheProductionCadence_thenRateRecordedAgainstTarget()
          throws Exception {
    // Given: 100,000 due PENDING rows per measured run (the warm-up drains 10,000), production
    // settings
    OutboxProperties properties = OutboxProperties.defaults();

    // When: the production loop of adaptive rounds drains the backlog
    List<Run> runs =
        BenchmarkSupport.measure((index, warmup) ->
            drain(warmup ? TEN_THOUSAND : HUNDRED_THOUSAND, properties, Cadence.SCHEDULED));

    // Then: informational; the approved target is 100,000 rows in <= 200 s
    Summary summary = BenchmarkSupport.summarise(runs);
    Path file =
        report(
                "outbox-drain-100k-scheduled",
                "B1: 100,000-row backlog drained by one publisher on the production schedule"
                    + " (warm-up: 10,000 rows)",
                HUNDRED_THOUSAND,
                properties,
                Cadence.SCHEDULED,
                runs)
            .target("100,000 rows in <= 200 s on the reference environment")
            .write();
    log.info("R5.4b B1 outbox-drain-100k-scheduled: median {} s, {}", summary.median(), file);
    assertThat(summary.measuredRuns()).isEqualTo(BenchmarkSupport.MEASURED_RUNS);
  }

  @Test
  void givenHundredThousandPendingRows_whenDrained_thenRateRecorded() throws Exception {
    // Given: 100,000 due PENDING rows per measured run (the warm-up drains 10,000)
    OutboxProperties properties = OutboxProperties.defaults();

    // When: back to back, so the run measures how the publisher scales with the backlog size
    List<Run> runs =
        BenchmarkSupport.measure((index, warmup) ->
            drain(warmup ? TEN_THOUSAND : HUNDRED_THOUSAND, properties, Cadence.BACK_TO_BACK));

    // Then: informational
    Summary summary = BenchmarkSupport.summarise(runs);
    Path file =
        report(
                "outbox-drain-100k",
                "B1: 100,000-row backlog drained by one publisher, polls back to back"
                    + " (warm-up: 10,000 rows)",
                HUNDRED_THOUSAND,
                properties,
                Cadence.BACK_TO_BACK,
                runs)
            .write();
    log.info("R5.4 B1 outbox-drain-100k: median {} s, {}", summary.median(), file);
    assertThat(summary.measuredRuns()).isEqualTo(BenchmarkSupport.MEASURED_RUNS);
  }

  // ==================== ONE RUN ====================

  private RunResult drain(int rows, OutboxProperties properties, Cadence cadence) throws Exception {
    resetOutboxAndQueue();
    BenchSql.run(
        jdbc,
        "seed_outbox.sql",
        Map.of("rows", rows, "payload_bytes", PAYLOAD_BYTES, "project_id", PROJECT));
    jdbc.execute("ANALYZE outbox_messages");
    assertThat(
            jdbc.queryForList(
                    """
                    SELECT count(*), min(octet_length(payload::text)), max(octet_length(payload::text))
                    FROM outbox_messages WHERE status = 'PENDING' AND available_at <= now()
                    """)
                .getFirst()
                .values())
        .as("seeded rows and payload sizes")
        .containsExactly((long) rows, PAYLOAD_BYTES, PAYLOAD_BYTES);

    SimpleMeterRegistry registry = registryWithBatchPercentiles();
    OutboxPublisher publisher =
        new OutboxPublisher(
            outboxStore, rabbitTemplate, properties, registry, exchange, routingKey);
    List<Double> pollMillis = Collections.synchronizedList(new ArrayList<>());
    long started = System.nanoTime();
    long finished =
        cadence == Cadence.SCHEDULED
            ? drainOnSchedule(publisher, properties.pollInterval(), pollMillis)
            : drainBackToBack(publisher, pollMillis);
    double seconds = (finished - started) / 1e9;

    // Every row published exactly once into the queue: nothing lost, nothing duplicated.
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_messages WHERE status = 'PUBLISHED'", Long.class))
        .isEqualTo(rows);
    await().atMost(QUEUE_COUNT_BOUND).untilAsserted(() -> assertThat(queueDepth()).isEqualTo(rows));
    long queueDepth = queueDepth();
    // Equal counts cannot tell a lost message from a duplicate: compare the identities too.
    assertQueuedIdentitiesMatchOutbox(rows);

    Timer batches = registry.get(BATCH_TIMER).timer();
    double failures =
        registry.find(PUBLISH_FAILURES).counters().stream().mapToDouble(Counter::count).sum();
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("rows", rows);
    details.put("drainSeconds", BenchmarkSupport.round(seconds));
    details.put("messagesPerSecond", BenchmarkSupport.round(rows / seconds));
    details.put(cadence == Cadence.SCHEDULED ? "rounds" : "polls", pollMillis.size());
    details.put("batches", batches.count());
    details.put("channelsOpenedPerSecond", BenchmarkSupport.round(batches.count() / seconds));
    details.put("batchTimer", batchTimer(batches));
    details.put("publishFailures", failures);
    details.put("queueDepth", queueDepth);
    log.info("R5.4 B1 run: {}", details);
    return new RunResult(seconds, List.copyOf(pollMillis), details);
  }

  /**
   * The production loop: a scheduled round ({@link OutboxPublisher#scheduledPublish()}), then
   * {@code pollInterval} of rest, until the backlog is gone. Each sample is one round.
   */
  private long drainOnSchedule(
      OutboxPublisher publisher, Duration pollInterval, List<Double> pollMillis) throws Exception {
    CompletableFuture<Long> drained = new CompletableFuture<>();
    ScheduledExecutorService scheduler =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("bench-outbox-poll").factory());
    try {
      scheduler.scheduleWithFixedDelay(
          () -> {
            if (drained.isDone()) {
              return;
            }
            try {
              pollMillis.add(timedRound(publisher));
              if (!backlogRemains()) {
                drained.complete(System.nanoTime());
              }
            } catch (RuntimeException failure) {
              drained.completeExceptionally(failure);
            }
          },
          0,
          pollInterval.toMillis(),
          TimeUnit.MILLISECONDS);
      return drained.get(DRAIN_BOUND.toMillis(), TimeUnit.MILLISECONDS);
    } finally {
      scheduler.shutdownNow();
      assertThat(scheduler.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }
  }

  /** The next poll starts as soon as the previous one returns. */
  private long drainBackToBack(OutboxPublisher publisher, List<Double> pollMillis) {
    long deadline = System.nanoTime() + DRAIN_BOUND.toNanos();
    do {
      pollMillis.add(timedPoll(publisher));
      assertThat(System.nanoTime()).as("drain within %s", DRAIN_BOUND).isLessThan(deadline);
    } while (backlogRemains());
    return System.nanoTime();
  }

  private static double timedRound(OutboxPublisher publisher) {
    long start = System.nanoTime();
    publisher.scheduledPublish();
    return (System.nanoTime() - start) / 1e6;
  }

  private static double timedPoll(OutboxPublisher publisher) {
    long start = System.nanoTime();
    publisher.publishPendingMessages();
    return (System.nanoTime() - start) / 1e6;
  }

  private boolean backlogRemains() {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM outbox_messages WHERE status IN ('PENDING','IN_FLIGHT'))",
            Boolean.class));
  }

  // ==================== REPORT ====================

  private BenchmarkReport report(
      String name,
      String description,
      int datasetSize,
      OutboxProperties properties,
      Cadence cadence,
      List<Run> runs) {
    Summary summary = BenchmarkSupport.summarise(runs);
    return BenchmarkReport.named(name, description)
        .metric("drainSeconds", "s")
        .datasetSize(datasetSize)
        .configuration("cadence", cadence.label)
        .configuration("payloadBytes", PAYLOAD_BYTES)
        .configuration("batchSize", properties.batchSize())
        .configuration("maxBatchesPerPoll", properties.maxBatchesPerPoll())
        .configuration(
            "maxImmediatePolls",
            cadence == Cadence.SCHEDULED ? properties.maxImmediatePolls() : "n/a (back to back)")
        .configuration("pollIntervalMs", properties.pollInterval().toMillis())
        .configuration("leaseSeconds", properties.leaseSeconds())
        .configuration("confirmTimeoutSeconds", properties.confirmTimeoutSeconds())
        .configuration("publishers", 1)
        .configuration("consumer", "none (fan-out off, no queue length policy)")
        .configuration("queue", QUEUE + " (classic, durable, persistent messages)")
        .runs(runs, cadence == Cadence.SCHEDULED ? "roundMs" : "pollMs")
        .derived("medianMessagesPerSecond", BenchmarkSupport.round(datasetSize / summary.median()));
  }

  // ==================== HELPERS ====================

  private void resetOutboxAndQueue() {
    rabbitTemplate.execute(channel -> channel.queuePurge(QUEUE));
    jdbc.execute("TRUNCATE outbox_messages");
  }

  /**
   * After timing ends: consumes the queue and checks that it held exactly one message per outbox
   * row, identified by the outbox id (the message id the publisher sets), and nothing else.
   */
  private void assertQueuedIdentitiesMatchOutbox(int rows) {
    List<String> outboxIds =
        jdbc.queryForList("SELECT id::text FROM outbox_messages", String.class);
    Map<String, Integer> received = new ConcurrentHashMap<>();
    CountDownLatch all = new CountDownLatch(rows);
    rabbitTemplate.execute(channel -> {
      channel.basicQos(1_000);
      DeliverCallback count =
          (consumerTag, delivery) -> {
            received.merge(
                String.valueOf(delivery.getProperties().getMessageId()), 1, Integer::sum);
            channel.basicAck(delivery.getEnvelope().getDeliveryTag(), false);
            all.countDown();
          };
      String consumer = channel.basicConsume(QUEUE, false, count, consumerTag -> {});
      try {
        assertThat(all.await(QUEUE_COUNT_BOUND.toMillis(), TimeUnit.MILLISECONDS))
            .as("all %s queued messages consumed within %s", rows, QUEUE_COUNT_BOUND)
            .isTrue();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(
            "interrupted while consuming the drained queue", interrupted);
      } finally {
        channel.basicCancel(consumer);
      }
      return null;
    });
    assertThat(received).as("one message per outbox id").hasSize(rows);
    assertThat(received.keySet()).containsExactlyInAnyOrderElementsOf(outboxIds);
    assertThat(received.values()).as("messages per outbox id").containsOnly(1);
    assertThat(queueDepth()).as("queue empty after the identity check").isZero();
  }

  private long queueDepth() {
    QueueInformation information = rabbitAdmin.getQueueInfo(QUEUE);
    assertThat(information).isNotNull();
    return information.getMessageCount();
  }

  /**
   * A registry on which the publisher's batch timer keeps p50/p95/p99 (three significant digits)
   * over the whole run instead of Micrometer's default two-minute decaying window.
   */
  private static SimpleMeterRegistry registryWithBatchPercentiles() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    registry
        .config()
        .meterFilter(
            new MeterFilter() {
              @Override
              public DistributionStatisticConfig configure(
                  Meter.Id id, DistributionStatisticConfig config) {
                if (!id.getName().equals(BATCH_TIMER)) {
                  return config;
                }
                return DistributionStatisticConfig.builder()
                    .percentiles(0.5, 0.95, 0.99)
                    .percentilePrecision(3)
                    .expiry(Duration.ofHours(2))
                    .bufferLength(1)
                    .build()
                    .merge(config);
              }
            });
    return registry;
  }

  private static Map<String, Object> batchTimer(Timer timer) {
    Map<String, Object> summary = new LinkedHashMap<>();
    summary.put("count", timer.count());
    summary.put("meanMs", BenchmarkSupport.round(timer.mean(TimeUnit.MILLISECONDS)));
    summary.put("maxMs", BenchmarkSupport.round(timer.max(TimeUnit.MILLISECONDS)));
    for (ValueAtPercentile percentile : timer.takeSnapshot().percentileValues()) {
      summary.put(
          "p" + Math.round(percentile.percentile() * 100) + "Ms",
          BenchmarkSupport.round(percentile.value(TimeUnit.MILLISECONDS)));
    }
    summary.put("percentileSource", "Micrometer histogram estimate, 3 significant digits");
    return summary;
  }

  private enum Cadence {
    SCHEDULED("scheduled (adaptive rounds, fixed delay = poll-interval after each, as @Scheduled)"),
    BACK_TO_BACK("back-to-back (next poll starts when the previous returns)");

    private final String label;

    Cadence(String label) {
      this.label = label;
    }
  }
}
