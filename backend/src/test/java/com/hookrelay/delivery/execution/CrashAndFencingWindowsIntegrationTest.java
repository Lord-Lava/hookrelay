package com.hookrelay.delivery.execution;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryAttempt;
import com.hookrelay.delivery.execution.EngineInstance.ClaimedRow;
import com.hookrelay.delivery.execution.EngineInstance.Settings;
import com.hookrelay.delivery.transport.TransportResult;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.tls.RecordedRequest;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Scenarios S3 to S5 of remediation step R3.5: the crash and fencing windows of the at-least-once
 * contract (audit Appendix A scenarios 6, 7 and 8; guarantees G7 lease fencing and G16 crash
 * recovery), with two instances against one database.
 *
 * <p>Instance A plays the worker that dies: its steps are store-level calls with a 1 s lease
 * ({@code claimBatch}, {@code startAttempt}) and a real send through A's transport on one of A's
 * {@code delivery-worker-N} threads ({@link EngineInstance#sendAsWorker}). Only these store-level
 * calls use the short lease; A's dispatcher is never polled. Instance B is a healthy instance that
 * recovers the expired lease and redelivers through its dispatcher. Every wait is a bounded poll on
 * the database clock or on a receiver latch.
 */
@Tag(Tags.E2E)
class CrashAndFencingWindowsIntegrationTest extends AbstractExecutionIntegrationTest {

  private static final Logger log =
      LoggerFactory.getLogger(CrashAndFencingWindowsIntegrationTest.class);

  private static final Duration CRASHED_LEASE = Duration.ofSeconds(1);
  private static final Duration DELIVERY_BOUND = Duration.ofSeconds(5);
  private static final Duration SEND_BOUND = Duration.ofSeconds(10);

  private EngineInstance crashed;
  private EngineInstance healthy;

  @BeforeEach
  void startInstances() {
    crashed = instance("inst-a", Settings.defaults());
    healthy = instance("inst-b", Settings.defaults());
  }

  // ==================== CRASH BEFORE HTTP ====================

  @Test
  void
      givenClaimWithoutStart_whenLeaseExpiresAndOtherInstanceRecovers_thenNoAttemptConsumedAndDeliveredOnce() {
    // Given: A claims the delivery with a 1 s lease and dies before starting an attempt
    UUID tenant = scenario.project("s3");
    UUID endpoint = scenario.endpoint(tenant, "/s3/hook", ScriptedResponse.status(200));
    UUID delivery = scenario.fanOut(tenant, List.of(endpoint)).getFirst();

    try (InvariantSampler sampler = sampler(crashed, healthy)) {
      Delivery claimed = claimByCrashedInstance(delivery);

      // When: the lease expires and B runs one recovery tick
      scenario.awaitLeaseExpired(tenant, delivery);
      healthy.recoverOnce();

      // Then: rescheduled without consuming an attempt
      assertThat(healthy.recoveredLeases()).isOne();
      assertThat(scenario.status(tenant, delivery)).isEqualTo("RETRY_SCHEDULED");
      assertThat(scenario.lastErrorCode(tenant, delivery)).isEqualTo("LEASE_EXPIRED");
      assertThat(scenario.attempts(tenant, delivery)).isEmpty();
      assertThat(receiver.requests()).isEmpty();

      // When: B polls once the delivery is due
      scenario.awaitDue(tenant, delivery);
      healthy.pollOnce();

      // Then: B delivers it on the first attempt
      scenario.awaitStatus(tenant, delivery, "DELIVERED", DELIVERY_BOUND);
      assertThat(scenario.attempts(tenant, delivery)).containsExactly("SUCCEEDED/-");
      assertThat(attemptTokens(tenant, delivery))
          .containsExactly(healthyClaimToken(delivery))
          .doesNotContain(claimed.leaseToken());
      log.info("R3.5 S3 summary: requests={} {}", receiver.requests().size(), sampler.summary());
    }
    assertThat(attemptCount(tenant, delivery)).isOne();
    assertThat(receiver.requests()).hasSize(1);
    Map<String, Long> seen = assertEndOfScenarioInvariants(true, crashed, healthy);
    assertThat(seen).containsExactly(Map.entry(delivery.toString(), 1L));
  }

  // ==================== CRASH AFTER HTTP ====================

  @Test
  void
      givenCrashAfterHttpBeforeFinish_whenOtherInstanceRecoversAndRedelivers_thenExactlyOneDuplicateAndUnknownAttemptRecorded()
          throws Exception {
    // Given: A claims with a 1 s lease, starts the attempt, sends, gets 200 and dies before
    // recording the result
    UUID tenant = scenario.project("s4");
    UUID endpoint = scenario.endpoint(tenant, "/s4/hook", ScriptedResponse.status(200));
    UUID delivery = scenario.fanOut(tenant, List.of(endpoint)).getFirst();

    try (InvariantSampler sampler = sampler(crashed, healthy)) {
      Delivery claimed = claimByCrashedInstance(delivery);
      crashed
          .store()
          .startAttempt(tenant, delivery, claimed.leaseToken(), Duration.ZERO)
          .attempt()
          .orElseThrow();
      TransportResult sent =
          crashed.sendAsWorker(claimed).get(SEND_BOUND.toMillis(), TimeUnit.MILLISECONDS);
      assertThat(sent.statusCode()).isEqualTo(200);

      // When: the lease expires and B recovers
      scenario.awaitLeaseExpired(tenant, delivery);
      healthy.recoverOnce();

      // Then: the unfinished attempt is UNKNOWN and the delivery is due again
      assertThat(healthy.recoveredLeases()).isOne();
      assertThat(scenario.attempts(tenant, delivery)).containsExactly("UNKNOWN/LEASE_EXPIRED");
      assertThat(scenario.status(tenant, delivery)).isEqualTo("RETRY_SCHEDULED");
      assertThat(scenario.lastErrorCode(tenant, delivery)).isEqualTo("LEASE_EXPIRED");

      // When: B polls once the delivery is due
      scenario.awaitDue(tenant, delivery);
      healthy.pollOnce();

      // Then: B delivers it again; the receiver has now seen it twice
      scenario.awaitStatus(tenant, delivery, "DELIVERED", DELIVERY_BOUND);
      log.info("R3.5 S4 summary: requests={} {}", receiver.requests().size(), sampler.summary());
    }
    assertThat(scenario.attempts(tenant, delivery))
        .containsExactly("UNKNOWN/LEASE_EXPIRED", "SUCCEEDED/-");
    assertThat(attemptCount(tenant, delivery)).isEqualTo(2);
    assertThat(receiver.requests())
        .hasSize(2)
        .extracting(request -> request.firstHeader("webhook-id").orElseThrow())
        .containsOnly(delivery.toString());
    Map<String, Long> seen = assertEndOfScenarioInvariants(true, crashed, healthy);
    assertThat(seen).containsExactly(Map.entry(delivery.toString(), 2L));
    assertThat(crashed.recordedSendThreads()).hasSize(1);
  }

  // ==================== LEASE EXPIRY DURING A REQUEST ====================

  @Test
  void
      givenLeaseExpiredDuringBlockedRequest_whenStaleWorkerFinishes_thenResultFencedAndSecondInstanceOutcomeKept()
          throws Exception {
    // Given: A's request is held by the receiver; the next request on the path is answered at once
    CountDownLatch releaseStaleRequest = gate();
    UUID tenant = scenario.project("s5");
    UUID endpoint = scenario.endpoint(tenant, "/s5/hook", ScriptedResponse.status(200));
    receiver
        .script("/s5/hook")
        .enqueue(ScriptedResponse.status(200).heldUntil(releaseStaleRequest));
    UUID delivery = scenario.fanOut(tenant, List.of(endpoint)).getFirst();

    boolean staleFinish;
    try (InvariantSampler sampler = sampler(crashed, healthy)) {
      Delivery claimed = claimByCrashedInstance(delivery);
      DeliveryAttempt started =
          crashed
              .store()
              .startAttempt(tenant, delivery, claimed.leaseToken(), Duration.ZERO)
              .attempt()
              .orElseThrow();
      CompletableFuture<TransportResult> staleSend = crashed.sendAsWorker(claimed);
      List<RecordedRequest> held = receiver.awaitRequests(1, SEND_BOUND);
      assertThat(staleSend).isNotDone();

      // When: A's lease expires while its request is held, and B recovers and delivers
      scenario.awaitLeaseExpired(tenant, delivery);
      healthy.recoverOnce();
      assertThat(scenario.attempts(tenant, delivery)).containsExactly("UNKNOWN/LEASE_EXPIRED");
      scenario.awaitDue(tenant, delivery);
      healthy.pollOnce();
      scenario.awaitStatus(tenant, delivery, "DELIVERED", DELIVERY_BOUND);

      // When: A's request is answered and A reports its result with its stale lease token
      releaseStaleRequest.countDown();
      TransportResult late = staleSend.get(SEND_BOUND.toMillis(), TimeUnit.MILLISECONDS);
      staleFinish =
          crashed
              .store()
              .finishAttempt(
                  tenant,
                  delivery,
                  claimed.leaseToken(),
                  started.id(),
                  AttemptOutcome.SUCCEEDED,
                  late.statusCode(),
                  late.durationMs() == null ? 0L : late.durationMs(),
                  null,
                  null);
      log.info(
          "R3.5 S5 summary: heldRequests={} staleFinish={} requests={} {}",
          held.size(),
          staleFinish,
          receiver.requests().size(),
          sampler.summary());
    }

    // Then: the stale result is fenced and B's outcome stands
    assertThat(staleFinish).isFalse();
    assertThat(scenario.status(tenant, delivery)).isEqualTo("DELIVERED");
    assertThat(scenario.attempts(tenant, delivery))
        .containsExactly("UNKNOWN/LEASE_EXPIRED", "SUCCEEDED/-");
    assertThat(attemptTokens(tenant, delivery)).last().isEqualTo(healthyClaimToken(delivery));
    assertThat(attemptCount(tenant, delivery)).isEqualTo(2);
    assertThat(receiver.requests()).hasSize(2);
    Map<String, Long> seen = assertEndOfScenarioInvariants(true, crashed, healthy);
    assertThat(seen).containsExactly(Map.entry(delivery.toString(), 2L));
  }

  // ==================== HELPERS ====================

  /** A's store-level claim of exactly {@code delivery} with the 1 s lease. */
  private Delivery claimByCrashedInstance(UUID delivery) {
    List<Delivery> claimed =
        crashed.store().claimBatch(crashed.instanceId(), CRASHED_LEASE, 1, 4, Set.of());
    assertThat(claimed).singleElement().extracting(Delivery::id).isEqualTo(delivery);
    return claimed.getFirst();
  }

  /** The lease token of B's claim of {@code delivery}. */
  private UUID healthyClaimToken(UUID delivery) {
    return healthy.claims().stream()
        .flatMap(claim -> claim.claimed().stream())
        .filter(row -> row.deliveryId().equals(delivery))
        .map(ClaimedRow::leaseToken)
        .reduce((first, second) -> {
          throw new AssertionError("B claimed " + delivery + " more than once");
        })
        .orElseThrow(() -> new AssertionError("B never claimed " + delivery));
  }

  private List<UUID> attemptTokens(UUID tenant, UUID delivery) {
    return jdbc.queryForList(
        """
        SELECT lease_token FROM delivery_attempts WHERE project_id=? AND delivery_id=?
        ORDER BY attempt_number
        """,
        UUID.class,
        tenant,
        delivery);
  }

  private int attemptCount(UUID tenant, UUID delivery) {
    return scenario.count(
        "SELECT attempt_count FROM deliveries WHERE project_id=? AND id=?", tenant, delivery);
  }
}
