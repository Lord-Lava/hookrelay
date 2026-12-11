package com.hookrelay.resilience;

import static com.hookrelay.resilience.ResilienceFixtures.DLQ;
import static com.hookrelay.resilience.ResilienceFixtures.QUEUE;
import static com.hookrelay.resilience.ResilienceFixtures.fanoutOutcome;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.messaging.FanoutConsumer;
import com.hookrelay.event.application.EventIngestionService;
import com.hookrelay.outbox.OutboxPublisher;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.containers.ContainerPause;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

/**
 * Audit Appendix A row 20 (remediation step R9.1): RabbitMQ unavailable and recovering, for the
 * outbox publisher and for the fan-out consumer.
 *
 * <p>The outage is the shared RabbitMQ container frozen with {@code docker pause} ({@link
 * ContainerPause}): the port still accepts TCP, the broker never answers, so a send that was
 * already written to the socket gets no confirm. The publisher and the consumer are the context's
 * own beans with the production connection factory settings ({@code application.yml}: 5 s
 * connection timeout, correlated confirms, mandatory returns); only the confirm deadline is
 * shortened to 2 s. Every publisher poll runs on a separate thread under a bound (60 s, or the time
 * left of the loop it belongs to) and is cancelled if it overruns, so a publisher that blocked
 * would fail the test instead of hanging the build. Delivery is at least once: messages that
 * reached the broker during the outage without a confirm are published again after it, and the
 * tests count those duplicates instead of hiding them.
 *
 * <p>For the consumer, a {@link FanoutGate} is closed before the listener starts, so the listener
 * is held inside its first fan-outs and cannot finish the stream before the broker is frozen or
 * work off its prefetched messages while it is; the test checks that part of the stream is still
 * not fanned out immediately before the unpause, and then that the listener finishes it after the
 * recovery.
 */
@Tag(Tags.FAILURE_INJECTION)
class OutboxBrokerOutageFailureInjectionTest extends AbstractHookRelayIntegrationTest {

  private static final Logger LOG =
      LoggerFactory.getLogger(OutboxBrokerOutageFailureInjectionTest.class);
  private static final int ROWS = 10;
  private static final int STREAM = 100;
  private static final Duration POLL_BOUND = Duration.ofSeconds(60);
  private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(60);

