package com.hookrelay.endpoint.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.mock;

import com.hookrelay.config.LockNotAvailableExceptionTranslator;
import com.hookrelay.delivery.application.DeliveryDispatcher;
import com.hookrelay.delivery.application.DeliveryDispatcherProperties;
import com.hookrelay.delivery.application.DeliveryPolicyProvider;
import com.hookrelay.delivery.application.DeliveryStoreEndpointDeliveryHooks;
import com.hookrelay.delivery.application.DeliveryWorker;
import com.hookrelay.delivery.application.DispatchControlService;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryAttempt;
import com.hookrelay.delivery.domain.DeliveryCycle;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.repository.WebhookEndpointRepository;
import com.hookrelay.security.SigningSecretService;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Endpoint deletion through the Spring {@link EndpointService} bean on real PostgreSQL (remediation
 * step R4.4, ADR-019): queued deliveries are cancelled with {@code ENDPOINT_DELETED} in bounded
 * batches, an attempt in flight records its real outcome, and the deleted-endpoint sweep cancels
 * what the request did not reach. The lock order is proven by {@code
 * EndpointDeletionLockOrderIntegrationTest}.
 */
class EndpointDeletionIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String URL = "https://8.8.4.50/deletion";
  private static final String OTHER_URL = "https://8.8.4.51/deletion-other";
  private static final Duration LEASE = Duration.ofSeconds(60);
  private static final String WORKER = "deletion-worker";
  private static final byte[] BODY = "{\"data\":{}}".getBytes(StandardCharsets.UTF_8);
  private static final String LOCK_NOT_AVAILABLE = "55P03";

  @Autowired private JdbcTemplate jdbc;
  @Autowired private EndpointService endpointService;
  @Autowired private DeliveryStore deliveryStore;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private DeliveryPolicyProvider policies;
  @Autowired private EndpointDeliveryHooks deliveryHooks;
  @Autowired private WebhookEndpointRepository endpointRepository;
  @Autowired private SigningSecretService signingSecrets;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private TransactionTemplate transactions;
  @Autowired private DataSource dataSource;

  @AfterEach
  void removeTenants() {
    // Fleet-wide statements (the sweep) must not see the previous test's rows.
    jdbc.execute("TRUNCATE organizations CASCADE");
  }

  // ==================== QUEUED CANCELLATION TESTS ====================

  @Test
  void
      givenQueuedDeliveries_whenDeleteEndpoint_thenPendingAndRetryScheduledCancelledWithEndpointDeletedAndCyclesClosed() {
    // Given: a PENDING and a RETRY_SCHEDULED delivery of the endpoint; a queued delivery of another
    // endpoint of the same project and one of another project's endpoint at the same URL
    UUID project = seedProject();
    UUID otherProject = seedProject();
    UUID endpoint = createEndpoint(project, URL);
    UUID sibling = createEndpoint(project, OTHER_URL);
    UUID foreign = createEndpoint(otherProject, URL);
    UUID pending = fanOut(project, endpoint);
    UUID retryScheduled =
        finish(
            project,
            fanOut(project, endpoint),
            AttemptOutcome.RETRYABLE_FAILURE,
            503,
            "HTTP_5XX",
            Instant.now().plus(Duration.ofMinutes(10)));
    UUID siblingQueued = fanOut(project, sibling);
    UUID foreignQueued = fanOut(otherProject, foreign);
    Map<String, Object> siblingBefore = deliveryRow(project, siblingQueued);
    Map<String, Object> foreignBefore = deliveryRow(otherProject, foreignQueued);
    assertThat(dueIds()).contains(pending, siblingQueued, foreignQueued);

    // When
    endpointService.deleteEndpoint(endpoint, project);

    // Then: both queued rows are cancelled with ENDPOINT_DELETED, their cycles closed CANCELLED
    for (UUID id : List.of(pending, retryScheduled)) {
      Delivery cancelled = deliveryStore.find(project, id).orElseThrow();
      assertThat(cancelled.status()).as("status of %s", id).isEqualTo(DeliveryStatus.CANCELLED);
      assertThat(cancelled.lastErrorCode()).isEqualTo("ENDPOINT_DELETED");
      assertThat(cancelled.terminalAt()).isNotNull();
      assertThat(cancelled.nextAttemptAt()).isNull();
      assertThat(cancelled.leaseToken()).isNull();
      DeliveryCycle cycle = currentCycle(project, id);
      assertThat(cycle.terminalStatus()).isEqualTo(DeliveryStatus.CANCELLED);
      assertThat(cycle.terminalAt()).isEqualTo(cancelled.terminalAt());
    }
    // the RETRY_SCHEDULED row's earlier attempt keeps its result
    assertThat(deliveryStore.attempts(project, retryScheduled, 10, 0))
        .singleElement()
        .satisfies(attempt -> {
          assertThat(attempt.outcome()).isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
          assertThat(attempt.httpStatus()).isEqualTo(503);
        });
    assertThat(dueIds()).doesNotContain(pending, retryScheduled).contains(siblingQueued);
    assertThat(
            jdbc.queryForObject(
                "SELECT deleted_at IS NOT NULL FROM endpoints WHERE project_id=? AND id=?",
                Boolean.class,
                project,
                endpoint))
        .isTrue();
    // the sibling endpoint's and the other tenant's rows are untouched
    assertThat(deliveryRow(project, siblingQueued)).isEqualTo(siblingBefore);
    assertThat(deliveryRow(otherProject, foreignQueued)).isEqualTo(foreignBefore);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"other project's id", "already deleted"})
  void givenEndpointNotDeletableInProject_whenDeleteEndpoint_thenNotFoundAndNothingCancelled(
      String scenario) {
    // Given: project A's endpoint with a queued delivery; B knows A's endpoint id, or A's endpoint
    // was already deleted and a queued row was left behind (a fan-out that raced the deletion)
    UUID project = seedProject();
    UUID intruder = seedProject();
    UUID endpoint = createEndpoint(project, URL);
    UUID queued;
    UUID caller;
    if (scenario.equals("already deleted")) {
      endpointService.deleteEndpoint(endpoint, project);
      queued = insertQueuedAfterDeletion(project, endpoint);
      caller = project;
    } else {
      queued = fanOut(project, endpoint);
      caller = intruder;
    }
    Map<String, Object> before = deliveryRow(project, queued);
    Map<String, Object> endpointBefore = endpointRow(project, endpoint);

    // When / Then
    assertThatThrownBy(() -> endpointService.deleteEndpoint(endpoint, caller))
        .isInstanceOf(EndpointNotFoundException.class);
    assertThat(deliveryRow(project, queued)).isEqualTo(before);
    assertThat(endpointRow(project, endpoint)).isEqualTo(endpointBefore);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM endpoint_dispatch_controls WHERE project_id=?",
                Integer.class,
                intruder))
        .isZero();
  }

  // ==================== IN-FLIGHT ATTEMPT TESTS ====================

  @Test
  void
      givenEndpointDeletedWhileAttemptInFlight_whenFinishAttemptRetryable_thenDeliveryCancelledAndRealOutcomeRecorded() {
    // Given: a claimed delivery whose attempt has started
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, URL);
    UUID id = fanOut(project, endpoint);
    Delivery claimed = deliveryStore.claim(project, id, WORKER, LEASE).orElseThrow();
    DeliveryAttempt attempt =
        deliveryStore
            .startAttempt(project, id, claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();

    // When: the endpoint is deleted (without waiting for the worker), then the receiver's 503 is
    // recorded
    assertTimeoutPreemptively(
        Duration.ofSeconds(2), () -> endpointService.deleteEndpoint(endpoint, project));
    boolean finished =
        deliveryStore.finishAttempt(
            project,
            id,
            claimed.leaseToken(),
            attempt.id(),
            AttemptOutcome.RETRYABLE_FAILURE,
            503,
            42,
            "HTTP_5XX",
            Instant.now().plus(Duration.ofMinutes(1)));

    // Then: the attempt keeps the real outcome; the delivery is cancelled, not rescheduled
    assertThat(finished).isTrue();
    assertThat(deliveryStore.attempts(project, id, 10, 0))
        .singleElement()
        .satisfies(recorded -> {
          assertThat(recorded.outcome()).isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
          assertThat(recorded.httpStatus()).isEqualTo(503);
          assertThat(recorded.errorCode()).isEqualTo("HTTP_5XX");
          assertThat(recorded.durationMs()).isEqualTo(42L);
          assertThat(recorded.completedAt()).isNotNull();
        });
    Delivery cancelled = deliveryStore.find(project, id).orElseThrow();
    assertThat(cancelled.status()).isEqualTo(DeliveryStatus.CANCELLED);
    assertThat(cancelled.lastErrorCode()).isEqualTo("ENDPOINT_DELETED");
    assertThat(cancelled.nextAttemptAt()).isNull();
    assertThat(cancelled.leaseToken()).isNull();
    assertThat(currentCycle(project, id).terminalStatus()).isEqualTo(DeliveryStatus.CANCELLED);
  }

  @Test
  void givenEndpointDeletedWhileAttemptInFlight_whenFinishAttemptSucceeds_thenDelivered() {
    // Given: a claimed delivery whose attempt has started; the endpoint is then deleted
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, URL);
    UUID id = fanOut(project, endpoint);
    Delivery claimed = deliveryStore.claim(project, id, WORKER, LEASE).orElseThrow();
    DeliveryAttempt attempt =
        deliveryStore
            .startAttempt(project, id, claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    endpointService.deleteEndpoint(endpoint, project);

    // When: the receiver answered 200 before the deletion could stop it
    boolean finished =
        deliveryStore.finishAttempt(
            project,
            id,
            claimed.leaseToken(),
            attempt.id(),
            AttemptOutcome.SUCCEEDED,
            200,
            17,
            null,
            null);

    // Then: a delivered webhook is recorded as delivered, and the sweep leaves it alone
    assertThat(finished).isTrue();
    Delivery delivered = deliveryStore.find(project, id).orElseThrow();
    assertThat(delivered.status()).isEqualTo(DeliveryStatus.DELIVERED);
    assertThat(delivered.lastErrorCode()).isNull();
    assertThat(currentCycle(project, id).terminalStatus()).isEqualTo(DeliveryStatus.DELIVERED);
    assertThat(deliveryStore.attempts(project, id, 10, 0))
        .singleElement()
        .satisfies(recorded -> {
          assertThat(recorded.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
          assertThat(recorded.httpStatus()).isEqualTo(200);
        });
    Map<String, Object> afterFinish = deliveryRow(project, id);
    assertThat(deliveryStore.cancelQueuedDeliveriesOfDeletedEndpoints(500)).isZero();
    assertThat(deliveryRow(project, id)).isEqualTo(afterFinish);
  }

  @Test
  void givenInProgressDelivery_whenEndpointDeleted_thenAttemptOutcomeIsNotAborted() {
    // Given: a claimed IN_PROGRESS delivery with a STARTED attempt
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, URL);
    UUID id = fanOut(project, endpoint);
    Delivery claimed = deliveryStore.claim(project, id, WORKER, LEASE).orElseThrow();
    DeliveryAttempt attempt =
        deliveryStore
            .startAttempt(project, id, claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    Map<String, Object> deliveryBefore = deliveryRow(project, id);
    Map<String, Object> attemptBefore = attemptRow(project, attempt.id());

    // When
    assertTimeoutPreemptively(
        Duration.ofSeconds(2), () -> endpointService.deleteEndpoint(endpoint, project));

    // Then: the attempt is still STARTED (never ABORTED) and the delivery is still IN_PROGRESS
    // with its lease intact: nothing about the in-flight work was written
    assertThat(attemptRow(project, attempt.id())).isEqualTo(attemptBefore);
    assertThat(attemptBefore.get("outcome")).isEqualTo("STARTED");
    assertThat(deliveryRow(project, id)).isEqualTo(deliveryBefore);
    Delivery inFlight = deliveryStore.find(project, id).orElseThrow();
    assertThat(inFlight.status()).isEqualTo(DeliveryStatus.IN_PROGRESS);
    assertThat(inFlight.leaseToken()).isEqualTo(claimed.leaseToken());
    assertThat(inFlight.leaseExpiresAt()).isEqualTo(claimed.leaseExpiresAt());

    // Then: the worker that owns the live lease can still record its result
    assertThat(
            deliveryStore.finishAttempt(
                project,
                id,
                claimed.leaseToken(),
                attempt.id(),
                AttemptOutcome.PERMANENT_FAILURE,
                410,
                9,
                "HTTP_4XX",
                null))
        .isTrue();
    assertThat(attemptRow(project, attempt.id()).get("outcome")).isEqualTo("PERMANENT_FAILURE");
    Delivery cancelled = deliveryStore.find(project, id).orElseThrow();
    assertThat(cancelled.status()).isEqualTo(DeliveryStatus.CANCELLED);
    assertThat(cancelled.lastErrorCode()).isEqualTo("ENDPOINT_DELETED");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"expired lease", "foreign token"})
  void givenStaleWorker_whenFinishAttemptAfterDeletion_thenFencingStillRejects(String staleness) {
    // Given: an attempt in flight whose endpoint is deleted; the worker's claim is then stale
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, URL);
    UUID id = fanOut(project, endpoint);
    Delivery claimed = deliveryStore.claim(project, id, WORKER, LEASE).orElseThrow();
    DeliveryAttempt attempt =
        deliveryStore
            .startAttempt(project, id, claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    endpointService.deleteEndpoint(endpoint, project);
    UUID token = claimed.leaseToken();
    if (staleness.equals("expired lease")) {
      jdbc.update(
          "UPDATE deliveries SET lease_expires_at=clock_timestamp()-interval '1 second' WHERE project_id=? AND id=?",
          project,
          id);
    } else {
      token = UUID.randomUUID();
    }
    Map<String, Object> deliveryBefore = deliveryRow(project, id);
    Map<String, Object> attemptBefore = attemptRow(project, attempt.id());

    // When
    boolean finished =
        deliveryStore.finishAttempt(
            project,
            id,
            token,
            attempt.id(),
            AttemptOutcome.RETRYABLE_FAILURE,
            503,
            5,
            "HTTP_5XX",
            Instant.now().plus(Duration.ofMinutes(1)));

    // Then: the stale result is refused and nothing changed (guarantee G7)
    assertThat(finished).isFalse();
    assertThat(deliveryRow(project, id)).isEqualTo(deliveryBefore);
    assertThat(attemptRow(project, attempt.id())).isEqualTo(attemptBefore);
  }

  // ==================== BOUNDED REQUEST AND SWEEP TESTS ====================

  @Test
  void
      givenTwelveHundredFiftyQueuedDeliveries_whenDeleteWithMaxTwoBatches_thenOneThousandCancelledInRequestAndSweepCancelsTheRest() {
    // Given: 1,250 queued deliveries; a service whose deletion runs at most two statements
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, URL);
    seedQueued(project, endpoint, 1250);
    EndpointService twoBatchService =
        new EndpointService(
            endpointRepository,
            signingSecrets,
            jdbc,
            objectMapper,
            url -> {},
            transactions,
            new DeliveryStoreEndpointDeliveryHooks(deliveryStore, 2),
            new NoOpEndpointMutationListener());

    // When
    twoBatchService.deleteEndpoint(endpoint, project);

    // Then: the request cancelled 1,000 rows, in two statements of 500 (command ids) of the
    // deletion's own transaction (the endpoint row's xmin); 250 are still queued
    String deletion =
        jdbc.queryForObject(
            "SELECT xmin::text FROM endpoints WHERE project_id=? AND id=?",
            String.class,
            project,
            endpoint);
    assertThat(
            jdbc.queryForList(
                """
                SELECT count(*) FROM deliveries
                WHERE project_id=? AND status='CANCELLED' AND xmin::text=?
                GROUP BY cmin::text ORDER BY 1
                """,
                Integer.class,
                project,
                deletion))
        .as("rows per cancellation statement of the request")
        .containsExactly(500, 500);
    assertThat(countByStatus(project, "PENDING") + countByStatus(project, "RETRY_SCHEDULED"))
        .isEqualTo(250);

    // When: one lease-recovery tick reconciles endpoint changes
    try (ThreadPoolExecutor workers = singleWorkerPool()) {
      DeliveryDispatcher dispatcher = housekeepingDispatcher(workers);
      dispatcher.start();
      dispatcher.reconcileEndpointChanges();
    }

    // Then: the sweep cancelled the rest; every cycle is closed
    assertThat(countByStatus(project, "CANCELLED")).isEqualTo(1250);
    assertThat(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM deliveries d JOIN delivery_cycles c
                  ON c.project_id = d.project_id AND c.delivery_id = d.id
                 AND c.cycle_number = d.cycle_number
                WHERE d.project_id=? AND d.last_error_code='ENDPOINT_DELETED'
                  AND c.terminal_status='CANCELLED' AND c.terminal_at = d.terminal_at
                """,
                Integer.class,
                project))
        .isEqualTo(1250);
  }

  @Test
  void
      givenPendingDeliveryInsertedAfterEndpointSoftDelete_whenSweepRuns_thenCancelledWithEndpointDeleted() {
    // Given: the endpoint is deleted, then a fan-out whose recipient snapshot predates the deletion
    // commits a PENDING row for it (audit L-21, simulated by SQL)
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, URL);
    endpointService.deleteEndpoint(endpoint, project);
    UUID raced = insertQueuedAfterDeletion(project, endpoint);
    assertThat(deliveryStore.find(project, raced).orElseThrow().status())
        .isEqualTo(DeliveryStatus.PENDING);

    // When
    int cancelled = deliveryStore.cancelQueuedDeliveriesOfDeletedEndpoints(500);

    // Then
    assertThat(cancelled).isEqualTo(1);
    Delivery swept = deliveryStore.find(project, raced).orElseThrow();
    assertThat(swept.status()).isEqualTo(DeliveryStatus.CANCELLED);
    assertThat(swept.lastErrorCode()).isEqualTo("ENDPOINT_DELETED");
    assertThat(swept.nextAttemptAt()).isNull();
    assertThat(swept.terminalAt()).isAfterOrEqualTo(swept.cycleStartedAt());
    DeliveryCycle cycle = currentCycle(project, raced);
    assertThat(cycle.terminalStatus()).isEqualTo(DeliveryStatus.CANCELLED);
    assertThat(cycle.terminalAt()).isEqualTo(swept.terminalAt());
    assertThat(deliveryStore.cancelQueuedDeliveriesOfDeletedEndpoints(500)).isZero();
  }

  @Test
  void givenDeletedEndpointOlderThanSevenDays_whenSweepRuns_thenRowLeftForHorizonSweep() {
    // Given: a queued row of an endpoint deleted eight days ago, outside the sweep's window
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, URL);
    endpointService.deleteEndpoint(endpoint, project);
    UUID leftOver = insertQueuedAfterDeletion(project, endpoint);
    jdbc.update(
        "UPDATE endpoints SET deleted_at = clock_timestamp() - interval '8 days' WHERE project_id=? AND id=?",
        project,
        endpoint);
    Map<String, Object> before = deliveryRow(project, leftOver);

    // When
    int cancelled = deliveryStore.cancelQueuedDeliveriesOfDeletedEndpoints(500);

    // Then: the sweep leaves it alone
    assertThat(cancelled).isZero();
    assertThat(deliveryRow(project, leftOver)).isEqualTo(before);

    // When: its cycle deadline passes and the R3.3 horizon sweep runs
    moveCycleDeadlineIntoThePast(project, leftOver);
    int expired = deliveryStore.expireHorizons(500).rows();

    // Then: it is dead-lettered with the same reason
    assertThat(expired).isEqualTo(1);
    Delivery dead = deliveryStore.find(project, leftOver).orElseThrow();
    assertThat(dead.status()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(dead.lastErrorCode()).isEqualTo("ENDPOINT_DELETED");
  }

  // ==================== ERROR MAPPING TESTS ====================

  @Test
  void
      givenLockTimeoutWaitingForControlRow_whenDeleteEndpoint_thenServiceUnavailableWithRetryAfter()
          throws SQLException {
    // Given: another session holds the endpoint's control row longer than the deletion's 5 s
    // lock_timeout; the application's JDBC translation is the lock-aware translator
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, URL);
    UUID queued = fanOut(project, endpoint);
    Map<String, Object> endpointBefore = endpointRow(project, endpoint);
    assertThat(jdbc.getExceptionTranslator())
        .isInstanceOf(LockNotAvailableExceptionTranslator.class);
    try (Connection holder = dataSource.getConnection()) {
      holder.setAutoCommit(false);
      lockRow(
          holder,
          "SELECT endpoint_id FROM endpoint_dispatch_controls WHERE project_id=? AND endpoint_id=? FOR UPDATE",
          project,
          endpoint);

      // When
      long started = System.nanoTime();
      Throwable failure =
          assertTimeoutPreemptively(
              Duration.ofSeconds(15),
              () -> {
                try {
                  endpointService.deleteEndpoint(endpoint, project);
                  return null;
                } catch (RuntimeException exception) {
                  return exception;
                }
              });
      Duration waited = Duration.ofNanos(System.nanoTime() - started);
      holder.rollback();

      // Then: a lock-acquisition failure after the 5 s bound, carrying PostgreSQL's
      // lock_not_available, which ApiExceptionHandler answers with 503 and Retry-After
      // (EndpointDeletionHttpIntegrationTest proves the response over HTTP)
      assertThat(failure).isInstanceOf(CannotAcquireLockException.class);
      assertThat(failure).cause().isInstanceOf(SQLException.class);
      assertThat(((SQLException) failure.getCause()).getSQLState()).isEqualTo(LOCK_NOT_AVAILABLE);
      assertThat(waited).isBetween(Duration.ofMillis(4500), Duration.ofSeconds(10));
    }
    // Then: the deletion rolled back entirely
    assertThat(endpointRow(project, endpoint)).isEqualTo(endpointBefore);
    assertThat(deliveryStore.find(project, queued).orElseThrow().status())
        .isEqualTo(DeliveryStatus.PENDING);
  }

  // ==================== TRANSACTION GUARD TESTS ====================

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {"lockDispatchControl", "retargetNonTerminalDeliveries", "cancelQueuedDeliveries"})
  void givenHooksCalledOutsideTransaction_whenInvoked_thenIllegalState(String hook) {
    // Given: a queued delivery of an endpoint that is then deleted without the hooks, so a
    // cancellation would have something to cancel
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, URL);
    UUID queued = fanOut(project, endpoint);
    jdbc.update(
        "UPDATE endpoints SET deleted_at = clock_timestamp() WHERE project_id=? AND id=?",
        project,
        endpoint);
    Map<String, Object> before = deliveryRow(project, queued);
    Runnable call =
        switch (hook) {
          case "lockDispatchControl" -> () -> deliveryHooks.lockDispatchControl(project, endpoint);
          case "retargetNonTerminalDeliveries" ->
              () -> deliveryHooks.retargetNonTerminalDeliveries(project, endpoint, OTHER_URL);
          default -> () -> deliveryHooks.cancelQueuedDeliveries(project, endpoint);
        };

    // When / Then (audit L-23): the Spring bean refuses to run in auto-commit
    assertThatThrownBy(call::run)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("transaction");
    assertThat(deliveryRow(project, queued)).isEqualTo(before);
  }

  // ==================== HELPERS ====================

  /** Seeds an organization and a project; returns the project id. */
  private UUID seedProject() {
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'deletion')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "deletion-" + project);
    return project;
  }

  private UUID createEndpoint(UUID project, String url) {
    return endpointService.createEndpoint(project, url, "deletion endpoint").endpoint().id();
  }

  /** Ingests a synthetic event and fans it out to {@code endpoint}; returns the delivery id. */
  private UUID fanOut(UUID project, UUID endpoint) {
    UUID event = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint) VALUES (?,?,'deletion.created','{}',?)",
        event,
        project,
        "a".repeat(64));
    fanoutStore.create(project, event, List.of(endpoint), BODY, policies.current());
    return jdbc.queryForObject(
        "SELECT id FROM deliveries WHERE project_id=? AND event_id=? AND endpoint_id=?",
        UUID.class,
        project,
        event,
        endpoint);
  }

  /**
   * Inserts a PENDING delivery and its cycle 0 for a deleted endpoint, as a fan-out whose recipient
   * snapshot predates the deletion commits it (audit L-21); returns the delivery id.
   */
  private UUID insertQueuedAfterDeletion(UUID project, UUID endpoint) {
    UUID event = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    transactions.executeWithoutResult(status -> {
      jdbc.update(
          "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint) VALUES (?,?,'deletion.raced','{}',?)",
          event,
          project,
          "a".repeat(64));
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,
            cycle_deadline,policy_version,max_attempts)
          SELECT ?, e.project_id, ?, e.id, e.url, 'PENDING', 0, clock_timestamp(), 0, 0,
            clock_timestamp(), clock_timestamp() + interval '23 hours', 'v2', 8
          FROM endpoints e WHERE e.project_id = ? AND e.id = ?
          """,
          id,
          event,
          project,
          endpoint);
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts)
          SELECT project_id, id, 0, cycle_started_at, cycle_deadline, policy_version, max_attempts
          FROM deliveries WHERE project_id = ? AND id = ?
          """,
          project,
          id);
    });
    return id;
  }

  /**
   * Seeds {@code count} queued deliveries of {@code endpoint} in one transaction, half {@code
   * PENDING} and half {@code RETRY_SCHEDULED}, each with its own event and cycle 0.
   */
  private void seedQueued(UUID project, UUID endpoint, int count) {
    transactions.executeWithoutResult(status -> {
      jdbc.update(
          """
          INSERT INTO events(id,project_id,event_type,payload,request_fingerprint)
          SELECT gen_random_uuid(), ?, 'deletion.bulk', '{}', repeat('a', 64)
          FROM generate_series(1, ?)
          """,
          project,
          count);
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,
            cycle_deadline,policy_version,max_attempts)
          SELECT gen_random_uuid(), ev.project_id, ev.id, e.id, e.url,
            CASE WHEN random() < 0.5 THEN 'PENDING' ELSE 'RETRY_SCHEDULED' END, 0,
            clock_timestamp() + interval '1 hour', 0, 0, clock_timestamp(),
            clock_timestamp() + interval '23 hours', 'v2', 8
          FROM events ev JOIN endpoints e ON e.project_id = ev.project_id AND e.id = ?
          WHERE ev.project_id = ? AND ev.event_type = 'deletion.bulk'
          """,
          endpoint,
          project);
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts)
          SELECT project_id, id, 0, cycle_started_at, cycle_deadline, policy_version, max_attempts
          FROM deliveries WHERE project_id = ?
          """,
          project);
    });
  }

  /** Claims, starts and finishes {@code id} with the given result; returns {@code id}. */
  private UUID finish(
      UUID project,
      UUID id,
      AttemptOutcome outcome,
      Integer httpStatus,
      String errorCode,
      Instant retryAt) {
    Delivery claimed = deliveryStore.claim(project, id, WORKER, LEASE).orElseThrow();
    UUID attempt =
        deliveryStore
            .startAttempt(project, id, claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow()
            .id();
    assertThat(
            deliveryStore.finishAttempt(
                project,
                id,
                claimed.leaseToken(),
                attempt,
                outcome,
                httpStatus,
                5,
                errorCode,
                retryAt))
        .isTrue();
    return id;
  }

  /** Moves a queued delivery's cycle (row and cycle row) one hour past its deadline. */
  private void moveCycleDeadlineIntoThePast(UUID project, UUID id) {
    transactions.executeWithoutResult(status -> {
      jdbc.update(
          """
          UPDATE deliveries SET cycle_started_at=clock_timestamp()-interval '2 hours',
            cycle_deadline=clock_timestamp()-interval '1 hour',
            next_attempt_at=clock_timestamp()-interval '90 minutes'
          WHERE project_id=? AND id=?
          """,
          project,
          id);
      jdbc.update(
          """
          UPDATE delivery_cycles SET started_at=clock_timestamp()-interval '2 hours',
            deadline=clock_timestamp()-interval '1 hour'
          WHERE project_id=? AND delivery_id=?
          """,
          project,
          id);
    });
  }

  /**
   * A dispatcher with the production housekeeping defaults whose scheduled loops never run on their
   * own; the test calls {@link DeliveryDispatcher#reconcileEndpointChanges()} directly.
   */
  private DeliveryDispatcher housekeepingDispatcher(ThreadPoolExecutor workers) {
    DeliveryDispatcherProperties properties =
        new Binder(
                new MapConfigurationPropertySource(
                    Map.of("hookrelay.delivery.dispatcher.instance-id", "deletion-node")))
            .bindOrCreate("hookrelay.delivery.dispatcher", DeliveryDispatcherProperties.class);
    return new DeliveryDispatcher(
        deliveryStore,
        mock(DeliveryWorker.class),
        new DispatchControlService(),
        properties,
        workers,
        new LifecycleProperties(),
        new SimpleMeterRegistry());
  }

  /** A worker pool the housekeeping tick never uses; the dispatcher only reads its size. */
  private static ThreadPoolExecutor singleWorkerPool() {
    return new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));
  }

  private DeliveryCycle currentCycle(UUID project, UUID id) {
    int number = deliveryStore.find(project, id).orElseThrow().cycleNumber();
    return deliveryStore.cycles(project, id, 100, 0).stream()
        .filter(cycle -> cycle.number() == number)
        .findFirst()
        .orElseThrow();
  }

  private int countByStatus(UUID project, String status) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM deliveries WHERE project_id=? AND status=?",
        Integer.class,
        project,
        status);
  }

  private Map<String, Object> deliveryRow(UUID project, UUID id) {
    return new HashMap<>(
        jdbc.queryForMap("SELECT * FROM deliveries WHERE project_id=? AND id=?", project, id));
  }

  private Map<String, Object> attemptRow(UUID project, UUID attemptId) {
    return new HashMap<>(
        jdbc.queryForMap(
            "SELECT * FROM delivery_attempts WHERE project_id=? AND id=?", project, attemptId));
  }

  /** The endpoint row, with the nonce hex-encoded so that two reads compare by value. */
  private Map<String, Object> endpointRow(UUID project, UUID endpoint) {
    return new HashMap<>(
        jdbc.queryForMap(
            """
            SELECT id, project_id, url, description, enabled, created_at, updated_at, deleted_at,
                   signing_secret_ciphertext, encode(signing_secret_nonce, 'hex') AS nonce,
                   signing_secret_key_version, signing_secret_format
            FROM endpoints WHERE project_id=? AND id=?
            """,
            project,
            endpoint));
  }

  /** Ids of the deliveries {@code listDue} reports due one second after the database clock. */
  private List<UUID> dueIds() {
    Instant databaseNow =
        jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
    return deliveryStore.listDue(databaseNow.plusSeconds(1), 100).stream()
        .map(Delivery::id)
        .toList();
  }

  /** Runs a {@code FOR UPDATE} of one row in {@code session}'s open transaction. */
  private static void lockRow(Connection session, String sql, UUID project, UUID id)
      throws SQLException {
    try (PreparedStatement lock = session.prepareStatement(sql)) {
      lock.setObject(1, project);
      lock.setObject(2, id);
      try (ResultSet locked = lock.executeQuery()) {
        assertThat(locked.next()).as("row locked").isTrue();
      }
    }
  }
}
