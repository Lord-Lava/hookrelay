package com.hookrelay.endpoint.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.hookrelay.auth.ApiKeyActor;
import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.delivery.application.DeliveryNotFoundException;
import com.hookrelay.delivery.application.DeliveryPolicyProvider;
import com.hookrelay.delivery.application.DeliveryReplayService;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryAttempt;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.domain.ReplayResult;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.domain.WebhookEndpoint;
import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.concurrency.Races.Outcome;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The lock order of an endpoint deletion (remediation step R4.4, ADR-017, ADR-019) against the
 * claim, worker, housekeeping, URL-change and replay transactions, on real PostgreSQL with the
 * Spring {@link EndpointService}, {@link DeliveryStore} and {@link DeliveryReplayService} beans and
 * raw JDBC sessions (autocommit off) from the same pool.
 *
 * <p>A deletion takes the endpoint's {@code endpoint_dispatch_controls} row (waiting), then its
 * {@code endpoints} row (waiting), then delivery rows with {@code SKIP LOCKED}. PR #19 took the
 * {@code endpoints} row first and deadlocked ({@code 40P01}) with the store's then lock order
 * (audit H-07); no race here may fail at all. Waits are bounded ({@link Poll}, {@code Future.get}
 * with a timeout); no test sleeps.
 */
class EndpointDeletionLockOrderIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String URL = "https://8.8.4.52/deletion-lock";
  private static final Duration LEASE = Duration.ofSeconds(60);
  private static final String WORKER = "deletion-lock-worker";
  private static final byte[] BODY = "{\"data\":{}}".getBytes(StandardCharsets.UTF_8);
  private static final String LOCK_NOT_AVAILABLE = "55P03";
  private static final int RACE_ROUNDS = 20;
  private static final Duration BOUND = Duration.ofSeconds(5);

  @Autowired private JdbcTemplate jdbc;
  @Autowired private EndpointService endpointService;
  @Autowired private DeliveryStore deliveryStore;
  @Autowired private DeliveryReplayService replayService;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private DeliveryPolicyProvider policies;
  @Autowired private TransactionTemplate transactions;
  @Autowired private DataSource dataSource;

  @AfterEach
  void removeTenants() {
    // Claims and the sweep are fleet-wide; they must not see the previous test's rows.
    jdbc.execute("TRUNCATE organizations CASCADE");
  }

  // ==================== TWO-SESSION LOCK ORDER TESTS ====================

  @Test
  void
      givenClaimTransactionHoldsEndpointControlRow_whenDeleteEndpoint_thenDeleteWaitsThenCompletesWithoutDeadlock()
          throws Exception {
    // Given: session A is a claim transaction that has locked the endpoint's control row and
    // claimed D1 (IN_PROGRESS, uncommitted) and holds both; D2 is queued behind it
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, URL);
    UUID first = fanOut(tenant, endpoint);
    UUID second = fanOut(tenant, endpoint);
    CountDownLatch claimed = new CountDownLatch(1);
    CountDownLatch commitClaim = new CountDownLatch(1);
    ExecutorService sessions = Executors.newFixedThreadPool(2);
    Future<Optional<Delivery>> claim = null;
    Future<?> deletion = null;
    try {
      try {
        claim =
            sessions.submit(() ->
                transactions.execute(status -> {
                  Optional<Delivery> result =
                      deliveryStore.claim(tenant.project(), first, WORKER, LEASE);
                  claimed.countDown();
                  await(commitClaim);
                  return result;
                }));
        assertThat(claimed.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
        assertThat(controlRowFree(tenant.project(), endpoint)).isFalse();

        // When: session B deletes the endpoint
        deletion =
            sessions.submit(() -> endpointService.deleteEndpoint(endpoint, tenant.project()));

        // Then: B waits for the control row, before it has locked the endpoints row
        Poll.until(
            BOUND,
            "deletion waits for the endpoint's control row",
            () -> waitingOn("%FROM endpoint_dispatch_controls%FOR UPDATE%"));
        Future<?> deletionFuture = deletion;
        assertThatThrownBy(() -> deletionFuture.get(500, TimeUnit.MILLISECONDS))
            .isInstanceOf(TimeoutException.class);
        assertThat(endpointRowFree(tenant.project(), endpoint)).isTrue();

        // When: A commits
        commitClaim.countDown();
        Delivery inFlight = claim.get(BOUND.toSeconds(), TimeUnit.SECONDS).orElseThrow();

        // Then: B completes, neither side failed (no 40P01); D1 stays in flight, D2 is cancelled
        assertThat(deletion.get(BOUND.toSeconds(), TimeUnit.SECONDS)).isNull();
        Delivery stillInFlight = deliveryStore.find(tenant.project(), first).orElseThrow();
        assertThat(stillInFlight.status()).isEqualTo(DeliveryStatus.IN_PROGRESS);
        assertThat(stillInFlight.leaseToken()).isEqualTo(inFlight.leaseToken());
        assertCancelledByDeletion(tenant, second);
      } finally {
        commitClaim.countDown();
      }
    } finally {
      BoundedShutdown.stopOrFail(sessions, BOUND, claim, deletion);
    }
  }

  @Test
  void
      givenDeleteHoldsControlAndEndpointRows_whenClaimRunsWithSkipLocked_thenClaimReturnsNoRowsImmediately()
          throws Exception {
    // Given: session B is a deletion that holds the control row and the endpoints row, before it
    // cancels anything
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, URL);
    UUID first = fanOut(tenant, endpoint);
    UUID second = fanOut(tenant, endpoint);
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch cancel = new CountDownLatch(1);
    ExecutorService sessions = Executors.newSingleThreadExecutor();
    Future<?> deletion = null;
    try {
      try {
        deletion =
            sessions.submit(() ->
                endpointService.deleteEndpoint(
                    endpoint,
                    tenant.project(),
                    () -> {
                      locked.countDown();
                      await(cancel);
                    }));
        assertThat(locked.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
        assertThat(controlRowFree(tenant.project(), endpoint)).isFalse();
        assertThat(endpointRowFree(tenant.project(), endpoint)).isFalse();

        // When: session A runs the real claims for that endpoint
        List<Delivery> batch =
            assertTimeoutPreemptively(
                Duration.ofSeconds(1),
                () -> deliveryStore.claimBatch(WORKER, LEASE, 16, 16, Set.of()));
        Optional<Delivery> single =
            assertTimeoutPreemptively(
                Duration.ofSeconds(1),
                () -> deliveryStore.claim(tenant.project(), first, WORKER, LEASE));

        // Then: both skip the held control row instead of waiting
        assertThat(batch).isEmpty();
        assertThat(single).isEmpty();

        // When: B cancels and commits
        cancel.countDown();
        assertThat(deletion.get(BOUND.toSeconds(), TimeUnit.SECONDS)).isNull();
      } finally {
        cancel.countDown();
      }
    } finally {
      BoundedShutdown.stopOrFail(sessions, BOUND, deletion);
    }

    // Then: every queued row is cancelled and nothing is left to claim
    assertCancelledByDeletion(tenant, first);
    assertCancelledByDeletion(tenant, second);
    assertThat(deliveryStore.claimBatch(WORKER, LEASE, 16, 16, Set.of())).isEmpty();
  }

  @Test
  void
      givenEndpointRowHeldByAnotherSession_whenDeleteEndpoint_thenControlRowAlreadyHeldAndClaimsSkipTheEndpoint()
          throws Exception {
    // Given: another session holds the endpoints row, as a disable, a URL change or a replay would
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, URL);
    UUID queued = fanOut(tenant, endpoint);
    // The connection closes before the bounded shutdown, so the pool rolls its transaction back
    // and releases the lock before the teardown waits for the deletion, even when an assertion
    // fails
    ExecutorService sessions = Executors.newSingleThreadExecutor();
    Future<?> deletion = null;
    try {
      try (Connection holder = dataSource.getConnection()) {
        holder.setAutoCommit(false);
        lockRow(
            holder,
            "SELECT id FROM endpoints WHERE project_id=? AND id=? FOR NO KEY UPDATE",
            tenant.project(),
            endpoint);

        // When
        deletion =
            sessions.submit(() -> endpointService.deleteEndpoint(endpoint, tenant.project()));

        // Then: while it waits for the endpoints row it already holds the control row (taken
        // first), so a claim skips the endpoint instead of waiting
        Poll.until(
            BOUND,
            "deletion waits for the endpoints row",
            () -> waitingOn("%FROM endpoints%FOR NO KEY UPDATE%"));
        assertThat(controlRowFree(tenant.project(), endpoint)).isFalse();
        assertThat(
                assertTimeoutPreemptively(
                    Duration.ofSeconds(2),
                    () -> deliveryStore.claimBatch(WORKER, LEASE, 16, 16, Set.of())))
            .isEmpty();
        holder.commit();
        assertThat(deletion.get(BOUND.toSeconds(), TimeUnit.SECONDS)).isNull();
      }
    } finally {
      BoundedShutdown.stopOrFail(sessions, BOUND, deletion);
    }
    assertCancelledByDeletion(tenant, queued);
  }

  @Test
  void
      givenWorkerHoldsQueuedDeliveryRow_whenDeleteEndpoint_thenRowSkippedWithoutWaitingAndSweepCancelsItLater()
          throws Exception {
    // Given: two queued deliveries; another transaction (a worker or housekeeping) holds the first
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, URL);
    UUID held = fanOut(tenant, endpoint);
    UUID free = fanOut(tenant, endpoint);
    // The connection closes before the bounded shutdown (see above), so a deletion that wrongly
    // waited cannot hang the test
    ExecutorService sessions = Executors.newSingleThreadExecutor();
    Future<?> deletion = null;
    try {
      try (Connection worker = dataSource.getConnection()) {
        worker.setAutoCommit(false);
        lockRow(
            worker,
            "SELECT id FROM deliveries WHERE project_id=? AND id=? FOR UPDATE",
            tenant.project(),
            held);

        // When: the deletion must not wait for that row
        deletion =
            sessions.submit(() -> endpointService.deleteEndpoint(endpoint, tenant.project()));
        assertThat(deletion.get(2, TimeUnit.SECONDS)).isNull();

        // Then: the held row was skipped (SKIP LOCKED), the other one cancelled
        assertThat(deliveryStore.find(tenant.project(), held).orElseThrow().status())
            .isEqualTo(DeliveryStatus.PENDING);
        assertCancelledByDeletion(tenant, free);
        worker.commit();
      }
    } finally {
      BoundedShutdown.stopOrFail(sessions, BOUND, deletion);
    }

    // When: the deleted-endpoint sweep runs after the other transaction ended
    int swept = deliveryStore.cancelQueuedDeliveriesOfDeletedEndpoints(500);

    // Then
    assertThat(swept).isEqualTo(1);
    assertCancelledByDeletion(tenant, held);
  }

  @Test
  void
      givenDeleteInOpenTransaction_whenRowsProbedFromAnotherSession_thenControlEndpointAndQueuedRowsLockedButInFlightRowsFree() {
    // Given: a queued delivery and an in-flight one with a STARTED attempt
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, URL);
    UUID inFlight = fanOut(tenant, endpoint);
    UUID queued = fanOut(tenant, endpoint);
    Delivery claimed = deliveryStore.claim(tenant.project(), inFlight, WORKER, LEASE).orElseThrow();
    DeliveryAttempt attempt =
        deliveryStore
            .startAttempt(tenant.project(), inFlight, claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();

    // When: the deletion joins an outer transaction, so its locks are still held while probed
    transactions.executeWithoutResult(status -> {
      endpointService.deleteEndpoint(endpoint, tenant.project());

      // Then: the control row, the endpoints row and the cancelled row are locked; the in-flight
      // delivery and its attempt are neither written nor locked
      assertThat(lockable("endpoint_dispatch_controls", "endpoint_id", tenant.project(), endpoint))
          .isFalse();
      assertThat(lockable("endpoints", "id", tenant.project(), endpoint)).isFalse();
      assertThat(lockable("deliveries", "id", tenant.project(), queued)).isFalse();
      assertThat(lockable("deliveries", "id", tenant.project(), inFlight)).isTrue();
      assertThat(lockable("delivery_attempts", "id", tenant.project(), attempt.id())).isTrue();
    });
  }

  @Test
  void
      givenReplayHoldsEndpointRowShared_whenDeleteEndpoint_thenDeleteWaitsAndCancelsTheReplayedCycle()
          throws Exception {
    // Given: session A is a replay that has opened cycle 1 of a dead letter and holds the endpoints
    // row FOR SHARE and the delivery row until it commits
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, URL);
    UUID dead = deadLettered(tenant, endpoint);
    CountDownLatch replayed = new CountDownLatch(1);
    CountDownLatch commitReplay = new CountDownLatch(1);
    ExecutorService sessions = Executors.newFixedThreadPool(2);
    Future<ReplayResult> replay = null;
    Future<?> deletion = null;
    try {
      try {
        replay =
            sessions.submit(() ->
                transactions.execute(status -> {
                  ReplayResult result =
                      deliveryStore.replay(
                          tenant.project(),
                          dead,
                          new ApiKeyActor(tenant.apiKey()),
                          "replay-then-delete",
                          "b".repeat(64),
                          "manual-replay",
                          policies.current());
                  replayed.countDown();
                  await(commitReplay);
                  return result;
                }));
        assertThat(replayed.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();

        // When: session B deletes the endpoint
        deletion =
            sessions.submit(() -> endpointService.deleteEndpoint(endpoint, tenant.project()));

        // Then: B holds the control row and waits for the endpoints row; it never waits for the
        // delivery row first
        Poll.until(
            BOUND,
            "deletion waits for the endpoints row",
            () -> waitingOn("%FROM endpoints%FOR NO KEY UPDATE%"));
        assertThat(controlRowFree(tenant.project(), endpoint)).isFalse();

        // When: A commits
        commitReplay.countDown();
        assertThat(replay.get(BOUND.toSeconds(), TimeUnit.SECONDS).replayed()).isTrue();

        // Then: B completes and cancels the replayed cycle
        assertThat(deletion.get(BOUND.toSeconds(), TimeUnit.SECONDS)).isNull();
      } finally {
        commitReplay.countDown();
      }
    } finally {
      BoundedShutdown.stopOrFail(sessions, BOUND, replay, deletion);
    }
    assertThat(deliveryStore.find(tenant.project(), dead).orElseThrow().cycleNumber()).isEqualTo(1);
    assertCancelledByDeletion(tenant, dead);
  }

  @Test
  void givenDeleteHoldsEndpointRow_whenReplay_thenReplayWaitsAndIsRejectedAsNotFound()
      throws Exception {
    // Given: session B is a deletion that holds the control row and the endpoints row
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, URL);
    UUID dead = deadLettered(tenant, endpoint);
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch proceed = new CountDownLatch(1);
    ExecutorService sessions = Executors.newFixedThreadPool(2);
    Future<?> deletion = null;
    Future<ReplayResult> replay = null;
    try {
      try {
        deletion =
            sessions.submit(() ->
                endpointService.deleteEndpoint(
                    endpoint,
                    tenant.project(),
                    () -> {
                      locked.countDown();
                      await(proceed);
                    }));
        assertThat(locked.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();

        // When: session A replays; its preflight still sees the endpoint (the deletion has not
        // committed), and its store transaction asks for the endpoints row FOR SHARE
        replay =
            sessions.submit(() ->
                replayService.replay(
                    tenant.project(),
                    dead,
                    new ApiKeyActor(tenant.apiKey()),
                    "delete-then-replay",
                    "manual-replay"));
        Poll.until(
            BOUND, "replay waits for the endpoints row", () -> waitingOn("%FOR SHARE OF e%"));

        // When: B finishes the deletion and commits
        proceed.countDown();
        assertThat(deletion.get(BOUND.toSeconds(), TimeUnit.SECONDS)).isNull();

        // Then: A re-reads the endpoint under its lock and refuses as not found
        Future<ReplayResult> replayFuture = replay;
        assertThatThrownBy(() -> replayFuture.get(BOUND.toSeconds(), TimeUnit.SECONDS))
            .hasCauseInstanceOf(DeliveryNotFoundException.class);
      } finally {
        proceed.countDown();
      }
    } finally {
      BoundedShutdown.stopOrFail(sessions, BOUND, deletion, replay);
    }
    Delivery after = deliveryStore.find(tenant.project(), dead).orElseThrow();
    assertThat(after.status()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(after.cycleNumber()).isZero();
  }

  // ==================== RACE TESTS ====================

  @Test
  void givenPatchUrlAndDeleteRace_whenRepeated_thenNoDeadlockAndEndStateConsistent(
      TestReporter reporter) throws Exception {
    int patchFirst = 0;
    for (int round = 0; round < RACE_ROUNDS; round++) {
      // Given: a fresh endpoint with two queued deliveries
      Tenant tenant = seedTenant();
      String oldUrl = raceUrl("patch-old", round);
      String newUrl = raceUrl("patch-new", round);
      UUID endpoint = createEndpoint(tenant, oldUrl);
      List<UUID> queued = List.of(fanOut(tenant, endpoint), fanOut(tenant, endpoint));

      // When: a URL change and a deletion are released together
      AtomicInteger roles = new AtomicInteger();
      List<Outcome<String>> outcomes =
          Races.raceOutcomes(
              2,
              () -> {
                if (roles.getAndIncrement() == 0) {
                  WebhookEndpoint patched =
                      endpointService.updateEndpoint(
                          endpoint, tenant.project(), newUrl, null, null);
                  return patched.url();
                }
                endpointService.deleteEndpoint(endpoint, tenant.project());
                return "deleted";
              });

      // Then: the deletion always succeeds; the PATCH either ran first or found no endpoint
      boolean patched = false;
      for (Outcome<String> outcome : outcomes) {
        if (outcome instanceof Outcome.Success<String> success) {
          patched |= newUrl.equals(success.value());
        } else if (outcome instanceof Outcome.Failure<String> failure
            && !(failure.error() instanceof EndpointNotFoundException)) {
          throw new AssertionError("round " + round + " racer failed", failure.error());
        }
      }
      assertThat(outcomes)
          .as("round %d: the deletion succeeded", round)
          .anySatisfy(outcome -> assertThat(outcome).isEqualTo(new Outcome.Success<>("deleted")));
      if (patched) patchFirst++;

      // Then: every queued row is cancelled at the URL the endpoint ended with
      String finalUrl = patched ? newUrl : oldUrl;
      assertThat(
              jdbc.queryForObject(
                  "SELECT url FROM endpoints WHERE project_id=? AND id=? AND deleted_at IS NOT NULL",
                  String.class,
                  tenant.project(),
                  endpoint))
          .isEqualTo(finalUrl);
      for (UUID id : queued) {
        assertCancelledByDeletion(tenant, id);
        assertThat(deliveryStore.find(tenant.project(), id).orElseThrow().destinationUrl())
            .isEqualTo(finalUrl);
      }
    }
    reporter.publishEntry(
        "patch-delete-orders",
        "patch first " + patchFirst + ", delete first " + (RACE_ROUNDS - patchFirst));
  }

  @Test
  void
      givenReplayAndDeleteRace_whenRepeated_thenNoDeadlockAndReplayedRowEndsCancelledOrReplayRejected(
          TestReporter reporter) throws Exception {
    int replayedFirst = 0;
    for (int round = 0; round < RACE_ROUNDS; round++) {
      // Given: a fresh tenant (its own replay quota) with a dead-lettered delivery
      Tenant tenant = seedTenant();
      UUID endpoint = createEndpoint(tenant, raceUrl("replay", round));
      UUID dead = deadLettered(tenant, endpoint);
      String key = "replay-delete-" + round;

      // When: a replay and a deletion are released together
      AtomicInteger roles = new AtomicInteger();
      List<Outcome<Boolean>> outcomes =
          Races.raceOutcomes(
              2,
              () -> {
                if (roles.getAndIncrement() == 0) {
                  ReplayResult result =
                      replayService.replay(
                          tenant.project(),
                          dead,
                          new ApiKeyActor(tenant.apiKey()),
                          key,
                          "manual-replay");
                  return result.replayed();
                }
                endpointService.deleteEndpoint(endpoint, tenant.project());
                return false;
              });

      // Then: the deletion always succeeds; the replay either opened cycle 1 first or was refused
      // because the endpoint is gone
      int successes = 0;
      boolean replayed = false;
      for (Outcome<Boolean> outcome : outcomes) {
        if (outcome instanceof Outcome.Success<Boolean> success) {
          successes++;
          replayed |= success.value();
        } else if (outcome instanceof Outcome.Failure<Boolean> failure
            && !(failure.error() instanceof DeliveryNotFoundException)) {
          throw new AssertionError("round " + round + " racer failed", failure.error());
        }
      }
      assertThat(successes).as("round %d successes", round).isBetween(1, 2);
      Delivery after = deliveryStore.find(tenant.project(), dead).orElseThrow();
      if (replayed) {
        replayedFirst++;
        assertThat(after.cycleNumber()).isEqualTo(1);
        assertCancelledByDeletion(tenant, dead);
        assertThat(currentCycleStatus(tenant, dead)).isEqualTo("CANCELLED");
      } else {
        assertThat(successes).isEqualTo(1);
        assertThat(after.status()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
        assertThat(after.cycleNumber()).isZero();
        assertThat(
                jdbc.queryForObject(
                    "SELECT count(*) FROM delivery_replay_audit_events WHERE project_id=? AND delivery_id=?",
                    Integer.class,
                    tenant.project(),
                    dead))
            .isZero();
      }
    }
    reporter.publishEntry(
        "replay-delete-orders",
        "replay first " + replayedFirst + ", delete first " + (RACE_ROUNDS - replayedFirst));
  }

  @Test
  void givenWorkerAndHousekeepingRacingDelete_whenRepeated_thenNoDeadlockAndQueuedWorkCancelled(
      TestReporter reporter) throws Exception {
    AtomicInteger recorded = new AtomicInteger();
    AtomicInteger released = new AtomicInteger();
    for (int round = 0; round < RACE_ROUNDS; round++) {
      // Given: an endpoint with three due deliveries, the first one mid-attempt (claimed and
      // started, as while its HTTP request runs)
      Tenant tenant = seedTenant();
      UUID endpoint = createEndpoint(tenant, raceUrl("worker", round));
      List<UUID> ids =
          List.of(fanOut(tenant, endpoint), fanOut(tenant, endpoint), fanOut(tenant, endpoint));
      Delivery inFlight =
          deliveryStore.claim(tenant.project(), ids.getFirst(), WORKER, LEASE).orElseThrow();
      DeliveryAttempt attempt =
          deliveryStore
              .startAttempt(tenant.project(), inFlight.id(), inFlight.leaseToken(), Duration.ZERO)
              .attempt()
              .orElseThrow();

      // When: the worker records the in-flight result (retryable, due again at once) and keeps
      // claiming; housekeeping runs its batches; the deletion runs; all released together, the
      // race in which PR #19's order deadlocked (audit H-07)
      AtomicInteger roles = new AtomicInteger();
      List<Outcome<Integer>> outcomes =
          Races.raceOutcomes(
              3,
              () ->
                  switch (roles.getAndIncrement()) {
                    case 0 -> {
                      if (finishRetryable(tenant, inFlight, attempt.id()))
                        recorded.incrementAndGet();
                      yield workUntilNothingClaimable(tenant, recorded, released);
                    }
                    case 1 -> {
                      deliveryStore.recoverExpiredLeases(500).rows();
                      deliveryStore.reconcileStaleDestinations(500);
                      yield deliveryStore.cancelQueuedDeliveriesOfDeletedEndpoints(500);
                    }
                    default -> {
                      endpointService.deleteEndpoint(endpoint, tenant.project());
                      yield 0;
                    }
                  });

      // Then: no racer failed, so no transaction was a deadlock loser (40P01)
      for (Outcome<Integer> outcome : outcomes) {
        if (outcome instanceof Outcome.Failure<Integer> failure) {
          throw new AssertionError("round " + round + " racer failed", failure.error());
        }
      }

      // Then: after one sweep, every delivery is cancelled, and every attempt kept its real
      // (retryable) result: none was aborted or left STARTED
      deliveryStore.cancelQueuedDeliveriesOfDeletedEndpoints(500);
      for (UUID id : ids) assertCancelledByDeletion(tenant, id);
      assertThat(
              jdbc.queryForList(
                  "SELECT DISTINCT outcome FROM delivery_attempts WHERE project_id=?",
                  String.class,
                  tenant.project()))
          .containsExactly("RETRYABLE_FAILURE");
    }
    assertThat(recorded.get()).as("attempt results recorded").isGreaterThanOrEqualTo(RACE_ROUNDS);
    reporter.publishEntry(
        "worker-race",
        "attempt results recorded " + recorded + ", claims released by preflight " + released);
  }

  // ==================== HELPERS ====================

  private record Tenant(UUID project, UUID apiKey) {}

  /** Seeds an organization, a project and an API key row (the replay actor). */
  private Tenant seedTenant() {
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID apiKey = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'deletion-lock')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "deletion-lock-" + project);
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'lock',?,?)",
        apiKey,
        project,
        apiKey.toString().replace("-", "").substring(0, 16),
        ApiKeyAuthService.sha256(apiKey.toString()));
    return new Tenant(project, apiKey);
  }

  private UUID createEndpoint(Tenant tenant, String url) {
    return endpointService.createEndpoint(tenant.project(), url, "lock order").endpoint().id();
  }

  /** Ingests a synthetic event and fans it out to {@code endpoint}; returns the delivery id. */
  private UUID fanOut(Tenant tenant, UUID endpoint) {
    UUID event = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint) VALUES (?,?,'lock.created','{}',?)",
        event,
        tenant.project(),
        "a".repeat(64));
    fanoutStore.create(tenant.project(), event, List.of(endpoint), BODY, policies.current());
    return jdbc.queryForObject(
        "SELECT id FROM deliveries WHERE project_id=? AND event_id=? AND endpoint_id=?",
        UUID.class,
        tenant.project(),
        event,
        endpoint);
  }

  /** A delivery dead-lettered by a permanent failure of its first attempt. */
  private UUID deadLettered(Tenant tenant, UUID endpoint) {
    UUID id = fanOut(tenant, endpoint);
    Delivery claimed = deliveryStore.claim(tenant.project(), id, WORKER, LEASE).orElseThrow();
    UUID attempt =
        deliveryStore
            .startAttempt(tenant.project(), id, claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow()
            .id();
    assertThat(
            deliveryStore.finishAttempt(
                tenant.project(),
                id,
                claimed.leaseToken(),
                attempt,
                AttemptOutcome.PERMANENT_FAILURE,
                404,
                3,
                "HTTP_4XX",
                null))
        .isTrue();
    return id;
  }

  /**
   * Plays the worker for {@code tenant}: claims due work, starts an attempt and records a retryable
   * result due again at once, or releases the claim as a preflight failure when the attempt cannot
   * start (the endpoint is gone), until nothing is claimable. Each step is its own transaction, as
   * in {@code DeliveryWorker}. Counts recorded results and released claims.
   */
  private int workUntilNothingClaimable(
      Tenant tenant, AtomicInteger recorded, AtomicInteger released) {
    int claims = 0;
    for (int pass = 0; pass < 10; pass++) {
      List<Delivery> claimed = deliveryStore.claimBatch(WORKER, LEASE, 16, 16, Set.of());
      if (claimed.isEmpty()) return claims;
      claims += claimed.size();
      for (Delivery delivery : claimed) {
        Optional<DeliveryAttempt> attempt =
            deliveryStore
                .startAttempt(tenant.project(), delivery.id(), delivery.leaseToken(), Duration.ZERO)
                .attempt();
        if (attempt.isEmpty()) {
          if (deliveryStore.releasePreflightFailure(
              tenant.project(),
              delivery.id(),
              delivery.leaseToken(),
              "PREFLIGHT_FAILED",
              Instant.now().plusSeconds(60))) released.incrementAndGet();
        } else if (finishRetryable(tenant, delivery, attempt.get().id())) {
          recorded.incrementAndGet();
        }
      }
    }
    return claims;
  }

  /** Records a retryable 503 for {@code claimed}'s attempt, due again at once. */
  private boolean finishRetryable(Tenant tenant, Delivery claimed, UUID attemptId) {
    return deliveryStore.finishAttempt(
        tenant.project(),
        claimed.id(),
        claimed.leaseToken(),
        attemptId,
        AttemptOutcome.RETRYABLE_FAILURE,
        503,
        1,
        "HTTP_5XX",
        Instant.now().minusSeconds(1));
  }

  private void assertCancelledByDeletion(Tenant tenant, UUID id) {
    Delivery cancelled = deliveryStore.find(tenant.project(), id).orElseThrow();
    assertThat(cancelled.status()).as("status of %s", id).isEqualTo(DeliveryStatus.CANCELLED);
    assertThat(cancelled.lastErrorCode()).isEqualTo("ENDPOINT_DELETED");
    assertThat(cancelled.terminalAt()).isNotNull();
    assertThat(currentCycleStatus(tenant, id)).isEqualTo("CANCELLED");
  }

  private String currentCycleStatus(Tenant tenant, UUID id) {
    return jdbc.queryForObject(
        """
        SELECT c.terminal_status FROM delivery_cycles c JOIN deliveries d
          ON d.project_id = c.project_id AND d.id = c.delivery_id AND d.cycle_number = c.cycle_number
        WHERE d.project_id=? AND d.id=?
        """,
        String.class,
        tenant.project(),
        id);
  }

  /** {@code https://8.8.4.53/race-<kind>-<round>}, unique per round. */
  private static String raceUrl(String kind, int round) {
    return "https://8.8.4.53/race-" + kind + "-" + round;
  }

  /** True while another backend of this database waits for a lock in a statement like this. */
  private boolean waitingOn(String queryPattern) {
    return jdbc.queryForObject(
            """
            SELECT count(*) FROM pg_stat_activity
            WHERE datname = current_database() AND pid <> pg_backend_pid()
              AND wait_event_type = 'Lock' AND query LIKE ? AND query NOT LIKE '%SKIP LOCKED%'
            """,
            Integer.class, queryPattern)
        == 1;
  }

  /** True when no other transaction holds the endpoint's control row (a probe that skips it). */
  private boolean controlRowFree(UUID project, UUID endpoint) {
    return jdbc.queryForObject(
            """
            SELECT count(*) FROM (
              SELECT 1 FROM endpoint_dispatch_controls
              WHERE project_id=? AND endpoint_id=? FOR UPDATE SKIP LOCKED) probe
            """,
            Integer.class,
            project,
            endpoint)
        == 1;
  }

  /** True when no other transaction holds the endpoints row (a probe that skips it). */
  private boolean endpointRowFree(UUID project, UUID endpoint) {
    return jdbc.queryForObject(
            """
            SELECT count(*) FROM (
              SELECT 1 FROM endpoints WHERE project_id=? AND id=? FOR NO KEY UPDATE SKIP LOCKED) probe
            """,
            Integer.class,
            project,
            endpoint)
        == 1;
  }

  /**
   * Whether a separate session can lock one row of {@code table} at once ({@code FOR UPDATE
   * NOWAIT}). The probe uses its own pooled connection, never the caller's transaction, and its
   * lock ends with its auto-committed statement.
   */
  private boolean lockable(String table, String idColumn, UUID project, UUID id) {
    String sql =
        "SELECT 1 FROM " + table + " WHERE project_id=? AND " + idColumn + "=? FOR UPDATE NOWAIT";
    try (Connection probe = dataSource.getConnection()) {
      probe.setAutoCommit(true);
      lockRow(probe, sql, project, id);
      return true;
    } catch (SQLException failure) {
      if (LOCK_NOT_AVAILABLE.equals(failure.getSQLState())) return false;
      throw new IllegalStateException("Lock probe failed", failure);
    }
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

  /** Waits for {@code latch}, at most ten seconds; a test thread never blocks unbounded. */
  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("latch timed out");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", interrupted);
    }
  }
}
