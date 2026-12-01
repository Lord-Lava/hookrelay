package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.delivery.transport.SsrfSafeWebhookTransport;
import com.hookrelay.delivery.transport.TransportException;
import com.hookrelay.delivery.transport.TransportResult;
import com.hookrelay.delivery.transport.WebhookTransport;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.spring.AbstractDispatcherEnabledIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Executed proof that one slow tenant cannot stall other tenants or housekeeping (audit H-03).
 *
 * <p>The dispatcher-enabled context runs unmodified against shared PostgreSQL and the loopback TLS
 * receiver; the receiver's per-path scripts make some endpoints slow. The only addition is a {@link
 * ThreadRecordingTransport} that wraps the production {@link SsrfSafeWebhookTransport} and records
 * the name of the thread that called {@code send}, so the thread assertions are made on the client
 * side (criterion H2): the receiver's handler threads say nothing about where HTTP was executed.
 * {@link InFlightSampler} polls PostgreSQL for the number of {@code IN_PROGRESS} rows leased by
 * this instance (criterion H3). All waiting is bounded polling.
 */
@Tag(Tags.E2E)
@Import(DeliveryExecutionIsolationIntegrationTest.ThreadRecordingConfiguration.class)
class DeliveryExecutionIsolationIntegrationTest extends AbstractDispatcherEnabledIntegrationTest {

  private static final Logger log =
      LoggerFactory.getLogger(DeliveryExecutionIsolationIntegrationTest.class);

  private static final String INSTANCE_ID = "isolation-node-1";
  private static final int MAX_CONCURRENT_CLAIMS = 16;
  private static final int MAX_CONCURRENT_PER_PROJECT = 4;
  private static final Duration RECOVERY_INTERVAL = Duration.ofSeconds(1);
  private static final Duration OTHER_TENANT_BOUND = Duration.ofSeconds(2);
  private static final Duration POLL_INTERVAL = Duration.ofMillis(20);
  private static final String WORKER_THREAD_PREFIX = "delivery-worker-";

  /**
   * One retry step of two minutes, so a recovered lease stays {@code RETRY_SCHEDULED} for at least
   * a minute (equal jitter) and the recovery assertion cannot miss it however late it polls; the
   * default first step (5 to 15 s) let the dispatcher claim and deliver it again first.
   */
  private static final String RETRY_SCHEDULE = "2m";

  @DynamicPropertySource
  static void isolationFlavour(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.delivery.dispatcher.instance-id", () -> INSTANCE_ID);
    registry.add("hookrelay.delivery.retry.schedule", () -> RETRY_SCHEDULE);
  }

  @Autowired private JdbcTemplate jdbc;
  @Autowired private EndpointService endpointService;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private DeliveryStore deliveryStore;
  @Autowired private TransactionTemplate transactions;
  @Autowired private ThreadRecordingTransport recordingTransport;

  private DispatcherScenario scenario;
  private final List<UUID> abandoned = new ArrayList<>();
  private final List<UUID> abandonedProjects = new ArrayList<>();

  @BeforeEach
  void newScenario() {
    recordingTransport.clear();
    scenario = new DispatcherScenario(jdbc, endpointService, fanoutStore, transactions, receiver);
  }

  @AfterEach
  void finishScenario() {
    // Let in-flight and queued work finish so the next scenario starts with idle workers.
    scenario.answerEverythingImmediately();
    for (int index = 0; index < abandoned.size(); index++) {
      deliveryStore.cancel(abandonedProjects.get(index), abandoned.get(index), "TEST_CLEANUP");
    }
    Poll.until(
        Duration.ofSeconds(30),
        "scenario deliveries to become terminal",
        () -> scenario.unfinishedDeliveries() == 0);
  }

  // ==================== TENANT ISOLATION TESTS ====================

