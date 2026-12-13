package com.hookrelay.retention;

import com.hookrelay.common.logging.LogContext;
import com.hookrelay.retention.RetentionStore.BatchResult;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.Function;
import java.util.function.IntFunction;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The retention job (ADR-021 addendum, ADR-013 amendment; audit M-14, M-26). One run applies the
 * rules of {@link RetentionRule} in order. Each rule deletes in batches of its own transaction
 * ({@link RetentionStore}), repeating while a batch came back full, at most {@code
 * max-batches-per-run} batches per rule. Afterwards bounded samples count what is kept past its age
 * and why ({@link BlockedReason}). A rule that fails with a database error is logged with the
 * exception class and SQLSTATE, and the remaining rules still run; nothing else is swallowed.
 *
 * <p>The job is a bean only when {@code hookrelay.retention.enabled=true} (disabled by default;
 * every age was approved by the maintainer on 2026-12-02). Several instances may run it at once:
 * every selection skips rows another instance holds. It makes no network call.
 *
 * <p>Meters (provisional names; remediation step R6.1 owns the catalogue): {@code
 * hookrelay.retention.deleted{table}}, {@code hookrelay.retention.blocked{reason}} and the timer
 * {@code hookrelay.retention.run}; every tag value is a closed set registered at startup.
 */
@Slf4j
public class RetentionJob {

  static final String DELETED_METRIC = "hookrelay.retention.deleted";
  static final String BLOCKED_METRIC = "hookrelay.retention.blocked";
  static final String RUN_METRIC = "hookrelay.retention.run";

  /** {@code loop} in the MDC of the scheduled run's log lines (ADR-022). */
  static final String LOOP_NAME = "retention";

  private final RetentionStore store;
  private final RetentionProperties properties;
  private final Map<RetentionTable, Counter> deletedCounters = new EnumMap<>(RetentionTable.class);
  private final Map<BlockedReason, Counter> blockedCounters = new EnumMap<>(BlockedReason.class);
  private final Timer runTimer;

  public RetentionJob(
      RetentionStore store, RetentionProperties properties, MeterRegistry meterRegistry) {
    this.store = store;
    this.properties = properties;
    for (RetentionTable table : RetentionTable.values()) {
      deletedCounters.put(
          table,
          Counter.builder(DELETED_METRIC)
              .description("Rows the retention job deleted, by table")
              .tag("table", table.tableName())
              .register(meterRegistry));
    }
    for (BlockedReason reason : BlockedReason.values()) {
      blockedCounters.put(
          reason,
          Counter.builder(BLOCKED_METRIC)
              .description("Rows past their retention age that were kept, by reason, per run")
              .tag("reason", reason.code())
              .register(meterRegistry));
    }
    runTimer = Timer.builder(RUN_METRIC).description("One retention run").register(meterRegistry);
  }

  /** Scheduled entry point: {@code interval} after the end of the previous run. */
  @Scheduled(
      fixedDelayString = "${hookrelay.retention.interval:10m}",
      initialDelayString = "${hookrelay.retention.initial-delay:2m}")
  public void scheduledRun() {
    try (LogContext _ = LogContext.of(LogContext.LOOP, LOOP_NAME)) {
      runOnce();
    }
  }

