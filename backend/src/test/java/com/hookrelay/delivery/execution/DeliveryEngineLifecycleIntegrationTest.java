package com.hookrelay.delivery.execution;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.HookRelayApplication;
import com.hookrelay.delivery.application.DeliveryDispatcher;
import com.hookrelay.delivery.application.DeliveryDispatcherConfiguration;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.delivery.transport.SsrfSafeWebhookTransport;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.event.api.CreateEventRequest;
import com.hookrelay.event.application.EventIngestionService;
import com.hookrelay.event.application.EventIngestionService.AcceptedEvent;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.spring.AbstractDispatcherEnabledIntegrationTest;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.spring.HookRelayTestConfiguration;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.RecordedRequest;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import com.hookrelay.testsupport.tls.TestCertificates;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.ObjectMapper;

/**
 * Scenarios S8 and S10 of remediation step R3.5 in the real application context: outbox publishing,
 * fan-out and the dispatcher enabled against Testcontainers PostgreSQL and RabbitMQ and the
 * loopback TLS receiver, with four delivery workers.
 *
 * <p>The only addition to the production context is a {@code @Primary} {@link
 * ThreadRecordingTransport} around the production {@link SsrfSafeWebhookTransport} (INV-7). S10
 * runs in this class's managed context ({@code @SpringBootTest}, marked by {@code
 * test.context.marker}). S8 closes an application, so it starts one of its own with the same
 * flavour and configuration classes; the invariant sampler and its assertions read PostgreSQL
 * through an independent connection, which outlives the application's pool.
 */
@Tag(Tags.E2E)
@ExtendWith(OutputCaptureExtension.class)
@Import(DeliveryEngineLifecycleIntegrationTest.ThreadRecordingConfiguration.class)
class DeliveryEngineLifecycleIntegrationTest extends AbstractDispatcherEnabledIntegrationTest {

  private static final Logger log =
      LoggerFactory.getLogger(DeliveryEngineLifecycleIntegrationTest.class);

  private static final String INSTANCE_ID = "lifecycle-r35";
  private static final String DRAIN_INSTANCE_ID = "drain-r35";
  private static final int WORKERS = 4;
  private static final Duration OUTBOX_BOUND = Duration.ofSeconds(2);
  private static final Duration STATE_BOUND = Duration.ofSeconds(15);
  private static final Duration PROBE_INTERVAL = Duration.ofMillis(20);
  private static final Duration CLOSE_JOIN_MARGIN = Duration.ofSeconds(10);

  @DynamicPropertySource
  static void lifecycleFlavour(DynamicPropertyRegistry registry) {
    registry.add("test.context.marker", () -> "r35-delivery-engine-lifecycle");
    registry.add("hookrelay.delivery.dispatcher.instance-id", () -> INSTANCE_ID);
    registry.add("hookrelay.delivery.dispatcher.max-concurrent-claims", () -> WORKERS);
  }

  @Autowired private Environment environment;
  @Autowired private JdbcTemplate contextJdbc;
  @Autowired private EndpointService endpointService;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private EventIngestionService eventIngestion;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private ThreadRecordingTransport recordingTransport;

  @Autowired
  @Qualifier(DeliveryDispatcherConfiguration.WORKER_EXECUTOR)
  private ThreadPoolExecutor workerExecutor;

  private JdbcTemplate independent;
  private ExecutionScenario scenario;

  @BeforeEach
  void newScenario() {
    recordingTransport.clear();
    receiver.clearRecordings();
    independent =
        new JdbcTemplate(
            new DriverManagerDataSource(
                environment.getRequiredProperty("spring.datasource.url"),
                environment.getRequiredProperty("spring.datasource.username"),
                environment.getRequiredProperty("spring.datasource.password")));
    scenario = new ExecutionScenario(contextJdbc, endpointService, fanoutStore, receiver);
  }

  // ==================== OUTBOX PROGRESS UNDER SATURATION ====================