  @Test
  void
      givenSlowTenantOccupyingWorkers_whenOtherTenantDue_thenOtherTenantDeliveredWithinTwoSeconds() {
    // Given: a lease abandoned 30 s ago by a crashed node (tenant C)
    UUID tenantC = scenario.project("isolation-c");
    UUID recoveryEndpoint =
        scenario.endpoint(tenantC, "/isolation/recover-c", ScriptedResponse.status(200));
    Instant abandonedAt = scenario.databaseNow();
    UUID abandonedLease = scenario.abandonedLease(tenantC, recoveryEndpoint, "crashed-node");
    abandoned.add(abandonedLease);
    abandonedProjects.add(tenantC);
    // Given: tenant A with eight endpoints whose receiver answers after 4 s
    UUID tenantA = scenario.project("isolation-a");
    List<UUID> slowEndpoints =
        IntStream.rangeClosed(1, 8)
            .mapToObj(index ->
                scenario.endpoint(
                    tenantA,
                    "/isolation/slow-a-" + index,
                    ScriptedResponse.status(200).withHeaderDelay(Duration.ofSeconds(4))))
            .toList();
    // Given: tenant B with one endpoint that answers at once
    UUID tenantB = scenario.project("isolation-b");
    UUID fastEndpoint = scenario.endpoint(tenantB, "/isolation/fast-b", ScriptedResponse.ok());

    try (InFlightSampler sampler = InFlightSampler.start(jdbc, INSTANCE_ID)) {
      scenario.fanOut(tenantA, slowEndpoints);
      Poll.until(
          Duration.ofSeconds(5),
          POLL_INTERVAL,
          "tenant A attempts in flight",
          () -> scenario.startedAttempts(tenantA) >= 1);

      // When: tenant B's delivery becomes due while tenant A's attempts hang
      long dueAt = System.nanoTime();
      UUID otherTenantDelivery = scenario.fanOut(tenantB, List.of(fastEndpoint)).getFirst();

      // Then: B is delivered within 2 s while A still occupies exactly its four slots
      Poll.untilEquals(
          OTHER_TENANT_BOUND,
          POLL_INTERVAL,
          "tenant B delivery reaching DELIVERED",
          "DELIVERED",
          () -> scenario.status(tenantB, otherTenantDelivery));
      Duration deliveredAfter = Duration.ofNanos(System.nanoTime() - dueAt);
      int tenantAInFlight = scenario.startedAttempts(tenantA);
      int tenantADelivered = scenario.deliveriesWithStatus(tenantA, "DELIVERED");
      log.info(
          "tenant B delivered after {} ms; tenant A in flight={} delivered={}",
          deliveredAfter.toMillis(),
          tenantAInFlight,
          tenantADelivered);
      assertThat(deliveredAfter).isLessThanOrEqualTo(OTHER_TENANT_BOUND);
      assertThat(tenantAInFlight)
          .as("tenant A attempts still in flight when tenant B was delivered")
          .isEqualTo(MAX_CONCURRENT_PER_PROJECT);
      assertThat(tenantADelivered).isZero();

      // Then: lease recovery kept ticking: the abandoned lease was recovered within two ticks
      Poll.untilEquals(
          Duration.ofSeconds(5),
          POLL_INTERVAL,
          "abandoned lease recovered",
          "RETRY_SCHEDULED",
          () -> scenario.status(tenantC, abandonedLease));
      assertThat(scenario.lastErrorCode(tenantC, abandonedLease)).isEqualTo("LEASE_EXPIRED");
      assertThat(scenario.nextAttemptAt(tenantC, abandonedLease))
          .as("the recovered lease waits for its retry step, so the poll above cannot miss it")
          .isAfter(scenario.databaseNow().plusSeconds(30));
      Duration recoveredAfter =
          Duration.between(abandonedAt, scenario.updatedAt(tenantC, abandonedLease));
      log.info("abandoned lease recovered {} ms after it was seeded", recoveredAfter.toMillis());
      assertThat(recoveredAfter)
          .isLessThanOrEqualTo(RECOVERY_INTERVAL.multipliedBy(2).plusMillis(500));

      // Then: bounded in-flight attempts for this instance (H3)
      log.info(
          "max IN_PROGRESS for {}: {} over {} samples",
          INSTANCE_ID,
          sampler.maximum(),
          sampler.samples());
      assertThat(sampler.maximum()).isLessThanOrEqualTo(MAX_CONCURRENT_CLAIMS);
    }

    // Then: every send ran on a delivery worker thread, none on a scheduler thread (H2)
    assertSendsRanOnWorkerThreads();
  }

