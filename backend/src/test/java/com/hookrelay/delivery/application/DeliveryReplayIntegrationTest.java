package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.auth.ApiKeyActor;
import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.auth.UserActor;
import com.hookrelay.delivery.api.ReplayRequest;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryAttempt;
import com.hookrelay.delivery.domain.DeliveryPolicy;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.domain.ReplayResult;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.application.EndpointService;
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
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Manual replay through the Spring {@link DeliveryReplayService} and {@link DeliveryStore} beans on
 * real PostgreSQL (remediation step R4.3, ADR-020), so the transaction semantics under test are the
 * application's own (audit M-27): a new cycle with the current policy and URL, per-delivery key
 * scope, repeat versus conflict decided under the row lock, one audit row per replay, the lock
 * order, tenant isolation and the replay quota.
 */
class DeliveryReplayIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String OLD_URL = "https://8.8.4.40/replay-old";
  private static final String NEW_URL = "https://8.8.4.41/replay-new";
  private static final String OTHER_URL = "https://8.8.4.42/replay-other";
  private static final Duration LEASE = Duration.ofSeconds(60);
  private static final String WORKER = "replay-worker";
  private static final String KEY = "replay-key-1";
  private static final String DEFAULT_REASON = ReplayRequest.DEFAULT_REASON;
  private static final byte[] BODY = "{\"data\":{}}".getBytes(StandardCharsets.UTF_8);
  private static final String LOCK_NOT_AVAILABLE = "55P03";

  @Autowired private JdbcTemplate jdbc;
  @Autowired private DeliveryReplayService replayService;
  @Autowired private DeliveryStore deliveryStore;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private EndpointService endpointService;
  @Autowired private DeliveryPolicyProvider policies;
  @Autowired private TransactionTemplate transactions;
  @Autowired private DataSource dataSource;

  @AfterEach
  void removeTenants() {
    jdbc.execute("TRUNCATE organizations CASCADE");
  }

  @AfterEach
  void removeUsers() {
    jdbc.execute("TRUNCATE users CASCADE");
  }

  // ==================== NEW CYCLE TESTS ====================

  @Test
  void givenDeadLetteredDelivery_whenReplay_thenCycleNPlusOnePendingWithCurrentPolicyAndUrl() {
    // Given: three failed attempts under an older policy; the endpoint URL changed afterwards,
    // which a terminal delivery does not follow (ADR-019)
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, OLD_URL);
    UUID dead = deadLettered(tenant, endpoint, 3);
    useOlderPolicyForCycleZero(tenant, dead);
    endpointService.updateEndpoint(endpoint, tenant.project(), NEW_URL, null, null);
    assertThat(column(tenant, dead, "destination_url")).isEqualTo(OLD_URL);
    List<Map<String, Object>> attemptsBefore = attemptRows(tenant, dead);
    Map<String, Object> cycleZeroBefore = cycleRow(tenant, dead, 0);
    DeliveryPolicy policy = policies.current();

    // When: replayed without a body
    ReplayResult result = replay(tenant, dead, KEY, DEFAULT_REASON);

    // Then: cycle 1 is open and due now, with the provider's policy and the current URL
    assertThat(result.replayed()).isTrue();
    assertThat(result.cycleNumber()).isEqualTo(1);
    Delivery replayed = deliveryStore.find(tenant.project(), dead).orElseThrow();
    assertThat(replayed.status()).isEqualTo(DeliveryStatus.PENDING);
    assertThat(replayed.cycleNumber()).isEqualTo(1);
    assertThat(replayed.cycleAttemptCount()).isZero();
    assertThat(replayed.attemptCount()).isEqualTo(3);
    assertThat(replayed.policyVersion()).isEqualTo(policy.version()).isNotEqualTo("v1");
    assertThat(replayed.maxAttempts()).isEqualTo(policy.maxAttempts()).isNotEqualTo(5);
    assertThat(replayed.destinationUrl()).isEqualTo(NEW_URL);
    assertThat(replayed.lastErrorCode()).isNull();
    assertThat(replayed.terminalAt()).isNull();
    assertThat(replayed.leaseToken()).isNull();
    assertThat(replayed.cycleStartedAt()).isEqualTo(result.replayedAt());
    assertThat(replayed.nextAttemptAt()).isEqualTo(result.replayedAt());
    assertThat(replayed.cycleDeadline())
        .isEqualTo(result.replayedAt().plus(policy.horizon()))
        .isBeforeOrEqualTo(eventCreatedAt(tenant, dead).plus(Duration.ofDays(30)));
    // Then: the history is untouched
    assertThat(attemptRows(tenant, dead)).isEqualTo(attemptsBefore);
    assertThat(cycleRow(tenant, dead, 0)).isEqualTo(cycleZeroBefore);
    assertThat(cycleZeroBefore.get("terminal_status")).isEqualTo("DEAD_LETTERED");
    // Then: cycle 1 records the replay; exactly one audit row
    Map<String, Object> cycleOne = cycleRow(tenant, dead, 1);
    assertThat(cycleOne.get("reason")).isEqualTo(DEFAULT_REASON);
    assertThat(cycleOne.get("replay_key")).isEqualTo(KEY);
    assertThat(cycleOne.get("replay_fingerprint"))
        .isEqualTo(DeliveryReplayService.fingerprint(tenant.project(), dead, DEFAULT_REASON));
    assertThat(cycleOne.get("actor_api_key_id")).isEqualTo(tenant.apiKey());
    assertThat(cycleOne.get("policy_version")).isEqualTo(policy.version());
    assertThat(cycleOne.get("max_attempts")).isEqualTo(policy.maxAttempts());
    assertThat(cycleOne.get("terminal_status")).isNull();
    assertThat(instant(cycleOne.get("started_at"))).isEqualTo(result.replayedAt());
    assertThat(instant(cycleOne.get("deadline"))).isEqualTo(replayed.cycleDeadline());
    List<Map<String, Object>> audit = auditRows(tenant, dead);
    assertThat(audit).hasSize(1);
    assertThat(audit.getFirst())
        .containsEntry("previous_cycle_number", 0)
        .containsEntry("new_cycle_number", 1)
        .containsEntry("actor_api_key_id", tenant.apiKey())
        .containsEntry("replay_fingerprint", cycleOne.get("replay_fingerprint"))
        .containsEntry("action", "REPLAYED");
    assertThat(instant(audit.getFirst().get("created_at"))).isEqualTo(result.replayedAt());
  }

  @Test
  void givenReasonSupplied_whenReplay_thenCycleReasonPersisted() {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant, createEndpoint(tenant, OLD_URL), 1);

    // When
    replay(tenant, dead, KEY, "ops-ticket-4711");

    // Then: the reason is stored verbatim and is part of the fingerprint
    Map<String, Object> cycleOne = cycleRow(tenant, dead, 1);
    assertThat(cycleOne.get("reason")).isEqualTo("ops-ticket-4711");
    assertThat(cycleOne.get("replay_fingerprint"))
        .isEqualTo(DeliveryReplayService.fingerprint(tenant.project(), dead, "ops-ticket-4711"))
        .isNotEqualTo(DeliveryReplayService.fingerprint(tenant.project(), dead, DEFAULT_REASON));
  }

  @Test
  void givenEventNearRetentionEnd_whenReplay_thenDeadlineCappedAtRetentionEnd() {
    // Given: the event was accepted 29.5 days ago, so 24 h would cross its 30-day retention end
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant, createEndpoint(tenant, OLD_URL), 1);
    ageEvent(tenant, dead, Duration.ofHours(708));

    // When
    ReplayResult result = replay(tenant, dead, KEY, DEFAULT_REASON);

    // Then: the deadline is exactly the retention end, earlier than start + horizon
    Instant retentionEnd = eventCreatedAt(tenant, dead).plus(Duration.ofDays(30));
    Delivery replayed = deliveryStore.find(tenant.project(), dead).orElseThrow();
    assertThat(replayed.cycleDeadline())
        .isEqualTo(retentionEnd)
        .isBefore(result.replayedAt().plus(policies.current().horizon()));
    assertThat(instant(cycleRow(tenant, dead, 1).get("deadline"))).isEqualTo(retentionEnd);
  }

  @Test
  void givenEventOlderThanRetention_whenReplay_thenInvalidDeliveryStateAndNoCycle() {
    // Given: the event was accepted 31 days ago
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant, createEndpoint(tenant, OLD_URL), 1);
    ageEvent(tenant, dead, Duration.ofDays(31));

    // When / Then
    assertThatThrownBy(() -> replay(tenant, dead, KEY, DEFAULT_REASON))
        .isInstanceOf(InvalidDeliveryStateException.class)
        .hasMessageContaining("retention");
    assertNotReplayed(tenant, dead);
  }

  @ParameterizedTest(name = "{0} canonical bytes")
  @ValueSource(ints = {2000, 2001, 2048})
  void givenEndpointUrlUpToTheEndpointLimit_whenReplay_thenNewCycleTargetsThatUrl(
      int canonicalBytes) {
    // Given: the endpoint now has a URL of up to the 2,048 canonical bytes an endpoint and, since
    // V15, a delivery row admit; the dead letter keeps its old URL
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, OLD_URL);
    UUID dead = deadLettered(tenant, endpoint, 1);
    String prefix = "https://8.8.4.43/";
    String longUrl = prefix + "a".repeat(canonicalBytes - prefix.length());
    endpointService.updateEndpoint(endpoint, tenant.project(), longUrl, null, null);
    assertThat(column(tenant, dead, "destination_url")).isEqualTo(OLD_URL);

    // When
    ReplayResult result = replay(tenant, dead, KEY, DEFAULT_REASON);

    // Then: cycle 1 is open and sends to the endpoint's current URL
    assertThat(result.replayed()).isTrue();
    assertThat(result.cycleNumber()).isEqualTo(1);
    Delivery replayed = deliveryStore.find(tenant.project(), dead).orElseThrow();
    assertThat(replayed.status()).isEqualTo(DeliveryStatus.PENDING);
    assertThat(replayed.destinationUrl()).isEqualTo(longUrl);
  }

  // ==================== IDEMPOTENCY TESTS ====================

  @Test
  void
      givenSameKeySameDelivery_whenReplayTwice_thenSecondIsIdempotentRepeatWithReplayedFalseAndSameStartedAt() {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant, createEndpoint(tenant, OLD_URL), 1);
    ReplayResult first = replay(tenant, dead, KEY, DEFAULT_REASON);
    Map<String, Object> rowAfterFirst = deliveryRow(tenant, dead);

    // When
    ReplayResult second = replay(tenant, dead, KEY, DEFAULT_REASON);

    // Then: the same cycle and start, nothing written
    assertThat(first.replayed()).isTrue();
    assertThat(second.replayed()).isFalse();
    assertThat(second.cycleNumber()).isEqualTo(first.cycleNumber()).isEqualTo(1);
    assertThat(second.replayedAt()).isEqualTo(first.replayedAt());
    assertThat(second.deliveryId()).isEqualTo(dead);
    assertThat(deliveryRow(tenant, dead)).isEqualTo(rowAfterFirst);
    assertThat(cycleCount(tenant, dead)).isEqualTo(2);
    assertThat(auditRows(tenant, dead)).hasSize(1);
  }

  @Test
  void givenSameKeyOnTwoDifferentDeliveries_whenReplayBoth_thenBothReplayed() {
    // Given: two dead letters of one project
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, OLD_URL);
    UUID first = deadLettered(tenant, endpoint, 1);
    UUID second = deadLettered(tenant, endpoint, 1);

    // When: the client reuses one Idempotency-Key per delivery
    ReplayResult firstResult = replay(tenant, first, KEY, DEFAULT_REASON);
    ReplayResult secondResult = replay(tenant, second, KEY, DEFAULT_REASON);

    // Then: the key is scoped to the delivery, so both open their own cycle 1
    assertThat(firstResult.replayed()).isTrue();
    assertThat(secondResult.replayed()).isTrue();
    assertThat(secondResult.cycleNumber()).isEqualTo(1);
    for (UUID id : List.of(first, second)) {
      assertThat(deliveryStore.find(tenant.project(), id).orElseThrow().status())
          .isEqualTo(DeliveryStatus.PENDING);
      assertThat(cycleCount(tenant, id)).isEqualTo(2);
      assertThat(auditRows(tenant, id)).hasSize(1);
    }
  }

  @Test
  void givenSameKeyDifferentFingerprint_whenStoreReplay_thenReplayKeyConflictAndNoNewCycle() {
    // Given: a replay with KEY already opened cycle 1
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant, createEndpoint(tenant, OLD_URL), 1);
    replay(tenant, dead, KEY, DEFAULT_REASON);
    Map<String, Object> rowBefore = deliveryRow(tenant, dead);

    // When / Then: the store sees the key with another fingerprint under the row lock
    assertThatThrownBy(() ->
            deliveryStore.replay(
                tenant.project(),
                dead,
                new ApiKeyActor(tenant.apiKey()),
                KEY,
                "f".repeat(64),
                DEFAULT_REASON,
                policies.current()))
        .isInstanceOf(ReplayKeyConflictException.class);
    assertThat(deliveryRow(tenant, dead)).isEqualTo(rowBefore);
    assertThat(cycleCount(tenant, dead)).isEqualTo(2);
    assertThat(auditRows(tenant, dead)).hasSize(1);
  }

  @Test
  void givenSameKeyDifferentReason_whenReplayTwice_thenReplayKeyConflictAndNoNewCycle() {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant, createEndpoint(tenant, OLD_URL), 1);
    replay(tenant, dead, KEY, "ops-ticket-1");

    // When / Then
    assertThatThrownBy(() -> replay(tenant, dead, KEY, "ops-ticket-2"))
        .isInstanceOf(ReplayKeyConflictException.class);
    assertThat(cycleCount(tenant, dead)).isEqualTo(2);
    assertThat(auditRows(tenant, dead)).hasSize(1);
    assertThat(cycleRow(tenant, dead, 1).get("reason")).isEqualTo("ops-ticket-1");
  }

  // ==================== CONCURRENCY TESTS ====================

  @Test
  void
      givenEightConcurrentReplaysWithSameKey_whenRaced_thenOneCycleOneAuditRowAndConsistentResponses()
          throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant, createEndpoint(tenant, OLD_URL), 1);

    // When: eight requests with one key released together; any exception fails the race
    List<ReplayResult> results = Races.race(8, () -> replay(tenant, dead, KEY, DEFAULT_REASON));

    // Then: one opened the cycle, seven are repeats of it
    assertThat(results).hasSize(8);
    assertThat(results).filteredOn(ReplayResult::replayed).hasSize(1);
    assertThat(results).filteredOn(result -> !result.replayed()).hasSize(7);
    assertThat(results).extracting(ReplayResult::cycleNumber).containsOnly(1);
    assertThat(results)
        .extracting(ReplayResult::replayedAt)
        .containsOnly(results.getFirst().replayedAt());
    assertThat(cycleCount(tenant, dead)).isEqualTo(2);
    assertThat(auditRows(tenant, dead)).hasSize(1);
  }

  @Test
  void givenEightConcurrentReplaysWithDistinctKeys_whenRaced_thenOneSucceedsAndOthersConflict409()
      throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant, createEndpoint(tenant, OLD_URL), 1);
    AtomicInteger keys = new AtomicInteger();

    // When: eight requests, each with its own key
    List<Outcome<ReplayResult>> outcomes =
        Races.raceOutcomes(
            8, () -> replay(tenant, dead, "race-" + keys.incrementAndGet(), DEFAULT_REASON));

    // Then: the first opens cycle 1; the others find the delivery no longer dead-lettered (409)
    assertThat(outcomes).filteredOn(Outcome.Success.class::isInstance).hasSize(1);
    assertThat(outcomes)
        .filteredOn(Outcome.Failure.class::isInstance)
        .hasSize(7)
        .allSatisfy(outcome ->
            assertThat(((Outcome.Failure<ReplayResult>) outcome).error())
                .isInstanceOf(InvalidDeliveryStateException.class)
                .hasMessage("Only a dead-lettered delivery can be replayed"));
    assertThat(deliveryStore.find(tenant.project(), dead).orElseThrow().status())
        .isEqualTo(DeliveryStatus.PENDING);
    assertThat(cycleCount(tenant, dead)).isEqualTo(2);
    assertThat(auditRows(tenant, dead)).hasSize(1);
  }

  // ==================== ELIGIBILITY TESTS ====================

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = DeliveryStatus.class,
      names = {"PENDING", "RETRY_SCHEDULED", "IN_PROGRESS", "DELIVERED", "CANCELLED"})
  void givenNonDeadLetteredDelivery_whenReplay_thenInvalidDeliveryState(DeliveryStatus status) {
    // Given
    Tenant tenant = seedTenant();
    UUID id = deliveryIn(tenant, createEndpoint(tenant, OLD_URL), status);
    Map<String, Object> rowBefore = deliveryRow(tenant, id);

    // When / Then
    assertThatThrownBy(() -> replay(tenant, id, KEY, DEFAULT_REASON))
        .isInstanceOf(InvalidDeliveryStateException.class)
        .hasMessage("Only a dead-lettered delivery can be replayed");
    assertThat(deliveryRow(tenant, id)).isEqualTo(rowBefore);
    assertThat(cycleCount(tenant, id)).isEqualTo(1);
    assertThat(auditRows(tenant, id)).isEmpty();
  }

  @Test
  void givenDeletedEndpoint_whenReplay_thenNotFound() {
    // Given
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, OLD_URL);
    UUID dead = deadLettered(tenant, endpoint, 1);
    endpointService.deleteEndpoint(endpoint, tenant.project());

    // When / Then: through the service and directly at the store, which re-checks under its lock
    assertThatThrownBy(() -> replay(tenant, dead, KEY, DEFAULT_REASON))
        .isInstanceOf(DeliveryNotFoundException.class)
        .hasMessage("Delivery not found");
    assertThatThrownBy(() -> storeReplay(tenant, dead, KEY))
        .isInstanceOf(DeliveryNotFoundException.class);
    assertNotReplayed(tenant, dead);
  }

  @Test
  void givenDisabledEndpoint_whenReplay_thenEndpointDisabled() {
    // Given
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, OLD_URL);
    UUID dead = deadLettered(tenant, endpoint, 1);
    endpointService.disableEndpoint(endpoint, tenant.project());

    // When / Then
    assertThatThrownBy(() -> replay(tenant, dead, KEY, DEFAULT_REASON))
        .isInstanceOf(EndpointDisabledException.class);
    assertThatThrownBy(() -> storeReplay(tenant, dead, KEY))
        .isInstanceOf(EndpointDisabledException.class);
    assertNotReplayed(tenant, dead);
  }

  @Test
  void givenCrossTenantDelivery_whenReplay_thenNotFound() {
    // Given: project B knows the id of project A's dead letter
    Tenant owner = seedTenant();
    Tenant intruder = seedTenant();
    UUID dead = deadLettered(owner, createEndpoint(owner, OLD_URL), 1);
    createEndpoint(intruder, OLD_URL);
    Map<String, Object> rowBefore = deliveryRow(owner, dead);

    // When / Then: unknown in B's scope at the service and at the store; A's delivery untouched
    assertThatThrownBy(() -> replay(intruder, dead, KEY, DEFAULT_REASON))
        .isInstanceOf(DeliveryNotFoundException.class)
        .hasMessage("Delivery not found");
    assertThatThrownBy(() -> storeReplay(intruder, dead, KEY))
        .isInstanceOf(DeliveryNotFoundException.class);
    assertThatThrownBy(() -> replay(intruder, UUID.randomUUID(), KEY, DEFAULT_REASON))
        .isInstanceOf(DeliveryNotFoundException.class);
    assertThat(deliveryRow(owner, dead)).isEqualTo(rowBefore);
    assertNotReplayed(owner, dead);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM project_replay_limits WHERE project_id=?",
                Integer.class,
                intruder.project()))
        .as("a request refused in preflight is not charged to the quota")
        .isZero();
  }

  // ==================== LOCK ORDER TESTS ====================

  @Test
  void
      givenEndpointRowLockedByConcurrentDisable_whenReplay_thenWaitsWithoutDeliveryLockAndSeesDisable()
          throws Exception {
    // Given: a dead letter; another session holds the endpoint row, as a disable or delete would
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, OLD_URL);
    UUID dead = deadLettered(tenant, endpoint, 1);
    // The session closes (rolling back and releasing its lock) before the finally block stops the
    // replayer with a bounded wait, so a failed assertion can neither hang the test on a replay
    // blocked behind the lock nor on an unbounded ExecutorService.close()
    ExecutorService replayer =
        Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory());
    List<Future<?>> started = new ArrayList<>();
    try (Connection holder = dataSource.getConnection()) {
      holder.setAutoCommit(false);
      execute(
          holder,
          "SELECT id FROM endpoints WHERE project_id=? AND id=? FOR NO KEY UPDATE",
          tenant.project(),
          endpoint);

      // When: the replay passes its unlocked preflight and waits for the endpoint row
      Future<ReplayResult> replay =
          replayer.submit(() -> replay(tenant, dead, KEY, DEFAULT_REASON));
      started.add(replay);
      Poll.until(
          Duration.ofSeconds(5),
          "replay waits for the endpoint row lock",
          this::replayWaitsForEndpointLock);

      // Then: while it waits it holds no lock on the delivery row (endpoint first, then delivery)
      assertThat(replay).isNotDone();
      assertThat(deliveryRowUnlocked(tenant, dead)).isTrue();

      // When: the other session disables the endpoint and commits
      execute(
          holder,
          "UPDATE endpoints SET enabled = false WHERE project_id=? AND id=?",
          tenant.project(),
          endpoint);
      holder.commit();

      // Then: the replay re-reads the endpoint under its lock and refuses
      assertThatThrownBy(() -> replay.get(5, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(EndpointDisabledException.class);
    } finally {
      BoundedShutdown.stopOrFail(replayer, Duration.ofSeconds(5), started);
    }
    assertNotReplayed(tenant, dead);
  }

  @Test
  void
      givenReplayInOpenTransaction_whenLocksProbed_thenEndpointSharedDeliveryExclusiveNoControlRow() {
    // Given
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, OLD_URL);
    UUID dead = deadLettered(tenant, endpoint, 1);

    // When: the store replay joins an outer transaction, so its locks are held while probed
    transactions.executeWithoutResult(status -> {
      storeReplay(tenant, dead, KEY);

      // Then: the endpoint row is share-locked: another share lock is granted, an exclusive one is
      // not, and neither is FOR NO KEY UPDATE (the lock a bare UPDATE of the row takes), which a
      // weaker FOR KEY SHARE would admit; the delivery row is locked, and the endpoint's control
      // row is free
      assertThat(lockable("endpoints", "id", "FOR SHARE", tenant.project(), endpoint)).isTrue();
      assertThat(lockable("endpoints", "id", "FOR UPDATE", tenant.project(), endpoint)).isFalse();
      assertThat(lockable("endpoints", "id", "FOR NO KEY UPDATE", tenant.project(), endpoint))
          .isFalse();
      assertThat(lockable("deliveries", "id", "FOR KEY SHARE", tenant.project(), dead)).isFalse();
      assertThat(
              lockable(
                  "endpoint_dispatch_controls",
                  "endpoint_id",
                  "FOR UPDATE",
                  tenant.project(),
                  endpoint))
          .isTrue();
    });
    assertThat(cycleCount(tenant, dead)).isEqualTo(2);
  }

  // ==================== DISPATCH TESTS ====================

  @Test
  void givenReplayedDelivery_whenClaimed_thenInProgressWithNewUrl() {
    // Given: a dead letter replayed after its endpoint moved to a new URL
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, OLD_URL);
    UUID dead = deadLettered(tenant, endpoint, 3);
    endpointService.updateEndpoint(endpoint, tenant.project(), NEW_URL, null, null);
    replay(tenant, dead, KEY, DEFAULT_REASON);

    // When: the dispatcher's single-row claim path takes it
    Delivery claimed = deliveryStore.claim(tenant.project(), dead, WORKER, LEASE).orElseThrow();
    DeliveryAttempt attempt =
        deliveryStore
            .startAttempt(tenant.project(), dead, claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();

    // Then: it runs in cycle 1 against the new URL; lifetime attempt numbers continue
    assertThat(claimed.status()).isEqualTo(DeliveryStatus.IN_PROGRESS);
    assertThat(claimed.destinationUrl()).isEqualTo(NEW_URL);
    assertThat(claimed.cycleNumber()).isEqualTo(1);
    assertThat(attempt.cycleNumber()).isEqualTo(1);
    assertThat(attempt.attemptNumber()).isEqualTo(4);
  }

  // ==================== AUDIT TESTS ====================

  @Test
  void givenReplay_whenAuditRowInspected_thenNoSecretMaterialAndCompositeFksHold() {
    // Given: an endpoint whose plaintext secret this test knows
    Tenant tenant = seedTenant();
    var created = endpointService.createEndpoint(tenant.project(), OLD_URL, "audit endpoint");
    UUID dead = deadLettered(tenant, created.endpoint().id(), 1);

    // When
    replay(tenant, dead, KEY, "ops-ticket-audit");

    // Then: the row holds identifiers, cycle numbers and a hash only
    Map<String, Object> audit = auditRows(tenant, dead).getFirst();
    assertThat(audit.keySet())
        .containsExactlyInAnyOrder(
            "id",
            "project_id",
            "delivery_id",
            "previous_cycle_number",
            "new_cycle_number",
            "actor_api_key_id",
            "actor_user_id",
            "replay_fingerprint",
            "action",
            "created_at");
    assertThat(audit.get("actor_user_id")).isNull();
    assertThat(audit.toString())
        .doesNotContain(created.signingSecret())
        .doesNotContain("whsec_")
        .doesNotContain("ops-ticket-audit")
        .doesNotContain(KEY);
    assertThat(audit.get("replay_fingerprint").toString()).matches("[a-f0-9]{64}");
    // Then: every reference is tenant-scoped
    assertThat(constraintDefinitions("delivery_replay_audit_events"))
        .containsEntry(
            "fk_replay_audit_delivery",
            "FOREIGN KEY (project_id, delivery_id) REFERENCES deliveries(project_id, id)"
                + " ON DELETE CASCADE")
        .containsEntry(
            "fk_replay_audit_cycle",
            "FOREIGN KEY (project_id, delivery_id, new_cycle_number) REFERENCES"
                + " delivery_cycles(project_id, delivery_id, cycle_number) ON DELETE CASCADE")
        .containsEntry(
            "fk_replay_audit_actor",
            "FOREIGN KEY (project_id, actor_api_key_id) REFERENCES api_keys(project_id, id)")
        .containsEntry(
            "uq_replay_audit_cycle", "UNIQUE (project_id, delivery_id, new_cycle_number)");
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "foreign-delivery, fk_replay_audit_(delivery|cycle)",
    "foreign-actor, fk_replay_audit_actor",
    "second-row-for-cycle, uq_replay_audit_cycle"
  })
  void givenAuditRowForForeignProjectDelivery_whenInserted_thenRejectedByFk(
      String violation, String constraint) {
    // Given: project A's replayed delivery (one audit row for cycle 1) and project B's API key
    Tenant owner = seedTenant();
    Tenant other = seedTenant();
    UUID dead = deadLettered(owner, createEndpoint(owner, OLD_URL), 1);
    replay(owner, dead, KEY, DEFAULT_REASON);
    UUID project = violation.equals("foreign-delivery") ? other.project() : owner.project();
    UUID actor = violation.equals("second-row-for-cycle") ? owner.apiKey() : other.apiKey();

    // When / Then: a row naming B with A's delivery, A's delivery with B's key, or a second row
    // for the same cycle is rejected by exactly that constraint; the transaction rolls back
    assertThatThrownBy(() ->
            transactions.executeWithoutResult(status -> {
              if (!violation.equals("second-row-for-cycle")) {
                // Frees cycle 1, so only the reference under test can fail
                jdbc.update(
                    "DELETE FROM delivery_replay_audit_events WHERE project_id=? AND delivery_id=?",
                    owner.project(),
                    dead);
              }
              jdbc.update(
                  """
                  INSERT INTO delivery_replay_audit_events(id, project_id, delivery_id,
                      previous_cycle_number, new_cycle_number, actor_api_key_id,
                      replay_fingerprint, action)
                  VALUES (?,?,?,0,1,?,?,'REPLAYED')
                  """,
                  UUID.randomUUID(),
                  project,
                  dead,
                  actor,
                  "a".repeat(64));
            }))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageMatching("(?s).*\"" + constraint + "\".*");
    assertThat(auditRows(owner, dead)).hasSize(1);
  }

  // ==================== ACTOR TESTS (STEP A.5 OF docs/AUTH_PLAN.md) ====================

  @Test
  void givenUserActor_whenReplayed_thenCycleAndAuditRowNameOnlyTheUser() {
    // Given: a dead-lettered delivery and a console user (step A.6 replays through the console)
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant, createEndpoint(tenant, OLD_URL), 1);
    UUID user = seedUser();

    // When
    ReplayResult result =
        replayService.replay(tenant.project(), dead, new UserActor(user), KEY, DEFAULT_REASON);

    // Then: exactly one actor column is set on the new cycle and on its single audit row
    assertThat(result.replayed()).isTrue();
    assertThat(cycleRow(tenant, dead, 1))
        .containsEntry("actor_user_id", user)
        .containsEntry("actor_api_key_id", null);
    assertThat(auditRows(tenant, dead))
        .singleElement()
        .satisfies(audit ->
            assertThat(audit)
                .containsEntry("actor_user_id", user)
                .containsEntry("actor_api_key_id", null));
  }

  @Test
  void givenCycleOpenedByUser_whenRepeatedWithApiKey_thenOriginalCycleAndItsActorReturned() {
    // Given: a user opened cycle 1 with an Idempotency-Key
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant, createEndpoint(tenant, OLD_URL), 1);
    UUID user = seedUser();
    ReplayResult first =
        replayService.replay(tenant.project(), dead, new UserActor(user), KEY, DEFAULT_REASON);

    // When: the project's API key repeats the same key and reason
    ReplayResult repeat = replay(tenant, dead, KEY, DEFAULT_REASON);

    // Then: an idempotent repeat (ADR-020): keys are scoped to the project and delivery whoever
    // replays, so it returns the original cycle, whose actor stays the user; nothing is written
    assertThat(repeat.replayed()).isFalse();
    assertThat(repeat.cycleNumber()).isEqualTo(first.cycleNumber());
    assertThat(repeat.replayedAt()).isEqualTo(first.replayedAt());
    assertThat(cycleCount(tenant, dead)).isEqualTo(2);
    assertThat(cycleRow(tenant, dead, 1)).containsEntry("actor_user_id", user);
    assertThat(auditRows(tenant, dead)).hasSize(1);
  }

  // ==================== QUOTA TESTS ====================

  @Test
  void givenEleventhReplayWithinWindow_whenReplay_thenRateLimitedWithRetryAfter() {
    // Given: eleven dead letters; ten replays use the project's quota (10 per 60 s)
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, OLD_URL);
    List<UUID> dead = deadLetteredBatch(tenant, endpoint, 11);
    for (UUID id : dead.subList(0, 10)) {
      assertThat(replay(tenant, id, KEY, DEFAULT_REASON).replayed()).isTrue();
    }

    // When / Then
    assertThatThrownBy(() -> replay(tenant, dead.get(10), KEY, DEFAULT_REASON))
        .isInstanceOfSatisfying(
            ReplayRateLimitedException.class,
            limited -> assertThat(limited.retryAfterSeconds()).isBetween(1, 60));
    assertNotReplayed(tenant, dead.get(10));
  }

  @Test
  void givenOtherProject_whenReplay_thenQuotaIndependent() {
    // Given: project A used its whole quota
    Tenant exhausted = seedTenant();
    Tenant other = seedTenant();
    UUID endpoint = createEndpoint(exhausted, OLD_URL);
    for (UUID id : deadLetteredBatch(exhausted, endpoint, 10)) {
      replay(exhausted, id, KEY, DEFAULT_REASON);
    }
    UUID mine = deadLettered(other, createEndpoint(other, OTHER_URL), 1);

    // When
    ReplayResult result = replay(other, mine, KEY, DEFAULT_REASON);

    // Then
    assertThat(result.replayed()).isTrue();
    assertThat(
            jdbc.queryForObject(
                "SELECT requests FROM project_replay_limits WHERE project_id=?",
                Integer.class,
                other.project()))
        .isEqualTo(1);
  }

  // ==================== HELPERS ====================

  /** A project with one API key, the replay's actor. */
  /** A console user (step A.5), removed again by {@link #removeUsers}. */
  private UUID seedUser() {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO users (id, subject, email, email_normalized, email_verified)"
            + " VALUES (?, ?, 'replayer@example.com', 'replayer@example.com', true)",
        id,
        id.toString());
    return id;
  }

  private record Tenant(UUID project, UUID apiKey) {}

  private Tenant seedTenant() {
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID apiKey = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'replay')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "replay-" + project);
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'replay',?,?)",
        apiKey,
        project,
        apiKey.toString().replace("-", "").substring(0, 16),
        ApiKeyAuthService.sha256(apiKey.toString()));
    return new Tenant(project, apiKey);
  }

  private UUID createEndpoint(Tenant tenant, String url) {
    return endpointService.createEndpoint(tenant.project(), url, "replay endpoint").endpoint().id();
  }

  private ReplayResult replay(Tenant tenant, UUID id, String key, String reason) {
    return replayService.replay(
        tenant.project(), id, new ApiKeyActor(tenant.apiKey()), key, reason);
  }

  private ReplayResult storeReplay(Tenant tenant, UUID id, String key) {
    return deliveryStore.replay(
        tenant.project(),
        id,
        new ApiKeyActor(tenant.apiKey()),
        key,
        DeliveryReplayService.fingerprint(tenant.project(), id, DEFAULT_REASON),
        DEFAULT_REASON,
        policies.current());
  }

  /** Ingests a synthetic event and fans it out to {@code endpoint}; returns the delivery id. */
  private UUID fanOut(Tenant tenant, UUID endpoint) {
    UUID event = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint) VALUES (?,?,'replay.created','{}',?)",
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

  /**
   * A delivery dead-lettered through the store's own transitions after {@code attempts} attempts:
   * {@code attempts - 1} retryable failures, then a permanent one.
   */
  private UUID deadLettered(Tenant tenant, UUID endpoint, int attempts) {
    UUID id = fanOut(tenant, endpoint);
    for (int attempt = 1; attempt < attempts; attempt++) {
      finish(
          tenant,
          id,
          AttemptOutcome.RETRYABLE_FAILURE,
          503,
          "HTTP_5XX",
          Instant.now().minusSeconds(1));
    }
    finish(tenant, id, AttemptOutcome.PERMANENT_FAILURE, 404, "HTTP_4XX", null);
    assertThat(deliveryStore.find(tenant.project(), id).orElseThrow().status())
        .isEqualTo(DeliveryStatus.DEAD_LETTERED);
    return id;
  }

  private List<UUID> deadLetteredBatch(Tenant tenant, UUID endpoint, int count) {
    return IntStream.range(0, count).mapToObj(index -> deadLettered(tenant, endpoint, 1)).toList();
  }

  /** A delivery of {@code endpoint} in {@code status}, driven through the store's transitions. */
  private UUID deliveryIn(Tenant tenant, UUID endpoint, DeliveryStatus status) {
    UUID id = fanOut(tenant, endpoint);
    switch (status) {
      case PENDING -> {}
      case RETRY_SCHEDULED ->
          finish(
              tenant,
              id,
              AttemptOutcome.RETRYABLE_FAILURE,
              503,
              "HTTP_5XX",
              Instant.now().plus(Duration.ofMinutes(10)));
      case IN_PROGRESS -> deliveryStore.claim(tenant.project(), id, WORKER, LEASE).orElseThrow();
      case DELIVERED -> finish(tenant, id, AttemptOutcome.SUCCEEDED, 204, null, null);
      case CANCELLED ->
          assertThat(deliveryStore.cancel(tenant.project(), id, "TEST_CANCELLED")).isTrue();
      default -> throw new IllegalArgumentException("Unsupported status " + status);
    }
    assertThat(deliveryStore.find(tenant.project(), id).orElseThrow().status()).isEqualTo(status);
    return id;
  }

  /** Claims, starts and finishes {@code id} with the given result. */
  private void finish(
      Tenant tenant,
      UUID id,
      AttemptOutcome outcome,
      Integer httpStatus,
      String errorCode,
      Instant retryAt) {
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
                outcome,
                httpStatus,
                5L,
                errorCode,
                retryAt))
        .isTrue();
  }

  /** Gives cycle 0 the limits of an older policy, so the new cycle's limits are distinguishable. */
  private void useOlderPolicyForCycleZero(Tenant tenant, UUID id) {
    transactions.executeWithoutResult(status -> {
      jdbc.update(
          "UPDATE deliveries SET policy_version='v1', max_attempts=5 WHERE project_id=? AND id=?",
          tenant.project(),
          id);
      jdbc.update(
          """
          UPDATE delivery_cycles SET policy_version='v1', max_attempts=5
          WHERE project_id=? AND delivery_id=? AND cycle_number=0
          """,
          tenant.project(),
          id);
    });
  }

  /** Moves the delivery's event acceptance {@code age} into the past (database clock). */
  private void ageEvent(Tenant tenant, UUID id, Duration age) {
    jdbc.update(
        """
        UPDATE events SET created_at = clock_timestamp() - (? * interval '1 second')
        WHERE project_id=? AND id=(SELECT event_id FROM deliveries WHERE project_id=? AND id=?)
        """,
        age.toSeconds(),
        tenant.project(),
        tenant.project(),
        id);
  }

  private Instant eventCreatedAt(Tenant tenant, UUID id) {
    return jdbc.queryForObject(
            """
            SELECT e.created_at FROM events e JOIN deliveries d
              ON d.project_id = e.project_id AND d.event_id = e.id
            WHERE d.project_id=? AND d.id=?
            """,
            OffsetDateTime.class,
            tenant.project(),
            id)
        .toInstant();
  }

  private void assertNotReplayed(Tenant tenant, UUID id) {
    assertThat(deliveryStore.find(tenant.project(), id).orElseThrow().status())
        .isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(cycleCount(tenant, id)).isEqualTo(1);
    assertThat(auditRows(tenant, id)).isEmpty();
  }

  private String column(Tenant tenant, UUID id, String name) {
    return jdbc.queryForObject(
        "SELECT " + name + " FROM deliveries WHERE project_id=? AND id=?",
        String.class,
        tenant.project(),
        id);
  }

  private Map<String, Object> deliveryRow(Tenant tenant, UUID id) {
    return jdbc.queryForMap(
        "SELECT * FROM deliveries WHERE project_id=? AND id=?", tenant.project(), id);
  }

  private Map<String, Object> cycleRow(Tenant tenant, UUID id, int cycle) {
    return jdbc.queryForMap(
        "SELECT * FROM delivery_cycles WHERE project_id=? AND delivery_id=? AND cycle_number=?",
        tenant.project(),
        id,
        cycle);
  }

  private int cycleCount(Tenant tenant, UUID id) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM delivery_cycles WHERE project_id=? AND delivery_id=?",
        Integer.class,
        tenant.project(),
        id);
  }

  private List<Map<String, Object>> attemptRows(Tenant tenant, UUID id) {
    return jdbc.queryForList(
        "SELECT * FROM delivery_attempts WHERE project_id=? AND delivery_id=? ORDER BY attempt_number",
        tenant.project(),
        id);
  }

  private List<Map<String, Object>> auditRows(Tenant tenant, UUID id) {
    return jdbc.queryForList(
        "SELECT * FROM delivery_replay_audit_events WHERE project_id=? AND delivery_id=?",
        tenant.project(),
        id);
  }

  private Map<String, String> constraintDefinitions(String table) {
    Map<String, String> definitions = new HashMap<>();
    jdbc.query(
        """
        SELECT conname, pg_get_constraintdef(oid) AS definition FROM pg_constraint
        WHERE conrelid = ?::regclass
        """,
        rs -> {
          definitions.put(rs.getString("conname"), rs.getString("definition"));
        },
        table);
    return definitions;
  }

  private static Instant instant(Object timestamp) {
    return ((Timestamp) timestamp).toInstant();
  }

  /** True while another backend waits for a lock in the replay's endpoint statement. */
  private boolean replayWaitsForEndpointLock() {
    return jdbc.queryForObject(
            """
            SELECT count(*) FROM pg_stat_activity
            WHERE datname = current_database() AND pid <> pg_backend_pid()
              AND wait_event_type = 'Lock' AND query LIKE '%FOR SHARE OF e%'
            """,
            Integer.class)
        == 1;
  }

  /** True when no other transaction holds the delivery row (a probe that skips locked rows). */
  private boolean deliveryRowUnlocked(Tenant tenant, UUID id) {
    return jdbc.queryForObject(
            """
            SELECT count(*) FROM (
              SELECT 1 FROM deliveries WHERE project_id=? AND id=? FOR UPDATE SKIP LOCKED) probe
            """,
            Integer.class,
            tenant.project(),
            id)
        == 1;
  }

  /**
   * Whether a separate session can take {@code mode} on one row of {@code table} at once ({@code
   * NOWAIT}); the probe's own lock ends with its statement.
   */
  private boolean lockable(String table, String idColumn, String mode, UUID project, UUID id) {
    String sql =
        "SELECT 1 FROM " + table + " WHERE project_id=? AND " + idColumn + "=? " + mode + " NOWAIT";
    try (Connection probe = dataSource.getConnection()) {
      probe.setAutoCommit(true);
      execute(probe, sql, project, id);
      return true;
    } catch (SQLException failure) {
      if (LOCK_NOT_AVAILABLE.equals(failure.getSQLState())) return false;
      throw new IllegalStateException("Lock probe failed", failure);
    }
  }

  /** Runs one statement with a project id and a row id in {@code session}. */
  private static void execute(Connection session, String sql, UUID project, UUID id)
      throws SQLException {
    try (PreparedStatement statement = session.prepareStatement(sql)) {
      statement.setObject(1, project);
      statement.setObject(2, id);
      if (statement.execute()) {
        try (ResultSet rows = statement.getResultSet()) {
          assertThat(rows.next()).as("row found").isTrue();
        }
      } else {
        assertThat(statement.getUpdateCount()).as("row updated").isEqualTo(1);
      }
    }
  }
}