  @Test
  void givenSaturatedWorkers_whenOutboxRowPending_thenPublishedWithinTwoSeconds(
      CapturedOutput output) throws Exception {
    // Given: every delivery worker is held by the receiver
    CountDownLatch release = new CountDownLatch(1);
    UUID tenant = scenario.project("s10");
    List<UUID> endpoints =
        IntStream.rangeClosed(1, WORKERS)
            .mapToObj(index ->
                scenario.endpoint(
                    tenant, "/s10/held-" + index, ScriptedResponse.status(200).heldUntil(release)))
            .toList();
    List<UUID> deliveries;
    Duration publishedAfter;
    try (InvariantSampler sampler =
        InvariantSampler.start(independent, Map.of(INSTANCE_ID, WORKERS))) {
      try {
        deliveries = scenario.fanOut(tenant, endpoints);
        Poll.until(
            STATE_BOUND,
            PROBE_INTERVAL,
            "all four workers busy on held requests",
            () ->
                workerExecutor.getActiveCount() == WORKERS
                    && receiver.requests().size() == WORKERS);

        // When: an event is accepted while no worker is free
        UUID eventProject = scenario.project("s10-events");
        AcceptedEvent accepted =
            eventIngestion.accept(
                eventProject,
                new CreateEventRequest(
                    "invoice.paid", objectMapper.readTree("{\"amount\":\"49.99\"}")),
                "r35-s10-" + UUID.randomUUID());
        long acceptedAt = System.nanoTime();

        // Then: the outbox publisher, on its own scheduler thread, publishes within 2 s
        Poll.untilEquals(
            OUTBOX_BOUND,
            PROBE_INTERVAL,
            "outbox row PUBLISHED",
            "PUBLISHED",
            () -> outboxStatus(eventProject, accepted.eventId()));
        publishedAfter = Duration.ofNanos(System.nanoTime() - acceptedAt);
        assertThat(publishedAfter).isLessThanOrEqualTo(OUTBOX_BOUND);
        assertThat(workerExecutor.getActiveCount()).isEqualTo(WORKERS);
        assertThat(scenario.deliveriesWithStatus(tenant, "IN_PROGRESS")).isEqualTo(WORKERS);
        // The workers stay held until the sampler has seen all four leases at once: the window
        // above can be shorter than one sampling round on a loaded runner (CI run 49634449255
        // recorded maxInFlight 1 in a 0.4 s run), and maxInFlight below checks the bound, not luck.
        Poll.until(
            STATE_BOUND,
            PROBE_INTERVAL,
            "sampler observed all four workers in flight",
            () -> sampler.maxInFlight(INSTANCE_ID) == WORKERS);
      } finally {
        release.countDown();
      }
      Poll.until(
          STATE_BOUND,
          PROBE_INTERVAL,
          "held deliveries DELIVERED",
          () -> scenario.deliveriesWithStatus(tenant, "DELIVERED") == WORKERS);
      assertThat(sampler.maxInFlight(INSTANCE_ID)).isEqualTo(WORKERS);
      log.info(
          "R3.5 S10 summary: publishedAfterMs={} activeWorkersWhilePublishing={} {}",
          publishedAfter.toMillis(),
          WORKERS,
          sampler.summary());
    }
    assertThat(deliveries).hasSize(WORKERS);
    ExecutionInvariants.assertDuplicatesMatchUnknownAttempts(receiver.requests(), independent);
    ExecutionInvariants.assertSendsOnWorkerThreads(recordingTransport.threadNames());
    ExecutionInvariants.assertNoIntegrityViolationLogged(output.getAll());
  }

  // ==================== GRACEFUL DRAIN ====================

