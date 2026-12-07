package com.hookrelay.auth.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.auth.keycloak.KeycloakAdminUnavailableException;
import com.hookrelay.auth.user.UserOffboardingJob.Run;
import com.hookrelay.auth.user.UserOffboardingRepository.PendingDeletion;
import com.hookrelay.testsupport.time.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Pure unit tests for {@link UserOffboardingJob} ({@code docs/AUTH_PLAN.md} step A.7, H.1 step 4):
 * the batch and its cursor (continue after the previous run, from the oldest again at the end), the
 * stop at the first Keycloak outage, a failing row that does not stop the run, and the stuck report
 * (ERROR and counter at most once per day per user). Time is a {@link MutableClock}.
 */
@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class UserOffboardingJobTest {

  private static final Instant NOW = Instant.parse("2026-12-06T10:00:00Z");
  private static final String STUCK = "hookrelay.console.offboarding_stuck";

  @Mock private UserOffboardingRepository users;
  @Mock private UserOffboardingService offboarding;

  private SimpleMeterRegistry registry;
  private MutableClock clock;
  private UserOffboardingJob job;

  @BeforeEach
  void setUp() {
    registry = new SimpleMeterRegistry();
    clock = new MutableClock(NOW);
    job = new UserOffboardingJob(users, offboarding, registry, clock);
  }

  @AfterEach
  void tearDown() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  // ==================== RUN TESTS ====================

  @Test
  void givenPendingDeletions_whenRunOnce_thenEachRetriedAndCounted() {
    // Given: three deletions; the second was finalized by another worker meanwhile
    List<PendingDeletion> batch = pending(3, false);
    when(users.pendingDeletions(null, UserOffboardingJob.BATCH_SIZE)).thenReturn(batch);
    when(offboarding.retry(batch.get(0))).thenReturn(true);
    when(offboarding.retry(batch.get(1))).thenReturn(false);
    when(offboarding.retry(batch.get(2))).thenReturn(true);

    // When
    Run run = job.runOnce();

    // Then
    assertThat(run).isEqualTo(new Run(3, 2, 0));
    InOrder order = inOrder(offboarding);
    batch.forEach(pending -> order.verify(offboarding).retry(pending));
  }

  @Test
  void givenNoPendingDeletion_whenRunOnce_thenNothingRetried() {
    // Given
    when(users.pendingDeletions(null, UserOffboardingJob.BATCH_SIZE)).thenReturn(List.of());

    // When
    Run run = job.runOnce();

    // Then
    assertThat(run).isEqualTo(new Run(0, 0, 0));
    verifyNoInteractions(offboarding);
  }

  @Test
  void givenKeycloakUnavailable_whenRunOnce_thenRunStopsAndNextRunContinuesAfterThatRow() {
    // Given
    List<PendingDeletion> batch = pending(3, false);
    when(users.pendingDeletions(null, UserOffboardingJob.BATCH_SIZE)).thenReturn(batch);
    when(offboarding.retry(batch.get(0))).thenReturn(true);
    when(offboarding.retry(batch.get(1)))
        .thenThrow(new KeycloakAdminUnavailableException("status 503"));
    when(users.pendingDeletions(batch.get(1), UserOffboardingJob.BATCH_SIZE))
        .thenReturn(List.of(batch.get(2)));
    when(offboarding.retry(batch.get(2))).thenReturn(true);

    // When
    Run first = job.runOnce();
    Run second = job.runOnce();

    // Then: the outage ends the first run; the second starts after the failed row
    assertThat(first).isEqualTo(new Run(3, 1, 1));
    assertThat(second).isEqualTo(new Run(1, 1, 0));
    verify(offboarding).retry(batch.get(2));
  }

  @Test
  void givenOtherFailure_whenRunOnce_thenLoggedByClassAndRunContinues(CapturedOutput output) {
    // Given
    List<PendingDeletion> batch = pending(2, false);
    when(users.pendingDeletions(null, UserOffboardingJob.BATCH_SIZE)).thenReturn(batch);
    when(offboarding.retry(batch.get(0)))
        .thenThrow(new IllegalStateException("dev@example.com could not be handled"));
    when(offboarding.retry(batch.get(1))).thenReturn(true);

    // When
    Run run = job.runOnce();

    // Then: the user ID and the exception class, never the message
    assertThat(run).isEqualTo(new Run(2, 1, 1));
    assertThat(output.getAll())
        .contains(
            "Offboarding retry of user " + batch.get(0).id() + " failed: IllegalStateException")
        .doesNotContain("dev@example.com");
  }

  // ==================== CURSOR TESTS ====================

  @Test
  void givenFullBatch_whenNextRun_thenContinuesAfterLastRowAndWrapsAtTheEnd() {
    // Given: a full batch, then nothing after its last row
    List<PendingDeletion> batch = pending(UserOffboardingJob.BATCH_SIZE, false);
    when(users.pendingDeletions(null, UserOffboardingJob.BATCH_SIZE))
        .thenReturn(batch)
        .thenReturn(List.of(batch.getFirst()));
    when(users.pendingDeletions(batch.getLast(), UserOffboardingJob.BATCH_SIZE))
        .thenReturn(List.of());
    when(offboarding.retry(any())).thenReturn(false);

    // When
    job.runOnce();
    Run second = job.runOnce();

    // Then: the second run asked after the last row, found nothing and read from the oldest
    assertThat(second.read()).isOne();
    InOrder order = inOrder(users);
    order.verify(users).pendingDeletions(null, UserOffboardingJob.BATCH_SIZE);
    order.verify(users).pendingDeletions(batch.getLast(), UserOffboardingJob.BATCH_SIZE);
    order.verify(users).pendingDeletions(null, UserOffboardingJob.BATCH_SIZE);
  }

  // ==================== STUCK TESTS ====================

  @Test
  void givenStuckDeletionFailing_whenRunRepeatedly_thenReportedOncePerDay(CapturedOutput output) {
    // Given: a deletion requested more than seven days ago whose retry keeps failing
    PendingDeletion stuck = pending(1, true).getFirst();
    when(users.pendingDeletions(null, UserOffboardingJob.BATCH_SIZE)).thenReturn(List.of(stuck));
    when(offboarding.retry(stuck)).thenThrow(new KeycloakAdminUnavailableException("status 503"));
    // The outage leaves the cursor on it: the next runs find nothing after it and wrap around
    when(users.pendingDeletions(stuck, UserOffboardingJob.BATCH_SIZE)).thenReturn(List.of());

    // When: two runs an hour apart, then one a day after the first report
    job.runOnce();
    clock.advance(Duration.ofHours(1));
    job.runOnce();
    clock.advance(Duration.ofDays(1));
    job.runOnce();

    // Then
    assertThat(registry.get(STUCK).counter().count()).isEqualTo(2);
    assertThat(output.getAll())
        .contains("Account deletion of user " + stuck.id() + " is still pending seven days")
        .contains("docs/runbooks/keycloak-operations.md, Stuck offboarding");
  }

  @Test
  void givenKeycloakOutage_whenRunStops_thenRemainingStuckDeletionsOfTheBatchReported(
      CapturedOutput output) {
    // Given: three stuck deletions; Keycloak is down at the first
    List<PendingDeletion> batch = pending(3, true);
    when(users.pendingDeletions(null, UserOffboardingJob.BATCH_SIZE)).thenReturn(batch);
    when(offboarding.retry(batch.getFirst()))
        .thenThrow(new KeycloakAdminUnavailableException("status 503"));

    // When
    Run run = job.runOnce();

    // Then: one attempt, and every stuck deletion of the batch reported once
    assertThat(run).isEqualTo(new Run(3, 0, 1));
    verify(offboarding).retry(batch.getFirst());
    verify(offboarding, never()).retry(batch.get(1));
    assertThat(registry.get(STUCK).counter().count()).isEqualTo(3);
    for (PendingDeletion pending : batch) {
      assertThat(output.getAll()).contains("Account deletion of user " + pending.id());
    }
  }

  @Test
  void givenStuckDeletionThatSucceeds_whenRunOnce_thenNotReported() {
    // Given
    PendingDeletion stuck = pending(1, true).getFirst();
    when(users.pendingDeletions(null, UserOffboardingJob.BATCH_SIZE)).thenReturn(List.of(stuck));
    when(offboarding.retry(stuck)).thenReturn(true);

    // When
    job.runOnce();

    // Then
    assertThat(registry.get(STUCK).counter().count()).isZero();
  }

  @Test
  void givenRecentDeletionFailing_whenRunOnce_thenNotReportedAsStuck() {
    // Given
    PendingDeletion recent = pending(1, false).getFirst();
    when(users.pendingDeletions(null, UserOffboardingJob.BATCH_SIZE)).thenReturn(List.of(recent));
    when(offboarding.retry(recent)).thenThrow(new KeycloakAdminUnavailableException("status 503"));

    // When
    job.runOnce();

    // Then
    assertThat(registry.get(STUCK).counter().count()).isZero();
  }

  // ==================== GUARD TESTS ====================

  @Test
  void givenActiveTransaction_whenRunOnce_thenIllegalStateAndNothingRead() {
    // Given
    TransactionSynchronizationManager.setActualTransactionActive(true);

    // When / Then
    assertThatThrownBy(() -> job.runOnce()).isInstanceOf(IllegalStateException.class);
    verify(users, never()).pendingDeletions(any(), anyInt());
    verifyNoInteractions(offboarding);
  }

  // ==================== HELPERS ====================

  /** {@code count} pending deletions, oldest first. */
  private static List<PendingDeletion> pending(int count, boolean stuck) {
    return IntStream.range(0, count)
        .mapToObj(index ->
            new PendingDeletion(
                UUID.randomUUID(),
                UUID.randomUUID().toString(),
                index % 2 == 0,
                NOW.minus(Duration.ofDays(stuck ? 8 : 1)).plusSeconds(index),
                stuck))
        .toList();
  }
}