  /** Advisory-lock key of the fan-out gate; advisory locks are scoped to the context's database. */
  private static final long GATE_KEY = 91_020L;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.outbox.enabled", () -> "true");
    registry.add("hookrelay.outbox.scheduling-enabled", () -> "false");
    registry.add("hookrelay.outbox.poll-interval", () -> "3600000");
    registry.add("hookrelay.outbox.confirm-timeout-seconds", () -> "2");
    registry.add("hookrelay.outbox.max-publish-backoff-seconds", () -> "1");
    registry.add("hookrelay.fanout.enabled", () -> "true");
    registry.add("hookrelay.fanout.rollout-reviewed", () -> "true");
    registry.add("hookrelay.fanout.accept-events-from", () -> "2000-01-01T00:00:00Z");
  }

  @Autowired private JdbcTemplate jdbc;
  @Autowired private DataSource dataSource;
  @Autowired private EventIngestionService ingestion;
  @Autowired private ObjectMapper mapper;
  @Autowired private RabbitTemplate rabbit;
  @Autowired private OutboxPublisher publisher;
  @Autowired private FanoutConsumer consumer;
  @Autowired private MeterRegistry meters;

  private ResilienceFixtures fixtures;
  private FanoutGate gate;
  private ExecutorService pollThread;

  @BeforeEach
  void stopListenerAndEmptyQueues() {
    consumer.stop();
    fixtures = new ResilienceFixtures(jdbc, ingestion, mapper, rabbit);
    fixtures.reset();
    gate = new FanoutGate(jdbc, dataSource, GATE_KEY);
    gate.install();
    pollThread = Executors.newSingleThreadExecutor();
  }

  @AfterEach
  void stopListenerAndPollThread() {
    consumer.stop();
    BoundedShutdown.stopOrFail(pollThread, Duration.ofSeconds(5));
    gate.remove();
    // The outage test leaves its rows PENDING; the publisher would claim them in the next test
    fixtures.reset();
  }

  // ==================== PUBLISHER DURING THE OUTAGE ====================

  @Test
  void
      givenBrokerPaused_whenPublishing_thenRowsReturnToPendingWithPublisherErrorAndNoneMarkedPublished() {
    // Given: ten due outbox rows and a publisher whose channel to the broker is open
    UUID project = fixtures.project("r91-row20-outage");
    seedEvents(project, ROWS);
    warmUpChannel();

    int published;
    try (ContainerPause _ = ContainerPause.pause(SharedContainers.rabbitmq())) {
      // When: one poll while the broker does not answer
      published = boundedPoll();
    }

    // Then: nothing marked published; every row is PENDING again with the publisher's reason,
    // its attempt counted and its lease released
    assertThat(published).isZero();
    assertThat(fixtures.outboxRows(project, "PUBLISHED")).isZero();
    Map<String, Long> reasons = pendingReasons(project);
    assertThat(reasons).containsOnlyKeys("confirm_timeout");
    assertThat(reasons.get("confirm_timeout")).isEqualTo(ROWS);
    assertThat(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM outbox_messages
                WHERE project_id = ? AND status = 'PENDING' AND publish_attempts = 1
                  AND locked_by IS NULL AND locked_until IS NULL
                """,
                Long.class,
                project))
        .isEqualTo(ROWS);
  }

  // ==================== PUBLISHER AFTER THE OUTAGE ====================

  @Test
  void givenBrokerUnpaused_whenPublishing_thenBacklogDrainsAndEveryEventIsPublished() {
    // Given: ten rows whose first publication failed during an outage that has ended
    UUID project = fixtures.project("r91-row20-recovery");
    List<UUID> rows = seedEvents(project, ROWS);
    warmUpChannel();
    try (ContainerPause _ = ContainerPause.pause(SharedContainers.rabbitmq())) {
      assertThat(boundedPoll()).isZero();
    }
    assertThat(fixtures.outboxRows(project, "PENDING")).isEqualTo(ROWS);

    // When: the publisher polls until its backoff has passed and the backlog is drained
    publishUntil(
        DRAIN_TIMEOUT,
        "every outbox row of the project published after the outage",
        () -> fixtures.outboxRows(project, "PUBLISHED") == ROWS);

    // Then: every event is published; the queue holds each at least once, and the copies the
    // broker accepted during the outage without a confirm are duplicates, counted here
    assertThat(fixtures.outboxRows(project, "PUBLISHED")).isEqualTo(ROWS);
    List<String> copies = fixtures.browse(QUEUE);
    Map<String, Long> perMessage =
        copies.stream().collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
    assertThat(perMessage.keySet())
        .containsExactlyInAnyOrderElementsOf(rows.stream().map(UUID::toString).toList());
    assertThat(perMessage.values()).allSatisfy(count -> assertThat(count).isBetween(1L, 2L));
    long duplicates = copies.size() - ROWS;
    assertThat(duplicates).isBetween(0L, (long) ROWS);
    LOG.info(
        "R9.1 row 20 publisher: rows={} queueDepth={} duplicates={}",
        ROWS,
        copies.size(),
        duplicates);
  }

  // ==================== CONSUMER DURING AND AFTER THE OUTAGE ====================

  @Test
  void givenBrokerPausedDuringConsumption_whenUnpaused_thenConsumerResumesWithoutLoss()
      throws SQLException {
    // Given: a stream of one hundred published events, each with one recipient
    UUID project = fixtures.project("r91-row20-consumer");
    fixtures.subscribedEndpoint(project);
    seedEvents(project, STREAM);
    publishUntil(
        Duration.ofSeconds(30),
        "every event of the stream published",
        () -> fixtures.outboxRows(project, "PUBLISHED") == STREAM);
    Poll.untilEquals(
        Duration.ofSeconds(10),
        Poll.DEFAULT_INTERVAL,
        "stream queued",
        STREAM,
        () -> fixtures.ready(QUEUE));
    double createdBefore = fanoutOutcome(meters, "created");
    double duplicateBefore = fanoutOutcome(meters, "duplicate");

    // When: the gate is closed before the listener starts, so the listener's first fan-outs wait
    // inside their insert and it cannot drain the stream before or during the outage; the broker
    // freezes while they wait with the rest of the stream delivered or queued, and comes back;
    // then the gate opens
    long handledAtPause;
    long handledDuringPause;
    long fannedOutBeforeUnpause;
    try (Connection blocking = gate.close()) {
      consumer.start();
      Poll.until(
          Duration.ofSeconds(10),
          Duration.ofMillis(10),
          "listener's fan-out transaction waiting at the gate",
          () -> gate.waiting() >= 1);
      try (ContainerPause _ = ContainerPause.pause(SharedContainers.rabbitmq())) {
        handledAtPause = handled(createdBefore, duplicateBefore);
        AtomicLong previous = new AtomicLong(-1);
        Poll.until(
            Duration.ofSeconds(5),
            Duration.ofMillis(500),
            "listener idle during the outage",
            () ->
                previous.getAndSet(handled(createdBefore, duplicateBefore))
                    == handled(createdBefore, duplicateBefore));
        handledDuringPause = handled(createdBefore, duplicateBefore);
        assertThat(consumer.isRunning()).isTrue();
        // Then: immediately before the broker answers again, part of the stream is not fanned
        // out yet, so the recovery below has work left to prove
        fannedOutBeforeUnpause = fixtures.rows("event_fanouts", project);
        assertThat(fannedOutBeforeUnpause).isLessThan(STREAM);
      }
      blocking.commit();
    }
    assertThat(handledAtPause).isLessThan(STREAM);

    // Then: every event fans out exactly once; nothing was lost, rejected or dead-lettered
    Poll.until(
        DRAIN_TIMEOUT,
        Duration.ofMillis(100),
        "every event of the stream fanned out after the outage",
        () -> fixtures.rows("event_fanouts", project) == STREAM);
    Poll.untilEquals(
        Duration.ofSeconds(20),
        Poll.DEFAULT_INTERVAL,
        "queue drained",
        0,
        () -> fixtures.ready(QUEUE));
    assertThat(fixtures.rows("deliveries", project)).isEqualTo(STREAM);
    assertThat(fixtures.rows("fanout_rejections", project)).isZero();
    assertThat(fixtures.ready(DLQ)).isZero();
    double created = fanoutOutcome(meters, "created") - createdBefore;
    double duplicate = fanoutOutcome(meters, "duplicate") - duplicateBefore;
    assertThat(created).isEqualTo(STREAM);
    LOG.info(
        "R9.1 row 20 consumer: stream={} handledAtPause={} handledDuringPause={}"
            + " fannedOutBeforeUnpause={} created={} duplicates={}",
        STREAM,
        handledAtPause,
        handledDuringPause,
        fannedOutBeforeUnpause,
        (long) created,
        (long) duplicate);
  }

  // ==================== HELPERS ====================

  private List<UUID> seedEvents(UUID project, int count) {
    for (int event = 0; event < count; event++) {
      fixtures.event(project);
    }
    List<UUID> rows = fixtures.outboxIds(project);
    assertThat(new HashSet<>(rows)).hasSize(count);
    return rows;
  }

  /** Opens the template's connection and caches a channel, as any earlier publish would have. */
  private void warmUpChannel() {
    Boolean open = rabbit.execute(channel -> channel.isOpen());
    assertThat(open).isTrue();
  }

  /** One publisher poll on the poll thread, failing the test if it runs longer than the bound. */
  private int boundedPoll() {
    return boundedPoll(POLL_BOUND);
  }

  /**
   * One publisher poll on the poll thread, failing the test if it runs longer than {@code bound}. A
   * poll that overruns is cancelled (its thread interrupted) before the failure is thrown, so it
   * cannot run on into the next test's fixture cleanup.
   */
  private int boundedPoll(Duration bound) {
    Future<Integer> poll = pollThread.submit(publisher::publishPendingMessages);
    try {
      return poll.get(bound.toNanos(), TimeUnit.NANOSECONDS);
    } catch (TimeoutException overrun) {
      poll.cancel(true);
      throw new AssertionError("publisher poll did not return within " + bound, overrun);
    } catch (ExecutionException failed) {
      throw new AssertionError("publisher poll failed", failed.getCause());
    } catch (InterruptedException interrupted) {
      poll.cancel(true);
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted waiting for a publisher poll", interrupted);
    }
  }

  /**
   * Polls the publisher on the poll thread until {@code done} holds, each poll bounded by the time
   * left of {@code timeout}, so a poll that blocks cannot carry the loop past its deadline.
   */
  private void publishUntil(Duration timeout, String what, BooleanSupplier done) {
    long deadline = System.nanoTime() + timeout.toNanos();
    Poll.until(
        timeout,
        Duration.ofMillis(100),
        what,
        () -> {
          long remaining = deadline - System.nanoTime();
          if (remaining > 0) {
            boundedPoll(Duration.ofNanos(remaining));
          }
          return done.getAsBoolean();
        });
  }

  private Map<String, Long> pendingReasons(UUID project) {
    return jdbc
        .queryForList(
            "SELECT last_error FROM outbox_messages WHERE project_id = ? AND status = 'PENDING'",
            String.class,
            project)
        .stream()
        .collect(Collectors.groupingBy(String::valueOf, Collectors.counting()));
  }

  private long handled(double createdBefore, double duplicateBefore) {
    return Math.round(
        fanoutOutcome(meters, "created")
            - createdBefore
            + fanoutOutcome(meters, "duplicate")
            - duplicateBefore);
  }
}