  /**
   * Four heads are in flight, held by the receiver; behind each, a second delivery of the same
   * endpoint becomes claimable only when its head finishes. The application closes on a helper
   * thread, and the test releases the heads only once the dispatcher has stopped claiming, so the
   * queued deliveries become claimable strictly after the drain began, however slowly the test
   * thread runs. The drain must finish the heads and claim nothing more.
   *
   * <p>The scenario closes the application, so it starts one of its own with the same flavour (its
   * own database and virtual host, the R0.2 seams and the thread recorder); the class's managed
   * context cannot be closed by a test, because the Spring Framework 7 context cache restarts a
   * cached context that is no longer running.
   */
  @Test
  void givenInFlightAttempts_whenContextCloses_thenDrainedWithoutNewClaimsWithinPhaseTimeout(
      CapturedOutput output) throws InterruptedException {
    // Given
    IsolatedDatabase database = SharedContainers.newDatabase("r35drain");
    ConfigurableApplicationContext application = startDrainApplication(database);
    JdbcTemplate drainDatabase =
        new JdbcTemplate(
            new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password()));
    CountDownLatch release = new CountDownLatch(1);
    try {
      Duration phaseTimeout =
          application
              .getEnvironment()
              .getRequiredProperty("spring.lifecycle.timeout-per-shutdown-phase", Duration.class);
      ThreadRecordingTransport drainTransport = application.getBean(ThreadRecordingTransport.class);
      DeliveryDispatcher dispatcher = application.getBean(DeliveryDispatcher.class);
      ExecutionScenario drain =
          new ExecutionScenario(
              application.getBean(JdbcTemplate.class),
              application.getBean(EndpointService.class),
              application.getBean(FanoutStore.class),
              receiver);
      UUID tenant = drain.project("s8");
      List<UUID> endpoints =
          IntStream.rangeClosed(1, WORKERS)
              .mapToObj(index ->
                  drain.endpoint(
                      tenant, "/s8/slow-" + index, ScriptedResponse.status(200).heldUntil(release)))
              .toList();
      List<UUID> heads;
      List<UUID> queued;
      Instant stopRequestedAt;
      Duration closeTook;
      try (InvariantSampler sampler =
          InvariantSampler.start(drainDatabase, Map.of(DRAIN_INSTANCE_ID, WORKERS))) {
        heads = drain.fanOut(tenant, endpoints);
        queued = drain.fanOut(tenant, endpoints);
        Poll.until(
            STATE_BOUND,
            PROBE_INTERVAL,
            "four attempts in flight",
            () ->
                count(
                        drainDatabase,
                        "SELECT count(*) FROM delivery_attempts WHERE project_id=?"
                            + " AND outcome='STARTED'",
                        tenant)
                    == WORKERS);

        // When: the application closes on a helper thread; the heads are answered only after the
        // dispatcher has stopped claiming
        stopRequestedAt = databaseNow(drainDatabase);
        long closingAt = System.nanoTime();
        AtomicReference<RuntimeException> closeFailure = new AtomicReference<>();
        Thread closer =
            Thread.ofPlatform()
                .name("drain-close")
                .start(() -> {
                  try {
                    application.close();
                  } catch (RuntimeException failure) {
                    closeFailure.set(failure);
                  }
                });
        try {
          Poll.until(
              phaseTimeout,
              PROBE_INTERVAL,
              "dispatcher stopped claiming",
              () -> !dispatcher.isRunning());
        } finally {
          release.countDown();
        }
        assertThat(closer.join(phaseTimeout.plus(CLOSE_JOIN_MARGIN)))
            .as("application.close() returned")
            .isTrue();
        closeTook = Duration.ofNanos(System.nanoTime() - closingAt);
        assertThat(closeFailure).hasNullValue();
        log.info(
            "R3.5 S8 summary: closeTookMs={} phaseTimeoutMs={} {}",
            closeTook.toMillis(),
            phaseTimeout.toMillis(),
            sampler.summary());
      }

      // Then: closed within the phase timeout after the in-flight heads finished
      assertThat(closeTook).isLessThan(phaseTimeout);
      assertThat(statusCount(drainDatabase, tenant, heads, "DELIVERED")).isEqualTo(WORKERS);
      assertThat(
              count(
                  drainDatabase,
                  "SELECT count(*) FROM delivery_attempts WHERE project_id=? AND outcome='SUCCEEDED'",
                  tenant))
          .isEqualTo(WORKERS);
      assertThat(
              count(
                  drainDatabase,
                  "SELECT count(*) FROM delivery_attempts WHERE project_id=? AND started_at >= ?",
                  tenant,
                  OffsetDateTime.ofInstant(stopRequestedAt, ZoneOffset.UTC)))
          .as("attempts started after the stop was requested")
          .isZero();
      // Then: nothing left in flight, and the work that became claimable during the drain untouched
      assertThat(
              count(
                  drainDatabase,
                  "SELECT count(*) FROM deliveries WHERE status='IN_PROGRESS' AND lease_owner=?",
                  DRAIN_INSTANCE_ID))
          .isZero();
      assertThat(statusCount(drainDatabase, tenant, queued, "PENDING")).isEqualTo(WORKERS);
      assertThat(
              count(
                  drainDatabase,
                  """
                  SELECT count(*) FROM deliveries
                  WHERE project_id=? AND id = ANY(?::uuid[]) AND attempt_count=0
                    AND lease_owner IS NULL AND updated_at < ?
                  """,
                  tenant,
                  uuids(queued),
                  OffsetDateTime.ofInstant(stopRequestedAt, ZoneOffset.UTC)))
          .as("queued deliveries never touched after the stop was requested")
          .isEqualTo(WORKERS);
      List<RecordedRequest> drainRequests =
          receiver.requests().stream()
              .filter(request -> request.requestTarget().startsWith("/s8/"))
              .toList();
      assertThat(drainRequests).hasSize(WORKERS);
      ExecutionInvariants.assertDuplicatesMatchUnknownAttempts(drainRequests, drainDatabase);
      ExecutionInvariants.assertSendsOnWorkerThreads(drainTransport.threadNames());
      ExecutionInvariants.assertNoIntegrityViolationLogged(output.getAll());
    } finally {
      release.countDown();
      application.close();
    }
  }

  // ==================== HELPERS ====================

  private String outboxStatus(UUID projectId, UUID eventId) {
    List<String> statuses =
        independent.queryForList(
            "SELECT status FROM outbox_messages WHERE project_id=? AND aggregate_id=?",
            String.class,
            projectId,
            eventId);
    return statuses.isEmpty() ? null : statuses.getFirst();
  }

  private static int statusCount(
      JdbcTemplate database, UUID tenant, List<UUID> deliveries, String status) {
    return count(
        database,
        "SELECT count(*) FROM deliveries WHERE project_id=? AND id = ANY(?::uuid[]) AND status=?",
        tenant,
        uuids(deliveries),
        status);
  }

  private static SqlArrayValue uuids(List<UUID> ids) {
    return new SqlArrayValue("uuid", ids.toArray());
  }

  private static int count(JdbcTemplate database, String sql, Object... arguments) {
    Integer value = database.queryForObject(sql, Integer.class, arguments);
    return value == null ? 0 : value;
  }

  private static Instant databaseNow(JdbcTemplate database) {
    return database.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
  }

  /**
   * A dispatcher-enabled application with this class's flavour (outbox, fan-out and dispatcher on,
   * four workers, the thread recorder) on its own database and virtual host.
   */
  private static ConfigurableApplicationContext startDrainApplication(IsolatedDatabase database) {
    String virtualHost = SharedContainers.newVhost("r35drain");
    RabbitMQContainer broker = SharedContainers.rabbitmq();
    String bundle =
        "--spring.ssl.bundle.jks." + AbstractHookRelayIntegrationTest.WEBHOOK_TEST_SSL_BUNDLE;
    String[] arguments = {
      "--spring.profiles.active=test",
      "--spring.datasource.url=" + database.jdbcUrl(),
      "--spring.datasource.username=" + database.username(),
      "--spring.datasource.password=" + database.password(),
      "--spring.rabbitmq.host=" + broker.getHost(),
      "--spring.rabbitmq.port=" + broker.getAmqpPort(),
      "--spring.rabbitmq.username=" + broker.getAdminUsername(),
      "--spring.rabbitmq.password=" + broker.getAdminPassword(),
      "--spring.rabbitmq.virtual-host=" + virtualHost,
      bundle + ".truststore.location=" + TestCertificates.truststorePath().toUri(),
      bundle + ".truststore.password=" + TestCertificates.truststorePassword(),
      bundle + ".truststore.type=PKCS12",
      "--hookrelay.delivery.transport.ssl-bundle="
          + AbstractHookRelayIntegrationTest.WEBHOOK_TEST_SSL_BUNDLE,
      "--hookrelay.outbox.enabled=true",
      "--hookrelay.outbox.scheduling-enabled=true",
      "--hookrelay.outbox.poll-interval=200",
      "--hookrelay.fanout.enabled=true",
      "--hookrelay.fanout.rollout-reviewed=true",
      "--hookrelay.fanout.accept-events-from=2000-01-01T00:00:00Z",
      "--hookrelay.delivery.dispatcher.enabled=true",
      "--hookrelay.delivery.dispatcher.instance-id=" + DRAIN_INSTANCE_ID,
      "--hookrelay.delivery.dispatcher.max-concurrent-claims=" + WORKERS,
      "--hookrelay.delivery.dispatcher.polling-interval=100ms",
      "--hookrelay.delivery.dispatcher.recovery-interval=1s"
    };
    return new SpringApplicationBuilder(
            HookRelayApplication.class,
            HookRelayTestConfiguration.class,
            ThreadRecordingConfiguration.class)
        .web(WebApplicationType.NONE)
        .run(arguments);
  }

  /**
   * Imported by this class only. Deliberately not a {@code @TestConfiguration}: contexts built with
   * {@code SpringApplicationBuilder} in other tests scan {@code com.hookrelay} without Spring
   * Boot's test exclusion filter and would pick the decorator up.
   */
  static class ThreadRecordingConfiguration {

    /** Primary, so the delivery worker sends through the recorder. */
    @Bean
    @Primary
    ThreadRecordingTransport threadRecordingTransport(SsrfSafeWebhookTransport transport) {
      return new ThreadRecordingTransport(transport);
    }
  }
}
