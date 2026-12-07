package com.hookrelay.auth.user;

import com.hookrelay.auth.keycloak.KeycloakAdminUnavailableException;
import com.hookrelay.auth.user.UserOffboardingRepository.PendingDeletion;
import com.hookrelay.common.logging.LogContext;
import com.hookrelay.common.metrics.HookRelayMeters;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Completes account deletions that ended {@code DELETION_PENDING} ({@code docs/AUTH_PLAN.md} step
 * A.7, H.1 step 4; ADR-032): the sixth scheduled loop, {@code offboarding}, of an instance with the
 * console enabled (a console bean; one scheduler thread of {@code spring.task.scheduling.pool.size}
 * and one reserved connection, {@code ConnectionBudgetValidator}).
 *
 * <p>Every {@code hookrelay.console.offboarding.retry-interval} (5 minutes; the first run one
 * interval after start-up) it reads at most {@value #BATCH_SIZE} pending deletions in one short
 * statement without a lock, oldest request first and continuing after the previous run's last row
 * (from the oldest again once the end is reached, so a deletion that keeps failing never starves
 * the others), and retries each ({@link UserOffboardingService#retry}). The first Keycloak outage
 * ends the run: the next run continues after that user. Any other failure is logged by exception
 * class and the run goes on.
 *
 * <p>A deletion still pending seven days after its request (database clock) whose retry fails again
 * is logged at ERROR, at most once per day per user, and counted in {@value
 * HookRelayMeters#CONSOLE_OFFBOARDING_STUCK} ({@code docs/runbooks/keycloak-operations.md}, "Stuck
 * offboarding"). When a Keycloak outage ends a run, the batch's remaining stuck deletions, which
 * that outage keeps from being retried, are reported the same way, so during a long outage every
 * stuck deletion within a batch of the cursor keeps being reported daily instead of only the one
 * row each run reaches (PR #48 review, comment 28). Logs carry user IDs only, never an email or a
 * token.
 */
public class UserOffboardingJob {

  /** Pending deletions read per run. */
  static final int BATCH_SIZE = 50;

  /** The least time between two ERROR lines about the same stuck deletion. */
  static final Duration STUCK_REPORT_INTERVAL = Duration.ofDays(1);

  /** The MDC {@code loop} of a run. */
  static final String LOOP_NAME = "offboarding";

  private static final Logger LOG = LoggerFactory.getLogger(UserOffboardingJob.class);

  private final UserOffboardingRepository users;
  private final UserOffboardingService offboarding;
  private final Counter stuck;
  private final Clock clock;

  /** When each stuck deletion was last reported; entries older than two days are dropped. */
  private final Map<UUID, Instant> reported = new ConcurrentHashMap<>();

  /** The last row of the previous run's batch, or null to start from the oldest. */
  private PendingDeletion cursor;

  public UserOffboardingJob(
      UserOffboardingRepository users,
      UserOffboardingService offboarding,
      MeterRegistry registry,
      Clock clock) {
    this.users = users;
    this.offboarding = offboarding;
    this.clock = clock;
    stuck =
        Counter.builder(HookRelayMeters.CONSOLE_OFFBOARDING_STUCK)
            .description(
                "Account deletions pending for seven days or more whose retry failed again")
            .register(registry);
  }

  /** Scheduled entry point: {@code retry-interval} after the end of the previous run. */
  @Scheduled(
      fixedDelayString = "${hookrelay.console.offboarding.retry-interval:5m}",
      initialDelayString = "${hookrelay.console.offboarding.retry-interval:5m}")
  public void scheduledRun() {
    try (LogContext _ = LogContext.of(LogContext.LOOP, LOOP_NAME)) {
      runOnce();
    }
  }

  /**
   * One run.
   *
   * @return what the run did
   * @throws IllegalStateException inside a transaction
   */
  public synchronized Run runOnce() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("The offboarding job must not run inside a transaction");
    }
    pruneReports();
    List<PendingDeletion> batch = users.pendingDeletions(cursor, BATCH_SIZE);
    if (batch.isEmpty() && cursor != null) {
      batch = users.pendingDeletions(null, BATCH_SIZE);
    }
    cursor = batch.size() < BATCH_SIZE ? null : batch.getLast();
    int finalized = 0;
    int failed = 0;
    for (int index = 0; index < batch.size(); index++) {
      PendingDeletion pending = batch.get(index);
      try {
        if (offboarding.retry(pending)) {
          finalized++;
        }
        reported.remove(pending.id());
      } catch (KeycloakAdminUnavailableException unavailable) {
        failed++;
        reportIfStuck(pending);
        batch.subList(index + 1, batch.size()).forEach(this::reportIfStuck);
        cursor = pending;
        LOG.warn(
            "Offboarding run stopped: Keycloak unavailable; the next run continues after this"
                + " deletion");
        break;
      } catch (RuntimeException failure) {
        failed++;
        reportIfStuck(pending);
        LOG.warn(
            "Offboarding retry of user {} failed: {}",
            pending.id(),
            failure.getClass().getSimpleName());
      }
    }
    if (!batch.isEmpty()) {
      LOG.info(
          "Offboarding run: {} pending deletions read, {} finalized, {} failed",
          batch.size(),
          finalized,
          failed);
    }
    return new Run(batch.size(), finalized, failed);
  }

  private void reportIfStuck(PendingDeletion pending) {
    if (!pending.stuck()) {
      return;
    }
    Instant now = clock.instant();
    Instant last = reported.get(pending.id());
    if (last != null && now.isBefore(last.plus(STUCK_REPORT_INTERVAL))) {
      return;
    }
    reported.put(pending.id(), now);
    stuck.increment();
    LOG.error(
        "Account deletion of user {} is still pending seven days after its request; see"
            + " docs/runbooks/keycloak-operations.md, Stuck offboarding",
        pending.id());
  }

  private void pruneReports() {
    Instant horizon = clock.instant().minus(STUCK_REPORT_INTERVAL.multipliedBy(2));
    reported.values().removeIf(last -> last.isBefore(horizon));
  }

  /**
   * One run's counts.
   *
   * @param read the pending deletions read
   * @param finalized those this run finalized
   * @param failed those whose retry failed (the run stops at the first Keycloak outage)
   */
  public record Run(int read, int finalized, int failed) {}
}
