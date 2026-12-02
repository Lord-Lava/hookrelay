package com.hookrelay.delivery.execution;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.execution.EngineInstance.Claim;
import com.hookrelay.delivery.execution.EngineInstance.ClaimedRow;
import com.hookrelay.delivery.execution.EngineInstance.Completion;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Pure unit tests for {@link ClaimFairness}: the S6 fairness evaluation must report a starved
 * project and must not report one whose endpoints were busy, saturated or without work.
 *
 * <p>Base timeline (nanoseconds): poll A1 of {@code inst-a} runs 0-10 and claims {@code d1}
 * (project P1, endpoint e1) and {@code d2} (P2, e2); poll B1 of {@code inst-b} runs 200-300; poll
 * A2 runs 400-410 and claims {@code d3} (P1, e1). {@code d2} is in flight until 500, so P2 never
 * has an idle endpoint during B1 or A2.
 */
class ClaimFairnessTest {

  private final UUID p1 = UUID.randomUUID();
  private final UUID p2 = UUID.randomUUID();
  private final UUID e1 = UUID.randomUUID();
  private final UUID e2 = UUID.randomUUID();
  private final UUID e3 = UUID.randomUUID();
  private final UUID e4 = UUID.randomUUID();
  private final UUID d1 = UUID.randomUUID();
  private final UUID d2 = UUID.randomUUID();
  private final UUID d3 = UUID.randomUUID();
  private final UUID d4 = UUID.randomUUID();
  private final UUID d5 = UUID.randomUUID();
  private final Map<UUID, UUID> projectOfEndpoint = Map.of(e1, p1, e2, p2, e3, p2, e4, p1);

  // ==================== VIOLATION TESTS ====================

  @Test
  void givenIdleEndpointWithWorkSkippedWhileWorkersFree_whenEvaluated_thenViolationReported() {
    // Given: d1 returned at 100, so e1 is idle during B1 and still has d3, yet B1 claims nothing
    List<Claim> claims = List.of(firstPoll(), claim("inst-b", 200, 300, 4, Set.of()), lastPoll());

    // When
    ClaimFairness.Evaluation evaluation =
        ClaimFairness.evaluate(
            claims, List.of(done(d1, 100), done(d2, 500), done(d3, 600)), projectOfEndpoint);

    // Then
    assertThat(evaluation.violations())
        .singleElement()
        .asString()
        .contains("inst-b", p1.toString(), e1.toString(), "4 worker(s)");
    assertThat(evaluation.excusedSkips()).isZero();
    assertThat(evaluation.pollsWithCapacity()).isEqualTo(3);
  }

  @Test
  void
      givenOverlappingClaimOfOtherInstanceServedOnlyAnotherProject_whenEvaluated_thenViolationReported() {
    // Given: a claim of inst-a overlaps B1 but serves only P2 (d4 on e3)
    List<Claim> claims =
        List.of(
            firstPoll(),
            claim("inst-b", 200, 300, 4, Set.of()),
            claim("inst-a", 250, 260, 4, Set.of(), row(p2, e3, d4)),
            lastPoll());

    // When
    ClaimFairness.Evaluation evaluation =
        ClaimFairness.evaluate(
            claims,
            List.of(done(d1, 100), done(d2, 500), done(d4, 270), done(d3, 600)),
            projectOfEndpoint);

    // Then: both overlapping polls left P1 unserved, so neither excuses the other
    assertThat(evaluation.violations())
        .hasSize(2)
        .allSatisfy(violation -> assertThat(violation).contains(p1.toString(), e1.toString()))
        .anySatisfy(violation -> assertThat(violation).contains("inst-b"))
        .anySatisfy(violation -> assertThat(violation).contains("inst-a"));
    assertThat(evaluation.excusedSkips()).isZero();
  }

  // ==================== EXCUSED SKIP TESTS ====================

  @Test
  void givenProjectServedByOverlappingClaimOfOtherInstance_whenEvaluated_thenSkipExcused() {
    // Given: B1 takes nothing of P1, but an overlapping claim of inst-a serves P1 (d5 on e4)
    List<Claim> claims =
        List.of(
            firstPoll(),
            claim("inst-b", 200, 300, 4, Set.of()),
            claim("inst-a", 250, 260, 4, Set.of(), row(p1, e4, d5)),
            lastPoll());

    // When
    ClaimFairness.Evaluation evaluation =
        ClaimFairness.evaluate(
            claims,
            List.of(done(d1, 100), done(d2, 500), done(d5, 270), done(d3, 600)),
            projectOfEndpoint);

    // Then
    assertThat(evaluation.violations()).isEmpty();
    assertThat(evaluation.excusedSkips()).isOne();
  }

