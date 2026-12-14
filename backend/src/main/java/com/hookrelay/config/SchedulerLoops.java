package com.hookrelay.config;

import java.util.ArrayList;
import java.util.List;

/**
 * One scheduler thread per scheduled loop (ADR-017): the loops an instance runs and the start-up
 * rule that {@code spring.task.scheduling.pool.size} covers them, so a slow loop never delays
 * another. The seven loops are the outbox publisher, the dispatcher's three (dispatch, lease
 * recovery, horizon expiry), the retention job, with the console enabled the offboarding job of
 * step A.7 ({@code docs/AUTH_PLAN.md}) and, with transactional email enabled, the email dispatch
 * loop ({@code docs/EMAIL_PLAN.md} Section 7.2); each also reserves one connection of the pool
 * ({@code ConnectionBudgetValidator}). The bean of each optional loop applies the rule when it is
 * created ({@link RetentionConfiguration}, {@link ConsoleConfiguration}, {@link
 * NotificationConfiguration}).
 */
final class SchedulerLoops {

  /** The dispatcher's scheduled loops: dispatch poll, lease recovery, horizon expiry. */
  static final int DISPATCHER_LOOPS = 3;

  private SchedulerLoops() {}

  /**
   * Fails when {@code poolSize} is below the loops this instance runs.
   *
   * @throws IllegalStateException naming the key, the pool size, the loop count and the loops
   */
  static void require(
      int poolSize,
      boolean retention,
      boolean outbox,
      boolean dispatcher,
      boolean offboarding,
      boolean email) {
    List<String> loops = new ArrayList<>();
    if (retention) {
      loops.add("retention");
    }
    if (outbox) {
      loops.add("outbox");
    }
    if (dispatcher) {
      loops.addAll(List.of("dispatch", "lease recovery", "horizon expiry"));
    }
    if (offboarding) {
      loops.add("offboarding");
    }
    if (email) {
      loops.add("email");
    }
    if (poolSize < loops.size()) {
      throw new IllegalStateException(
          "spring.task.scheduling.pool.size (%d) is below %d, one thread per scheduled loop: %s"
              .formatted(poolSize, loops.size(), String.join(", ", loops)));
    }
  }
}
