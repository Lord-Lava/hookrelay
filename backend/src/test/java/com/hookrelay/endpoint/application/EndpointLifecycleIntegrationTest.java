package com.hookrelay.endpoint.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.delivery.application.DeliveryPolicyProvider;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.domain.WebhookEndpoint;
import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.concurrency.Races.Outcome;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Endpoint lifecycle semantics through the Spring {@link EndpointService} bean on real PostgreSQL
 * (remediation step R4.2, ADR-019): a URL change retargets the endpoint's non-terminal deliveries;
 * a disabled endpoint pauses its queued work while the cycle horizon keeps running.
 */
class EndpointLifecycleIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String OLD_URL = "https://8.8.4.30/lifecycle-old";
  private static final String NEW_URL = "https://8.8.4.31/lifecycle-new";
  private static final String THIRD_URL = "https://8.8.4.32/lifecycle-third";
  private static final Duration LEASE = Duration.ofSeconds(60);
  private static final String WORKER = "lifecycle-worker";
  private static final String DESCRIPTION = "lifecycle endpoint";
  private static final byte[] BODY = "{\"data\":{}}".getBytes(StandardCharsets.UTF_8);

  @Autowired private JdbcTemplate jdbc;
  @Autowired private EndpointService endpointService;
  @Autowired private DeliveryStore deliveryStore;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private DeliveryPolicyProvider policies;
  @Autowired private TransactionTemplate transactions;
  @Autowired private DataSource dataSource;

  @AfterEach
  void removeTenants() {
    // Every lifecycle row hangs off an organization; fleet-wide statements must not see the
    // previous test's rows.
    jdbc.execute("TRUNCATE organizations CASCADE");
  }

  // ==================== URL RETARGETING TESTS ====================

  @Test
  void
      givenQueuedAndInFlightDeliveries_whenPatchUrl_thenNonTerminalRowsRetargetedAndTerminalRowsUntouched() {
    // Given: one delivery in every state of endpoint E at the old URL; the in-flight one has a
    // STARTED attempt
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, OLD_URL);
    Map<DeliveryStatus, UUID> rows = seedOneDeliveryPerState(project, endpoint);
    Map<UUID, Map<String, Object>> deliveriesBefore = deliveryRowsWithoutUrl(project);
    List<Map<String, Object>> attemptsBefore = attemptRows(project);

    // When
    endpointService.updateEndpoint(endpoint, project, NEW_URL, null, null);

    // Then: the three non-terminal rows point at the new URL, the two terminal rows keep the old
    // one; status, lease, budgets and attempt rows are unchanged
    assertThat(destination(project, rows.get(DeliveryStatus.PENDING))).isEqualTo(NEW_URL);
    assertThat(destination(project, rows.get(DeliveryStatus.RETRY_SCHEDULED))).isEqualTo(NEW_URL);
    assertThat(destination(project, rows.get(DeliveryStatus.IN_PROGRESS))).isEqualTo(NEW_URL);
    assertThat(destination(project, rows.get(DeliveryStatus.DELIVERED))).isEqualTo(OLD_URL);
    assertThat(destination(project, rows.get(DeliveryStatus.DEAD_LETTERED))).isEqualTo(OLD_URL);
    assertThat(deliveryRowsWithoutUrl(project)).isEqualTo(deliveriesBefore);
    assertThat(attemptRows(project)).isEqualTo(attemptsBefore);
  }

  @Test
  void givenEndpointOfOtherProject_whenPatchUrl_thenOtherTenantsDeliveriesUntouched() {
    // Given: two projects, each with an endpoint at the same URL and a queued delivery
    UUID project = seedProject();
    UUID otherProject = seedProject();
    UUID endpoint = createEndpoint(project, OLD_URL);
    UUID otherEndpoint = createEndpoint(otherProject, OLD_URL);
    UUID queued = fanOut(project, endpoint);
    UUID otherQueued = fanOut(otherProject, otherEndpoint);
    Map<UUID, Map<String, Object>> otherBefore = deliveryRowsWithUrl(otherProject);

    // When
    endpointService.updateEndpoint(endpoint, project, NEW_URL, null, null);

    // Then
    assertThat(destination(project, queued)).isEqualTo(NEW_URL);
    assertThat(destination(otherProject, otherQueued)).isEqualTo(OLD_URL);
    assertThat(deliveryRowsWithUrl(otherProject)).isEqualTo(otherBefore);
    assertThat(endpointService.getEndpoint(otherEndpoint, otherProject).url()).isEqualTo(OLD_URL);
  }

  @Test
  void givenOtherProjectsEndpointId_whenPatchUrl_thenNotFoundAndNothingRetargeted() {
    // Given: a queued delivery of project A; project B knows A's endpoint id
    UUID project = seedProject();
    UUID intruder = seedProject();
    UUID endpoint = createEndpoint(project, OLD_URL);
    UUID queued = fanOut(project, endpoint);

    // When / Then
    assertThatThrownBy(
            () -> endpointService.updateEndpoint(endpoint, intruder, NEW_URL, null, null))
        .isInstanceOf(EndpointNotFoundException.class);
    assertThat(destination(project, queued)).isEqualTo(OLD_URL);
    assertThat(endpointService.getEndpoint(endpoint, project).url()).isEqualTo(OLD_URL);
  }

  @Test
  void givenPatchUrl_whenEndpointRowInspected_thenCanonicalUrlStoredAndDescriptionPreserved() {
    // Given
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, OLD_URL);
    UUID queued = fanOut(project, endpoint);
    String canonical = "https://8.8.4.32/Hook?Q=1";

    // When: the new URL differs from its canonical form only in the scheme's case
    WebhookEndpoint updated =
        endpointService.updateEndpoint(endpoint, project, "HTTPS://8.8.4.32/Hook?Q=1", null, null);

    // Then: the endpoint and its queued delivery carry the canonical URL; nothing else changed
    assertThat(updated.url()).isEqualTo(canonical);
    assertThat(updated.description()).isEqualTo(DESCRIPTION);
    assertThat(updated.enabled()).isTrue();
    assertThat(endpointService.getEndpoint(endpoint, project).url()).isEqualTo(canonical);
    assertThat(destination(project, queued)).isEqualTo(canonical);
  }

  @Test
  void givenSameUrlInAnotherSpelling_whenPatch_thenDeliveriesNotRewritten() {
    // Given
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, OLD_URL);
    fanOut(project, endpoint);
    Map<UUID, Map<String, Object>> before = deliveryRowsWithUrl(project);

    // When: the URL is the current one in another spelling, the description changes
    endpointService.updateEndpoint(
        endpoint, project, "HTTPS://8.8.4.30/lifecycle-old", "renamed", null);

    // Then: no delivery row was written (updated_at unchanged)
    assertThat(deliveryRowsWithUrl(project)).isEqualTo(before);
    assertThat(endpointService.getEndpoint(endpoint, project).description()).isEqualTo("renamed");
  }

  @ParameterizedTest(name = "{0} canonical bytes")
  @ValueSource(ints = {2000, 2001, 2048})
  void givenCanonicalUrlUpToTheEndpointLimit_whenPatchUrl_thenQueuedDeliveriesRetargeted(
      int canonicalBytes) {
    // Given: a queued delivery; the new URL has up to the 2,048 canonical bytes an endpoint and,
    // since V15, a delivery row admit
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, OLD_URL);
    UUID queued = fanOut(project, endpoint);
    String longUrl = urlWithCanonicalBytes(canonicalBytes);

    // When
    WebhookEndpoint updated =
        endpointService.updateEndpoint(endpoint, project, longUrl, null, null);

    // Then: the endpoint and its queued delivery both carry the new URL
    assertThat(updated.url()).isEqualTo(longUrl);
    assertThat(endpointService.getEndpoint(endpoint, project).url()).isEqualTo(longUrl);
    assertThat(destination(project, queued)).isEqualTo(longUrl);
    assertThat(destination(project, queued).getBytes(StandardCharsets.UTF_8))
        .hasSize(canonicalBytes);
  }

  @Test
  void givenCanonicalUrlOver2048Bytes_whenPatchUrl_thenInvalidRequestAndNothingChanged() {
    // Given
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, OLD_URL);
    UUID queued = fanOut(project, endpoint);
    Map<UUID, Map<String, Object>> before = deliveryRowsWithUrl(project);
    String overLimit = urlWithCanonicalBytes(EndpointUrls.MAX_URL_BYTES + 1);

    // When / Then: refused before any lock is taken (the controller answers 400)
    assertThatThrownBy(
            () -> endpointService.updateEndpoint(endpoint, project, overLimit, null, null))
        .isInstanceOf(InvalidRequestException.class)
        .hasMessage("url must not exceed 2048 UTF-8 bytes in canonical form");
    assertThat(endpointService.getEndpoint(endpoint, project).url()).isEqualTo(OLD_URL);
    assertThat(destination(project, queued)).isEqualTo(OLD_URL);
    assertThat(deliveryRowsWithUrl(project)).isEqualTo(before);
  }

  @Test
  void givenDeliveryDestinationCheck_whenReadFromDatabase_thenItsLimitEqualsTheEndpointUrlLimit() {
    // Given: the definition of ck_delivery_destination as the migrated database holds it
    String definition =
        jdbc.queryForObject(
            """
            SELECT pg_get_constraintdef(c.oid) FROM pg_constraint c
            WHERE c.conrelid = 'deliveries'::regclass AND c.conname = 'ck_delivery_destination'
            """,
            String.class);

    // When
    Matcher upperBound =
        Pattern.compile("octet_length\\(destination_url\\) <= (\\d+)").matcher(definition);

    // Then: every URL an endpoint accepts fits a delivery row, so retargeting, reconciliation,
    // replay and fan-out can always store it (endpoint must not import delivery, ruling X-09, so
    // this test pins the two limits together)
    assertThat(upperBound.find()).as("upper bound in %s", definition).isTrue();
    assertThat(Integer.parseInt(upperBound.group(1))).isEqualTo(EndpointUrls.MAX_URL_BYTES);
    assertThat(
            jdbc.queryForObject(
                """
                SELECT convalidated FROM pg_constraint
                WHERE conrelid = 'deliveries'::regclass AND conname = 'ck_delivery_destination'
                """,
                Boolean.class))
        .isTrue();
  }

  // ==================== URL CHANGE TIME TESTS ====================

  /** An endpoint write, and whether it changes the endpoint's URL. */
  enum EndpointWrite {
    NEW_URL(true),
    SAME_URL_IN_ANOTHER_SPELLING(false),
    DESCRIPTION_ONLY(false),
    DISABLE_THROUGH_PATCH(false),
    SECRET_ROTATION(false);

    private final boolean changesUrl;

    EndpointWrite(boolean changesUrl) {
      this.changesUrl = changesUrl;
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(EndpointWrite.class)
  void givenEndpointWrite_whenCommitted_thenUrlChangeTimeMovesOnlyWhenTheUrlChanged(
      EndpointWrite write) {
    // Given: an endpoint written and last re-targeted two days ago, outside the reconciliation
    // lookback
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, OLD_URL);
    jdbc.update(
        """
        UPDATE endpoints SET updated_at = clock_timestamp() - interval '2 days',
          url_changed_at = clock_timestamp() - interval '2 days'
        WHERE project_id = ? AND id = ?
        """,
        project,
        endpoint);
    Instant twoDaysAgoPlusMargin = Instant.now().minus(Duration.ofDays(2)).plusSeconds(60);

    // When
    switch (write) {
      case NEW_URL -> endpointService.updateEndpoint(endpoint, project, NEW_URL, null, null);
      case SAME_URL_IN_ANOTHER_SPELLING ->
          endpointService.updateEndpoint(
              endpoint, project, "HTTPS://8.8.4.30/lifecycle-old", null, null);
      case DESCRIPTION_ONLY ->
          endpointService.updateEndpoint(endpoint, project, null, "renamed", null);
      case DISABLE_THROUGH_PATCH ->
          endpointService.updateEndpoint(endpoint, project, null, null, false);
      case SECRET_ROTATION -> endpointService.rotateSigningSecret(endpoint, project);
    }

    // Then: every write moves updated_at; only a URL change moves url_changed_at, the column
    // endpoint reconciliation selects by (V15; PR #26 review, issue 9)
    Map<String, Object> times =
        jdbc.queryForMap(
            "SELECT updated_at, url_changed_at FROM endpoints WHERE project_id = ? AND id = ?",
            project,
            endpoint);
    assertThat(((Timestamp) times.get("updated_at")).toInstant()).isAfter(twoDaysAgoPlusMargin);
    Instant urlChangedAt = ((Timestamp) times.get("url_changed_at")).toInstant();
    if (write.changesUrl) {
      assertThat(urlChangedAt).isAfter(twoDaysAgoPlusMargin);
    } else {
      assertThat(urlChangedAt).isBefore(twoDaysAgoPlusMargin);
    }
  }

  // ==================== LOCK ORDER AND RACE TESTS ====================

  @ParameterizedTest(name = "{0}")
  @CsvSource({"url, true", "description, false", "enabled, false"})
  void givenPatchedField_whenUpdatedInsideTransaction_thenControlRowLockedOnlyForUrlChange(
      String field, boolean controlRowLocked) {
    // Given
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, OLD_URL);
    fanOut(project, endpoint);

    // When: the update joins an outer transaction, so its locks are still held when read
    List<String> locks =
        transactions.execute(status -> {
          switch (field) {
            case "url" -> endpointService.updateEndpoint(endpoint, project, NEW_URL, null, null);
            case "description" ->
                endpointService.updateEndpoint(endpoint, project, null, "renamed", null);
            default -> endpointService.updateEndpoint(endpoint, project, null, null, false);
          }
          return heldRelationLocks();
        });

    // Then: every update row-locks the endpoint; only a URL change locks a control row
    assertThat(locks).contains("endpoints:RowShareLock");
    if (controlRowLocked) {
      assertThat(locks).contains("endpoint_dispatch_controls:RowShareLock");
    } else {
      assertThat(locks).noneMatch(lock -> lock.startsWith("endpoint_dispatch_controls:"));
    }
  }

  @Test
  void
      givenEndpointRowHeldByAnotherSession_whenPatchUrl_thenControlRowAlreadyHeldAndClaimsSkipTheEndpoint()
          throws Exception {
    // Given: a due delivery; another session holds the endpoint row, as a concurrent disable would
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, OLD_URL);
    UUID queued = fanOut(project, endpoint);
    // The session is the last resource, so it closes first: the pool rolls its transaction back
    // and releases the lock before the executor waits for the PATCH, even when an assertion fails
    try (ExecutorService patcher = Executors.newSingleThreadExecutor();
        Connection holder = dataSource.getConnection()) {
      holder.setAutoCommit(false);
      lockRow(
          holder,
          "SELECT id FROM endpoints WHERE project_id=? AND id=? FOR UPDATE",
          project,
          endpoint);

      // When: the PATCH starts and waits for the endpoint row
      Future<WebhookEndpoint> patch =
          patcher.submit(
              () -> endpointService.updateEndpoint(endpoint, project, NEW_URL, null, null));

      // Then: while it waits it already holds the control row (taken first), so a claim skips the
      // endpoint instead of waiting
      Poll.until(
          Duration.ofSeconds(5),
          "PATCH holds the endpoint's dispatch control row",
          () -> controlRowHeldByAnotherSession(project, endpoint));
      assertThat(patch).isNotDone();
      assertThat(
              assertTimeoutPreemptively(
                  Duration.ofSeconds(2),
                  () -> deliveryStore.claimBatch(WORKER, LEASE, 16, 16, Set.of())))
          .isEmpty();
      holder.commit();
      assertThat(patch.get(5, TimeUnit.SECONDS).url()).isEqualTo(NEW_URL);
    }
    assertThat(destination(project, queued)).isEqualTo(NEW_URL);
    assertThat(deliveryStore.claimBatch(WORKER, LEASE, 16, 16, Set.of()))
        .extracting(Delivery::destinationUrl)
        .containsExactly(NEW_URL);
  }

  @Test
  void givenWorkerHoldsDeliveryRowLock_whenPatchUrl_thenPatchSkipsThatRowAndSweepRetargetsItLater()
      throws Exception {
    // Given: two queued deliveries; a worker transaction holds the first one's row
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, OLD_URL);
    UUID held = fanOut(project, endpoint);
    UUID free = fanOut(project, endpoint);
    // The session closes first (see above), so a PATCH that wrongly waited could not hang the test
    try (ExecutorService patcher = Executors.newSingleThreadExecutor();
        Connection worker = dataSource.getConnection()) {
      worker.setAutoCommit(false);
      lockRow(
          worker,
          "SELECT id FROM deliveries WHERE project_id=? AND id=? FOR UPDATE",
          project,
          held);

      // When: the PATCH must not wait for the worker
      Future<WebhookEndpoint> patch =
          patcher.submit(
              () -> endpointService.updateEndpoint(endpoint, project, NEW_URL, null, null));
      assertThat(patch.get(2, TimeUnit.SECONDS).url()).isEqualTo(NEW_URL);

      // Then: the held row was skipped, the other one retargeted
      assertThat(destination(project, held)).isEqualTo(OLD_URL);
      assertThat(destination(project, free)).isEqualTo(NEW_URL);
      worker.commit();
    }

    // When: reconciliation runs after the worker's transaction ended
    int reconciled = deliveryStore.reconcileStaleDestinations(500);

    // Then
    assertThat(reconciled).isEqualTo(1);
    assertThat(destination(project, held)).isEqualTo(NEW_URL);
    assertThat(deliveryStore.reconcileStaleDestinations(500)).isZero();
  }

  @Test
  void
      givenReconciliationReadTheEndpointUrl_whenPatchCommitsANewerUrlMeanwhile_thenDeliveryEndsAtTheNewestUrl()
          throws Exception {
    // Given: a delivery stale at the old URL; its endpoint was edited to NEW_URL without
    // retargeting it (as a racing fan-out leaves a row)
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, OLD_URL);
    UUID stale = fanOut(project, endpoint);
    jdbc.update(
        "UPDATE endpoints SET url=?, updated_at=clock_timestamp(), url_changed_at=clock_timestamp()"
            + " WHERE project_id=? AND id=?",
        NEW_URL,
        project,
        endpoint);
    CountDownLatch reconciled = new CountDownLatch(1);
    CountDownLatch commitReconciliation = new CountDownLatch(1);
    ExecutorService sessions =
        Executors.newFixedThreadPool(2, Thread.ofPlatform().daemon().factory());
    Future<Integer> reconciliation = null;
    Future<WebhookEndpoint> patch = null;
    try {
      // When: a reconciliation statement has read NEW_URL and holds its row locks, uncommitted ...
      reconciliation =
          sessions.submit(() ->
              transactions.execute(status -> {
                int rows = deliveryStore.reconcileStaleDestinations(500);
                reconciled.countDown();
                awaitLatch(commitReconciliation);
                return rows;
              }));
      assertThat(reconciled.await(5, TimeUnit.SECONDS)).as("reconciliation ran").isTrue();
      // ... a PATCH to a third URL runs, and reconciliation commits only once the PATCH has either
      // finished or is waiting for a lock that reconciliation holds
      patch =
          sessions.submit(
              () -> endpointService.updateEndpoint(endpoint, project, THIRD_URL, null, null));
      Future<WebhookEndpoint> runningPatch = patch;
      Poll.until(
          Duration.ofSeconds(5),
          "PATCH finished or waits for a lock",
          () -> runningPatch.isDone() || lockWaiters() > 0);
      commitReconciliation.countDown();

      // Then: reconciliation committed its batch and the PATCH completed; the delivery carries the
      // newest URL, never the superseded NEW_URL that reconciliation had read
      assertThat(reconciliation.get(5, TimeUnit.SECONDS)).isEqualTo(1);
      assertThat(patch.get(5, TimeUnit.SECONDS).url()).isEqualTo(THIRD_URL);
    } finally {
      commitReconciliation.countDown();
      shutdownBounded(sessions, reconciliation, patch);
    }
    assertThat(endpointService.getEndpoint(endpoint, project).url()).isEqualTo(THIRD_URL);
    assertThat(destination(project, stale)).isEqualTo(THIRD_URL);
    assertThat(deliveryStore.reconcileStaleDestinations(500)).isZero();
  }

  @Test
  void givenEndpointRowHeldByAnEndpointMutation_whenReconcile_thenItsRowsSkippedWithoutWaiting()
      throws Exception {
    // Given: a stale delivery; another session holds the endpoint row FOR UPDATE, as a PATCH,
    // disable, deletion or secret rotation does until it commits
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, OLD_URL);
    UUID stale = fanOut(project, endpoint);
    jdbc.update(
        "UPDATE endpoints SET url=?, updated_at=clock_timestamp(), url_changed_at=clock_timestamp()"
            + " WHERE project_id=? AND id=?",
        NEW_URL,
        project,
        endpoint);
    try (Connection holder = dataSource.getConnection()) {
      holder.setAutoCommit(false);
      lockRow(
          holder,
          "SELECT id FROM endpoints WHERE project_id=? AND id=? FOR UPDATE",
          project,
          endpoint);

      // When: reconciliation must not wait for the mutation, nor write a URL it may supersede
      int whileHeld =
          assertTimeoutPreemptively(
              Duration.ofSeconds(2), () -> deliveryStore.reconcileStaleDestinations(500));

      // Then: the endpoint's rows were skipped; the next tick after the commit reconciles them
      assertThat(whileHeld).isZero();
      assertThat(destination(project, stale)).isEqualTo(OLD_URL);
      holder.commit();
    }
    assertThat(deliveryStore.reconcileStaleDestinations(500)).isEqualTo(1);
    assertThat(destination(project, stale)).isEqualTo(NEW_URL);
  }

  @Test
  void givenPatchUrlAndClaimRace_whenRepeated_thenNoDeadlockAndEveryClaimedRowHasOldOrNewUrlOnly()
      throws Exception {
    // Given: four endpoints with two due deliveries each
    UUID project = seedProject();
    List<UUID> endpoints = new ArrayList<>();
    for (int index = 0; index < 4; index++) {
      UUID endpoint = createEndpoint(project, raceUrl(index, -1));
      fanOut(project, endpoint);
      fanOut(project, endpoint);
      endpoints.add(endpoint);
    }

    int claims = 0;
    for (int round = 0; round < 10; round++) {
      // When: two threads change every endpoint's URL (in opposite orders) while two threads
      // claim the endpoints' heads and hand them back
      int current = round;
      Map<UUID, Set<String>> allowed = new HashMap<>();
      for (int index = 0; index < endpoints.size(); index++) {
        allowed.put(
            endpoints.get(index), Set.of(raceUrl(index, current - 1), raceUrl(index, current)));
      }
      AtomicInteger roles = new AtomicInteger();
      List<Outcome<List<Delivery>>> outcomes =
          Races.raceOutcomes(
              4,
              () -> {
                int role = roles.getAndIncrement();
                if (role < 2) {
                  for (int step = 0; step < endpoints.size(); step++) {
                    int index = role == 0 ? step : endpoints.size() - 1 - step;
                    endpointService.updateEndpoint(
                        endpoints.get(index), project, raceUrl(index, current), null, null);
                  }
                  return List.of();
                }
                List<Delivery> claimed =
                    deliveryStore.claimBatch(WORKER + "-" + role, LEASE, 16, 16, Set.of());
                for (Delivery delivery : claimed) {
                  deliveryStore.releaseClaim(
                      project, delivery.id(), delivery.leaseToken(), "WORKER_SATURATED");
                }
                return claimed;
              });

      // Then: no racer failed (no deadlock), and a claim saw only the round's old or new URL
      for (Outcome<List<Delivery>> outcome : outcomes) {
        if (outcome instanceof Outcome.Failure<List<Delivery>> failure) {
          throw new AssertionError("round " + round + " racer failed", failure.error());
        }
        List<Delivery> claimed = ((Outcome.Success<List<Delivery>>) outcome).value();
        claims += claimed.size();
        assertThat(claimed)
            .allSatisfy(delivery ->
                assertThat(allowed.get(delivery.endpointId())).contains(delivery.destinationUrl()));
      }
      // rows a PATCH skipped while a claimer held them get the round's URL before the next round
      drainReconciliation();
    }

    // Then: the claimers did claim, and every queued delivery points at its endpoint's final URL
    assertThat(claims).as("deliveries claimed during the races").isPositive();
    assertThat(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM deliveries d JOIN endpoints e
                  ON e.project_id = d.project_id AND e.id = d.endpoint_id
                WHERE d.project_id = ? AND d.destination_url <> e.url
                """,
                Integer.class,
                project))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM deliveries WHERE project_id=?", Integer.class, project))
        .isEqualTo(8);
  }

  // ==================== BOUNDED BATCH TESTS ====================

  @Test
  void givenTwelveHundredQueuedDeliveries_whenPatchUrl_thenAllRetargetedInThreeBatches() {
    // Given
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, OLD_URL);
    seedQueued(project, endpoint, OLD_URL, 1200);

    // When
    endpointService.updateEndpoint(endpoint, project, NEW_URL, null, null);

    // Then: every row was retargeted by the PATCH transaction itself (the endpoint row's xmin), by
    // three statements (command ids) of at most 500 rows
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM deliveries WHERE project_id=? AND destination_url=?",
                Integer.class,
                project,
                NEW_URL))
        .isEqualTo(1200);
    String patchTransaction =
        jdbc.queryForObject(
            "SELECT xmin::text FROM endpoints WHERE project_id=? AND id=?",
            String.class,
            project,
            endpoint);
    assertThat(
            jdbc.queryForList(
                "SELECT DISTINCT xmin::text FROM deliveries WHERE project_id=?",
                String.class,
                project))
        .containsExactly(patchTransaction);
    assertThat(
            jdbc.queryForList(
                "SELECT count(*) FROM deliveries WHERE project_id=? GROUP BY cmin::text ORDER BY 1",
                Integer.class,
                project))
        .as("rows per retarget statement")
        .containsExactly(200, 500, 500);
  }

  // ==================== DISABLED ENDPOINT TESTS ====================

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"POST disable", "PATCH enabled=false"})
  void
      givenDisabledEndpointWithQueuedDelivery_whenHorizonPasses_thenDeadLetteredWithEndpointDisabledHorizonExpired(
          String disablePath) {
    // Given: a queued delivery on a disabled endpoint and one on an enabled endpoint, both past
    // their cycle deadline
    UUID project = seedProject();
    UUID disabled = createEndpoint(project, OLD_URL);
    UUID enabled = createEndpoint(project, NEW_URL);
    UUID paused = fanOut(project, disabled);
    UUID control = fanOut(project, enabled);
    if (disablePath.startsWith("POST")) {
      endpointService.disableEndpoint(disabled, project);
    } else {
      endpointService.updateEndpoint(disabled, project, null, null, false);
    }
    assertThat(deliveryStore.claim(project, paused, WORKER, LEASE)).isEmpty();
    moveCycleDeadlineIntoThePast(project, paused);
    moveCycleDeadlineIntoThePast(project, control);

    // When: the R3.3 horizon sweep runs
    int expired = deliveryStore.expireHorizons(500);

    // Then: the paused delivery records the disabled reason, the other the plain horizon
    assertThat(expired).isEqualTo(2);
    assertDeadLetteredWithoutAttempt(project, paused, "ENDPOINT_DISABLED_HORIZON_EXPIRED");
    assertDeadLetteredWithoutAttempt(project, control, "RETRY_HORIZON_EXPIRED");
  }

  @Test
  void givenDisabledEndpoint_whenReenabled_thenDeliveryClaimableAndBudgetsUnchanged() {
    // Given: a delivery whose first attempt failed retryably, due now, then its endpoint disabled
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, OLD_URL);
    UUID delivery =
        finish(
            project,
            fanOut(project, endpoint),
            AttemptOutcome.RETRYABLE_FAILURE,
            503,
            "HTTP_5XX",
            Instant.now().minusSeconds(1));
    Map<String, Object> budgets = budgets(project, delivery);
    endpointService.disableEndpoint(endpoint, project);
    assertThat(deliveryStore.claimBatch(WORKER, LEASE, 16, 16, Set.of())).isEmpty();

    // When
    endpointService.enableEndpoint(endpoint, project);

    // Then: nothing was reset, and the delivery is claimed again with its budget so far
    assertThat(budgets(project, delivery)).isEqualTo(budgets);
    List<Delivery> claimed = deliveryStore.claimBatch(WORKER, LEASE, 16, 16, Set.of());
    assertThat(claimed).extracting(Delivery::id).containsExactly(delivery);
    assertThat(claimed.getFirst().cycleAttemptCount()).isEqualTo(1);
    assertThat(claimed.getFirst().attemptCount()).isEqualTo(1);
  }

  @Test
  void givenDisabledEndpoint_whenListDue_thenExcluded() {
    // Given: a due delivery whose endpoint is then disabled
    UUID project = seedProject();
    UUID endpoint = createEndpoint(project, OLD_URL);
    UUID queued = fanOut(project, endpoint);
    assertThat(dueIds()).contains(queued);
    endpointService.disableEndpoint(endpoint, project);

    // When
    List<UUID> whileDisabled = dueIds();

    // Then: excluded while disabled, due again once re-enabled
    assertThat(whileDisabled).doesNotContain(queued);
    endpointService.enableEndpoint(endpoint, project);
    assertThat(dueIds()).contains(queued);
  }

  // ==================== HELPERS ====================

  /** Seeds an organization and a project; returns the project id. */
  private UUID seedProject() {
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'lifecycle')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "lifecycle-" + project);
    return project;
  }

  private UUID createEndpoint(UUID project, String url) {
    return endpointService.createEndpoint(project, url, DESCRIPTION).endpoint().id();
  }

  /** Ingests a synthetic event and fans it out to {@code endpoint}; returns the delivery id. */
  private UUID fanOut(UUID project, UUID endpoint) {
    UUID event = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint) VALUES (?,?,'lifecycle.created','{}',?)",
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
   * One delivery of {@code endpoint} in each of PENDING, RETRY_SCHEDULED, DELIVERED, DEAD_LETTERED
   * and IN_PROGRESS (claimed, attempt STARTED), driven through the store's own transitions.
   */
  private Map<DeliveryStatus, UUID> seedOneDeliveryPerState(UUID project, UUID endpoint) {
    Map<DeliveryStatus, UUID> rows = new HashMap<>();
    rows.put(DeliveryStatus.PENDING, fanOut(project, endpoint));
    rows.put(
        DeliveryStatus.RETRY_SCHEDULED,
        finish(
            project,
            fanOut(project, endpoint),
            AttemptOutcome.RETRYABLE_FAILURE,
            503,
            "HTTP_5XX",
            Instant.now().plus(Duration.ofMinutes(10))));
    rows.put(
        DeliveryStatus.DELIVERED,
        finish(project, fanOut(project, endpoint), AttemptOutcome.SUCCEEDED, 204, null, null));
    rows.put(
        DeliveryStatus.DEAD_LETTERED,
        finish(
            project,
            fanOut(project, endpoint),
            AttemptOutcome.PERMANENT_FAILURE,
            404,
            "HTTP_4XX",
            null));
    UUID inFlight = fanOut(project, endpoint);
    Delivery claimed = deliveryStore.claim(project, inFlight, WORKER, LEASE).orElseThrow();
    deliveryStore
        .startAttempt(project, inFlight, claimed.leaseToken(), Duration.ZERO)
        .attempt()
        .orElseThrow();
    rows.put(DeliveryStatus.IN_PROGRESS, inFlight);
    rows.forEach((status, id) ->
        assertThat(deliveryStore.find(project, id).orElseThrow().status()).isEqualTo(status));
    return rows;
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

  private String destination(UUID project, UUID id) {
    return deliveryStore.find(project, id).orElseThrow().destinationUrl();
  }

  /**
   * Every delivery row of {@code project} by id, without {@code destination_url} and {@code
   * updated_at}.
   */
  private Map<UUID, Map<String, Object>> deliveryRowsWithoutUrl(UUID project) {
    Map<UUID, Map<String, Object>> rows = deliveryRowsWithUrl(project);
    rows.values()
        .forEach(row -> {
          row.remove("destination_url");
          row.remove("updated_at");
        });
    return rows;
  }

  /** Every delivery row of {@code project} by id, all columns. */
  private Map<UUID, Map<String, Object>> deliveryRowsWithUrl(UUID project) {
    Map<UUID, Map<String, Object>> rows = new HashMap<>();
    for (Map<String, Object> row :
        jdbc.queryForList("SELECT * FROM deliveries WHERE project_id=?", project)) {
      rows.put((UUID) row.get("id"), new HashMap<>(row));
    }
    return rows;
  }

  private List<Map<String, Object>> attemptRows(UUID project) {
    return new ArrayList<>(
        jdbc.queryForList(
            "SELECT * FROM delivery_attempts WHERE project_id=? ORDER BY delivery_id, attempt_number",
            project));
  }

  /** Runs reconciliation batches until one is short, at most 20; returns the rows retargeted. */
  private int drainReconciliation() {
    int total = 0;
    for (int batch = 0; batch < 20; batch++) {
      int reconciled = deliveryStore.reconcileStaleDestinations(500);
      total += reconciled;
      if (reconciled < 500) {
        break;
      }
    }
    return total;
  }

  /** An already-canonical HTTPS URL of exactly {@code bytes} UTF-8 bytes. */
  private static String urlWithCanonicalBytes(int bytes) {
    String prefix = "https://8.8.4.33/";
    return prefix + "a".repeat(bytes - prefix.length());
  }

  /** {@code https://8.8.4.40/race-<index>-<round>}; round -1 is the initial URL. */
  private static String raceUrl(int index, int round) {
    return "https://8.8.4.40/race-" + index + "-" + (round < 0 ? "initial" : round);
  }

  /**
   * Seeds {@code count} queued deliveries of {@code endpoint} at {@code url} in one transaction,
   * half {@code PENDING} and half {@code RETRY_SCHEDULED}, each with its own event and cycle 0.
   */
  private void seedQueued(UUID project, UUID endpoint, String url, int count) {
    transactions.executeWithoutResult(status -> {
      jdbc.update(
          """
          INSERT INTO events(id,project_id,event_type,payload,request_fingerprint)
          SELECT gen_random_uuid(), ?, 'lifecycle.bulk', '{}', repeat('a', 64)
          FROM generate_series(1, ?)
          """,
          project,
          count);
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,
            cycle_deadline,policy_version,max_attempts)
          SELECT gen_random_uuid(), ev.project_id, ev.id, ?, ?,
            CASE WHEN random() < 0.5 THEN 'PENDING' ELSE 'RETRY_SCHEDULED' END, 0,
            clock_timestamp() + interval '1 hour', 0, 0, clock_timestamp(),
            clock_timestamp() + interval '23 hours', 'v2', 8
          FROM events ev WHERE ev.project_id = ? AND ev.event_type = 'lifecycle.bulk'
          """,
          endpoint,
          url,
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

  /** Moves a fresh queued delivery's cycle (row and cycle 0) one hour past its deadline. */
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

  private void assertDeadLetteredWithoutAttempt(UUID project, UUID id, String reason) {
    Delivery dead = deliveryStore.find(project, id).orElseThrow();
    assertThat(dead.status()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(dead.lastErrorCode()).isEqualTo(reason);
    assertThat(dead.terminalAt()).isNotNull();
    assertThat(dead.attemptCount()).isZero();
    assertThat(deliveryStore.attempts(project, id, 100, 0)).isEmpty();
    assertThat(deliveryStore.cycles(project, id, 100, 0))
        .singleElement()
        .satisfies(
            cycle -> assertThat(cycle.terminalStatus()).isEqualTo(DeliveryStatus.DEAD_LETTERED));
  }

  /** The columns a pause must not reset: status, due time, counters and the cycle's limits. */
  private Map<String, Object> budgets(UUID project, UUID id) {
    return jdbc.queryForMap(
        """
        SELECT status, next_attempt_at, attempt_count, cycle_number, cycle_attempt_count,
               cycle_started_at, cycle_deadline, policy_version, max_attempts, last_error_code
        FROM deliveries WHERE project_id=? AND id=?
        """,
        project,
        id);
  }

  /** Ids of the deliveries {@code listDue} reports due one second after the database clock. */
  private List<UUID> dueIds() {
    Instant databaseNow =
        jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
    return deliveryStore.listDue(databaseNow.plusSeconds(1), 100).stream()
        .map(Delivery::id)
        .toList();
  }

  /** Relation locks this session holds on the control, endpoint and delivery tables. */
  private List<String> heldRelationLocks() {
    return jdbc.queryForList(
        """
        SELECT c.relname || ':' || l.mode FROM pg_locks l JOIN pg_class c ON c.oid = l.relation
        WHERE l.pid = pg_backend_pid() AND l.locktype = 'relation'
          AND c.relname IN ('endpoint_dispatch_controls','endpoints','deliveries')
        """,
        String.class);
  }

  /** Backends of this test's database that wait for a lock (heavyweight or row lock). */
  private int lockWaiters() {
    return jdbc.queryForObject(
        """
        SELECT count(*) FROM pg_stat_activity
        WHERE datname = current_database() AND wait_event_type = 'Lock'
        """,
        Integer.class);
  }

  /** Waits at most 10 s for {@code latch}; a session thread never blocks forever. */
  private static void awaitLatch(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("latch not released within 10 s");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while waiting", e);
    }
  }

  /**
   * Cancels unfinished session tasks and stops the executor within 5 s, so a failed assertion
   * cannot leave the test waiting on a blocked session (ExecutorService.close() would wait).
   */
  private static void shutdownBounded(ExecutorService executor, Future<?>... tasks)
      throws InterruptedException {
    for (Future<?> task : tasks) {
      if (task != null) task.cancel(true);
    }
    executor.shutdownNow();
    assertThat(executor.awaitTermination(5, TimeUnit.SECONDS))
        .as("session threads stopped")
        .isTrue();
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

  /** True while another transaction holds the endpoint's control row (a probe that skips it). */
  private boolean controlRowHeldByAnotherSession(UUID project, UUID endpoint) {
    return jdbc.queryForObject(
            """
            SELECT count(*) FROM (
              SELECT 1 FROM endpoint_dispatch_controls
              WHERE project_id=? AND endpoint_id=? FOR UPDATE SKIP LOCKED) probe
            """,
            Integer.class,
            project,
            endpoint)
        == 0;
  }
}