  /**
   * One run of every rule, then the blocked samples, the meters and one INFO summary line.
   *
   * @return what the run deleted and kept
   */
  public RetentionRun runOnce() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("The retention job must not run inside a transaction");
    }
    long started = System.nanoTime();
    Tally tally = new Tally();
    Duration eventRetention = properties.eventRetention();
    Duration auditAge = properties.auditAge();
    int batch = properties.batchSize();

    rule(
        tally,
        RetentionRule.PUBLISHED_OUTBOX,
        batch,
        size -> store.purgePublishedOutbox(properties.outboxPublishedAge(), size));
    // The event rule selects at most 50 events per batch; batch-size bounds their deliveries.
    rule(
        tally,
        RetentionRule.EVENTS,
        Math.min(batch, RetentionStore.MAX_EVENTS_PER_BATCH),
        events -> store.purgeEvents(eventRetention, auditAge, batch));
    rule(
        tally,
        RetentionRule.DELETED_SUBSCRIPTIONS,
        batch,
        size -> store.purgeDeletedSubscriptions(properties.deletedRowAge(), size));
    rule(
        tally,
        RetentionRule.DELETED_ENDPOINTS,
        batch,
        size -> store.purgeDeletedEndpoints(properties.deletedRowAge(), size));
    rule(
        tally,
        RetentionRule.ENDPOINT_AUDIT,
        batch,
        size -> store.purgeEndpointAuditEvents(auditAge, size));
    rule(
        tally,
        RetentionRule.REPLAY_AUDIT,
        batch,
        size -> store.purgeReplayAuditEvents(auditAge, size));
    rule(
        tally,
        RetentionRule.FANOUT_REJECTIONS,
        batch,
        size -> store.purgeFanoutRejections(properties.fanoutRejectionAge(), size));
    rule(
        tally,
        RetentionRule.ORGANIZATION_AUDIT,
        batch,
        size -> store.purgeOrganizationAuditEvents(properties.organizationAuditAge(), size));
    rule(
        tally,
        RetentionRule.CLOSED_INVITATIONS,
        batch,
        size -> store.purgeClosedInvitations(RetentionStore.CLOSED_INVITATION_AGE, size));
    rule(
        tally,
        RetentionRule.EXPIRED_CONSOLE_LIMITS,
        batch,
        size -> store.purgeExpiredConsoleLimits(RetentionStore.EXPIRED_CONSOLE_LIMIT_AGE, size));
    rule(
        tally,
        RetentionRule.EMAIL_MESSAGES,
        batch,
        size -> store.purgeEmailMessages(properties.emailMessageAge(), size));
    sampleBlocked(tally, eventRetention, auditAge, batch);

    Duration duration = Duration.ofNanos(System.nanoTime() - started);
    runTimer.record(duration);
    tally.deleted.forEach((table, rows) -> deletedCounters.get(table).increment(rows));
    tally.blocked.forEach((reason, rows) -> blockedCounters.get(reason).increment(rows));
    RetentionRun run =
        new RetentionRun(tally.deleted, tally.blocked, tally.batches, tally.failed, duration);
    log.info(
        "Retention run finished in {} ms: deleted={} blocked={} batches={} failedRules={}",
        duration.toMillis(),
        render(tally.deleted, RetentionTable::tableName),
        render(tally.blocked, BlockedReason::code),
        render(tally.batches, RetentionRule::code),
        tally.failed.stream().map(RetentionRule::code).toList());
    return run;
  }

  /**
   * Runs batches of one rule until a batch selected fewer than {@code limit} rows and its delivery
   * budget did not truncate the selection, {@code max-batches-per-run} batches ran or the thread is
   * interrupted (shutdown).
   */
  private void rule(
      Tally tally, RetentionRule rule, int limit, IntFunction<BatchResult> purgeBatch) {
    int batches = 0;
    try {
      while (batches < properties.maxBatchesPerRun() && !Thread.currentThread().isInterrupted()) {
        BatchResult result = purgeBatch.apply(limit);
        batches++;
        result.deleted().forEach(tally::addDeleted);
        if (result.raceBlocked() > 0) {
          // Counted by the blocked sample below; seen here only if a delivery reopened or a replay
          // committed between the selection and the lock.
          log.warn(
              "Retention rule {} kept {} selected events that had an active delivery or a young"
                  + " replay audit under lock",
              rule.code(),
              result.raceBlocked());
        }
        // A short selection ends the rule, unless the delivery budget left selected events over.
        if (result.selected() < limit && !result.budgetTruncated()) {
          break;
        }
      }
    } catch (DataAccessException | TransactionException failure) {
      tally.failed.add(rule);
      log.warn(
          "Retention rule {} failed after {} batches ({}, SQLSTATE {}); the remaining rules still"
              + " run",
          rule.code(),
          batches,
          failure.getClass().getSimpleName(),
          sqlState(failure));
    } finally {
      tally.batches.put(rule, batches);
    }
  }

  /** Bounded windows over the oldest rows past their age: after the purge, those are kept. */
  private void sampleBlocked(Tally tally, Duration eventRetention, Duration auditAge, int window) {
    try {
      int outbox = store.countPublishedWithoutFanout(properties.outboxPublishedAge(), window);
      tally.addBlocked(BlockedReason.MISSING_FANOUT, outbox);
      store.sampleBlockedEvents(eventRetention, auditAge, window).forEach(tally::addBlocked);
    } catch (DataAccessException | TransactionException failure) {
      log.warn(
          "Retention blocked-row sample failed ({}, SQLSTATE {})",
          failure.getClass().getSimpleName(),
          sqlState(failure));
    }
  }

  /** {@code {key=value, ...}} in enum order, with the bounded names as keys. */
  private static <K extends Enum<K>, V> String render(Map<K, V> counts, Function<K, String> name) {
    StringJoiner text = new StringJoiner(", ", "{", "}");
    counts.forEach((key, value) -> text.add(name.apply(key) + "=" + value));
    return text.toString();
  }

  /** The SQLSTATE of the first {@link SQLException} in the cause chain, or {@code none}. */
  static String sqlState(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql && sql.getSQLState() != null) {
        return sql.getSQLState();
      }
      if (cause.getCause() == cause) {
        break;
      }
    }
    return "none";
  }

  /** Counts of one run. */
  private static final class Tally {
    private final Map<RetentionTable, Long> deleted = new EnumMap<>(RetentionTable.class);
    private final Map<BlockedReason, Long> blocked = new EnumMap<>(BlockedReason.class);
    private final Map<RetentionRule, Integer> batches = new EnumMap<>(RetentionRule.class);
    private final List<RetentionRule> failed = new ArrayList<>();

    void addDeleted(RetentionTable table, int rows) {
      if (rows > 0) {
        deleted.merge(table, (long) rows, Long::sum);
      }
    }

    void addBlocked(BlockedReason reason, int rows) {
      if (rows > 0) {
        blocked.merge(reason, (long) rows, Long::sum);
      }
    }
  }
}