  @Test
  void
      givenMoreDueDeliveriesThanWorkers_whenDispatching_thenInFlightNeverExceedsMaxConcurrentClaims() {
    // Given: five tenants with four endpoints each (twenty deliveries) answering after 2 s
    List<UUID> tenants = new ArrayList<>();
    List<List<UUID>> endpoints = new ArrayList<>();
    for (int tenant = 1; tenant <= 5; tenant++) {
      UUID projectId = scenario.project("saturation-" + tenant);
      int tenantNumber = tenant;
      tenants.add(projectId);
      endpoints.add(
          IntStream.rangeClosed(1, 4)
              .mapToObj(index ->
                  scenario.endpoint(
                      projectId,
                      "/saturation/t" + tenantNumber + "-" + index,
                      ScriptedResponse.status(200).withHeaderDelay(Duration.ofSeconds(2))))
              .toList());
    }

    try (InFlightSampler sampler = InFlightSampler.start(jdbc, INSTANCE_ID)) {
      // When
      for (int tenant = 0; tenant < tenants.size(); tenant++) {
        scenario.fanOut(tenants.get(tenant), endpoints.get(tenant));
      }

      // Then: the worker pool fills up, never beyond its size; the rest waits in PostgreSQL
      Poll.until(
          Duration.ofSeconds(10),
          POLL_INTERVAL,
          "all twenty deliveries DELIVERED",
          () ->
              tenants.stream()
                      .mapToInt(projectId -> scenario.deliveriesWithStatus(projectId, "DELIVERED"))
                      .sum()
                  == 20);
      log.info(
          "max IN_PROGRESS for {}: {} over {} samples",
          INSTANCE_ID,
          sampler.maximum(),
          sampler.samples());
      assertThat(sampler.maximum()).isEqualTo(MAX_CONCURRENT_CLAIMS);
    }
    for (UUID projectId : tenants) {
      assertThat(
              jdbc.queryForObject(
                  """
                  SELECT count(*) FROM deliveries
                  WHERE project_id=? AND attempt_count=1 AND last_error_code IS NULL
                  """,
                  Integer.class,
                  projectId))
          .as("each delivery succeeded on its first attempt without a released claim")
          .isEqualTo(4);
    }
    assertSendsRanOnWorkerThreads();
  }

  // ==================== HELPERS ====================

  private void assertSendsRanOnWorkerThreads() {
    List<String> threadNames = recordingTransport.threadNames();
    log.info("client-side send threads: {}", threadNames);
    assertThat(threadNames)
        .isNotEmpty()
        .allSatisfy(name ->
            assertThat(name).startsWith(WORKER_THREAD_PREFIX).doesNotStartWith("hookrelay-sched-"));
  }

  /** Records the calling thread of every send, then delegates to the production transport. */
  static final class ThreadRecordingTransport implements WebhookTransport {

    private final WebhookTransport delegate;
    private final List<String> threadNames = new CopyOnWriteArrayList<>();

    ThreadRecordingTransport(WebhookTransport delegate) {
      this.delegate = delegate;
    }

    @Override
    public TransportResult send(String url, byte[] body) throws TransportException {
      threadNames.add(Thread.currentThread().getName());
      return delegate.send(url, body);
    }

    @Override
    public TransportResult send(String url, byte[] body, Map<String, String> headers)
        throws TransportException {
      threadNames.add(Thread.currentThread().getName());
      return delegate.send(url, body, headers);
    }

    List<String> threadNames() {
      return List.copyOf(threadNames);
    }

    void clear() {
      threadNames.clear();
    }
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