  // ==================== FAIR POLL TESTS ====================

  @Test
  void givenEndpointInFlightDuringPoll_whenEvaluated_thenNoViolation() {
    // Given: d1 returns only at 250, inside B1
    List<Claim> claims = List.of(firstPoll(), claim("inst-b", 200, 300, 4, Set.of()), lastPoll());

    // When
    ClaimFairness.Evaluation evaluation =
        ClaimFairness.evaluate(
            claims, List.of(done(d1, 250), done(d2, 500), done(d3, 600)), projectOfEndpoint);

    // Then
    assertThat(evaluation.violations()).isEmpty();
  }

  @Test
  void givenProjectSaturatedInPollAdmissionView_whenEvaluated_thenNoViolation() {
    // Given: B1's admission view excluded P1
    List<Claim> claims = List.of(firstPoll(), claim("inst-b", 200, 300, 4, Set.of(p1)), lastPoll());

    // When
    ClaimFairness.Evaluation evaluation =
        ClaimFairness.evaluate(
            claims, List.of(done(d1, 100), done(d2, 500), done(d3, 600)), projectOfEndpoint);

    // Then
    assertThat(evaluation.violations()).isEmpty();
  }

  @Test
  void givenPollUsedEveryFreeWorker_whenEvaluated_thenNoViolation() {
    // Given: B1 had one free worker and used it for d4 (P2, e3)
    List<Claim> claims =
        List.of(firstPoll(), claim("inst-b", 200, 300, 1, Set.of(), row(p2, e3, d4)), lastPoll());

    // When
    ClaimFairness.Evaluation evaluation =
        ClaimFairness.evaluate(
            claims,
            List.of(done(d1, 100), done(d2, 500), done(d4, 350), done(d3, 600)),
            projectOfEndpoint);

    // Then
    assertThat(evaluation.violations()).isEmpty();
  }

  @Test
  void givenEndpointWithoutLaterClaim_whenEvaluated_thenNoViolation() {
    // Given: no A2, so e1 has no work after d1
    List<Claim> claims = List.of(firstPoll(), claim("inst-b", 200, 300, 4, Set.of()));

    // When
    ClaimFairness.Evaluation evaluation =
        ClaimFairness.evaluate(claims, List.of(done(d1, 100), done(d2, 500)), projectOfEndpoint);

    // Then
    assertThat(evaluation.violations()).isEmpty();
  }

  @Test
  void givenWorkerNeverReturned_whenEvaluated_thenEndpointCountsAsBusy() {
    // Given: no completion of d1 was recorded, so e1 counts as in flight from 0 onwards
    List<Claim> claims = List.of(firstPoll(), claim("inst-b", 200, 300, 4, Set.of()), lastPoll());

    // When
    ClaimFairness.Evaluation evaluation =
        ClaimFairness.evaluate(claims, List.of(done(d2, 500), done(d3, 600)), projectOfEndpoint);

    // Then
    assertThat(evaluation.violations()).isEmpty();
  }

  // ==================== HELPERS ====================

  /** A1: claims d1 (P1, e1) and d2 (P2, e2). */
  private Claim firstPoll() {
    return claim("inst-a", 0, 10, 4, Set.of(), row(p1, e1, d1), row(p2, e2, d2));
  }

  /** A2: claims d3 (P1, e1). */
  private Claim lastPoll() {
    return claim("inst-a", 400, 410, 4, Set.of(), row(p1, e1, d3));
  }

  private static Claim claim(
      String instanceId, long start, long end, int free, Set<UUID> saturated, ClaimedRow... rows) {
    return new Claim(instanceId, start, end, free, 4, saturated, List.of(rows));
  }

  private static ClaimedRow row(UUID project, UUID endpoint, UUID delivery) {
    return new ClaimedRow(project, endpoint, delivery, UUID.randomUUID());
  }

  /** The worker of {@code delivery} returned at {@code nanos}. */
  private Completion done(UUID delivery, long nanos) {
    return new Completion(p1, delivery, DeliveryStatus.DELIVERED, nanos, "delivery-worker-0");
  }
}
