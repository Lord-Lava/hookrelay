package com.hookrelay.delivery.execution;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.execution.EngineInstance.Settings;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The durability argument of the asynchronous claim commit (ADR-017 amendment of 2026-12-15;
 * remediation analysis of staging game day 2, PR-4). The claim transaction sets {@code
 * synchronous_commit = off}, so a server crash can lose a claim that its caller already saw
 * committed. Two properties make that safe, and these scenarios show them on PostgreSQL with the
 * production worker, store and transport:
 *
 * <ol>
 *   <li>A lost claim only loses a lease: crash recovery leaves the row as it was before the claim,
 *       without the claim's lease token, and the worker that received the claim is fenced at {@code
 *       startAttempt}, which requires that token. No request is sent, no attempt is recorded, and
 *       the row is claimable again.
 *   <li>No attempt can follow a claim that is not durable: {@code startAttempt} commits
 *       synchronously before the request is sent, and PostgreSQL's WAL is flushed in order, so its
 *       flush also makes the earlier claim durable.
 * </ol>
 *
 * <p>The crash itself is not simulated by killing the shared PostgreSQL server, which serves every
 * test class of the JVM: the first scenario writes the state crash recovery would leave. The second
 * is a consistency check of the second property, not a proof of it: the flush position it reads is
 * the whole server's, which other sessions and the WAL writer also advance, so it would hold even
 * if {@code startAttempt} committed asynchronously. The proof is PostgreSQL's in-order WAL flush
 * and that only the claim's own transaction turns synchronous commit off ({@code
 * DeliveryStoreIntegrationTest}, "claim commit" tests).
 */
@Tag(Tags.E2E)
class ClaimDurabilityIntegrationTest extends AbstractExecutionIntegrationTest {

  private static final Duration LEASE = Duration.ofSeconds(60);
  private static final Duration DELIVERY_BOUND = Duration.ofSeconds(5);

  private EngineInstance engine;

  @BeforeEach
  void startEngine() {
    engine = instance("durable", Settings.defaults());
  }

  // ==================== LOST CLAIM ====================

  @Test
  void givenClaimLostInServerCrash_whenWorkerProcessesIt_thenNoRequestNoAttemptAndRowClaimable() {
    // Given: a due delivery and a claim that committed asynchronously
    UUID tenant = scenario.project("lost-claim");
    UUID endpoint = scenario.endpoint(tenant, "/lost-claim/hook", ScriptedResponse.status(200));
    UUID delivery = scenario.fanOut(tenant, List.of(endpoint)).getFirst();
    QueueColumns beforeClaim = queueColumns(tenant, delivery);
    Delivery claimed = engine.store().claim(tenant, delivery, "crashed-node", LEASE).orElseThrow();
    assertThat(scenario.status(tenant, delivery)).isEqualTo("IN_PROGRESS");

    // When: crash recovery lost the claim's commit record, so the row is back in its state before
    // the claim, and the worker that received the claim processes it
    restoreQueueColumns(tenant, delivery, beforeClaim);
    DeliveryStatus processed = engine.processAsWorker(tenant, delivery, claimed.leaseToken());

    // Then: fenced at the start; nothing sent, no attempt, the row queued as before the claim
    assertThat(processed).isNull();
    assertThat(receiver.requests()).isEmpty();
    assertThat(scenario.attempts(tenant, delivery)).isEmpty();
    assertThat(queueColumns(tenant, delivery)).isEqualTo(beforeClaim);

    // When: the dispatcher claims it again
    engine.pollOnce();

    // Then: delivered once, under the new claim's lease
    scenario.awaitStatus(tenant, delivery, "DELIVERED", DELIVERY_BOUND);
    assertThat(scenario.attempts(tenant, delivery)).containsExactly("SUCCEEDED/-");
    assertThat(
            jdbc.queryForObject(
                "SELECT lease_token FROM delivery_attempts WHERE project_id=? AND delivery_id=?",
                UUID.class,
                tenant,
                delivery))
        .isNotEqualTo(claimed.leaseToken());
    Map<String, Long> seen = assertEndOfScenarioInvariants(true, engine);
    assertThat(seen).containsExactly(Map.entry(delivery.toString(), 1L));
  }

  // ==================== WAL ORDER ====================

  @Test
  void givenAsynchronousClaimCommit_whenRequestReachesReceiver_thenClaimCommitAlreadyFlushed()
      throws Exception {
    // Given: a delivery whose receiver holds its reply, and a claim that committed asynchronously
    CountDownLatch reply = gate();
    UUID tenant = scenario.project("wal-order");
    UUID endpoint =
        scenario.endpoint(tenant, "/wal-order/hook", ScriptedResponse.status(200).heldUntil(reply));
    UUID delivery = scenario.fanOut(tenant, List.of(endpoint)).getFirst();
    Delivery claimed = engine.store().claim(tenant, delivery, "durable-node", LEASE).orElseThrow();
    // Any WAL position read after the claim's commit returned lies after its commit record
    String afterClaimCommit =
        jdbc.queryForObject("SELECT pg_current_wal_insert_lsn()::text", String.class);

    // When: the worker starts the attempt and sends the request, which the receiver holds
    CompletableFuture<DeliveryStatus> processed =
        CompletableFuture.supplyAsync(
            () -> engine.processAsWorker(tenant, delivery, claimed.leaseToken()));
    receiver.awaitRequests(1, DELIVERY_BOUND);

    // Then: while the request is in flight, the WAL is flushed past the claim's commit record (a
    // consistency check: the flush position is the server's, see the class comment)
    assertThat(
            jdbc.queryForObject(
                "SELECT pg_current_wal_flush_lsn() >= ?::pg_lsn", Boolean.class, afterClaimCommit))
        .isTrue();
    reply.countDown();
    assertThat(processed.get(DELIVERY_BOUND.toMillis(), TimeUnit.MILLISECONDS))
        .isEqualTo(DeliveryStatus.DELIVERED);
    assertEndOfScenarioInvariants(true, engine);
  }

  // ==================== HELPERS ====================

  /** The columns a claim changes, as crash recovery without the claim would leave them. */
  private QueueColumns queueColumns(UUID tenant, UUID delivery) {
    return jdbc.queryForObject(
        """
        SELECT status, next_attempt_at, lease_owner, lease_token, lease_expires_at, updated_at
        FROM deliveries WHERE project_id=? AND id=?
        """,
        (rs, row) ->
            new QueueColumns(
                rs.getString("status"),
                rs.getObject("next_attempt_at", OffsetDateTime.class),
                rs.getString("lease_owner"),
                rs.getObject("lease_token", UUID.class),
                rs.getObject("lease_expires_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class)),
        tenant,
        delivery);
  }

  /** Writes the queue columns back, as if the claim's commit record had never reached disk. */
  private void restoreQueueColumns(UUID tenant, UUID delivery, QueueColumns columns) {
    assertThat(columns.leaseToken()).isNull();
    int restored =
        jdbc.update(
            """
            UPDATE deliveries SET status=?, next_attempt_at=?, lease_owner=NULL, lease_token=NULL,
              lease_expires_at=NULL, updated_at=?
            WHERE project_id=? AND id=?
            """,
            columns.status(),
            columns.nextAttemptAt(),
            columns.updatedAt(),
            tenant,
            delivery);
    assertThat(restored).isOne();
  }

  /** A delivery's queue columns, the ones a claim writes. */
  private record QueueColumns(
      String status,
      OffsetDateTime nextAttemptAt,
      String leaseOwner,
      UUID leaseToken,
      OffsetDateTime leaseExpiresAt,
      OffsetDateTime updatedAt) {}
}
