package com.hookrelay.retention;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * What one retention run did.
 *
 * @param deleted rows deleted per table
 * @param blocked rows kept past their age per reason, from the bounded samples taken after the
 *     purge and the races found under lock
 * @param batches batches each rule ran, at most {@code max-batches-per-run}
 * @param failedRules rules that stopped with a database failure; the others still ran
 * @param duration wall-clock time of the run
 */
public record RetentionRun(
    Map<RetentionTable, Long> deleted,
    Map<BlockedReason, Long> blocked,
    Map<RetentionRule, Integer> batches,
    List<RetentionRule> failedRules,
    Duration duration) {

  public RetentionRun {
    deleted = Map.copyOf(deleted);
    blocked = Map.copyOf(blocked);
    batches = Map.copyOf(batches);
    failedRules = List.copyOf(failedRules);
  }

  /** Rows deleted from {@code table}. */
  public long deletedFrom(RetentionTable table) {
    return deleted.getOrDefault(table, 0L);
  }

  /** Rows kept for {@code reason}. */
  public long blockedBy(BlockedReason reason) {
    return blocked.getOrDefault(reason, 0L);
  }
}
