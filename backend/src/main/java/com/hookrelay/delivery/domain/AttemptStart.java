package com.hookrelay.delivery.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * What {@code DeliveryStore.startAttempt} did with a claimed delivery: started its attempt, handed
 * the claim back because too little of its lease was left ({@code LEASE_BUDGET_EXHAUSTED}), or
 * started nothing because the claim no longer allows an attempt.
 */
public sealed interface AttemptStart {

  /** Nothing was started or written; see {@link NotStarted}. */
  AttemptStart NOT_STARTED = new NotStarted();

  /** The started attempt, or empty when no attempt was started. */
  default Optional<DeliveryAttempt> attempt() {
    return this instanceof Started started ? Optional.of(started.row()) : Optional.empty();
  }

  /**
   * The attempt's {@code STARTED} row was written and counted.
   *
   * @param row the attempt row as written
   */
  record Started(DeliveryAttempt row) implements AttemptStart {
    public Started {
      Objects.requireNonNull(row, "row");
    }
  }

  /**
   * Less than {@code leaseBudget} of the lease was left, so no attempt was started and the claim
   * was handed back with {@code LEASE_BUDGET_EXHAUSTED}, due again at {@code dueAt}; no attempt row
   * or counter was written.
   *
   * @param leaseLeft lease that was left by the database clock
   * @param leaseBudget lease the attempt needed
   * @param dueAt when the delivery is due again
   */
  record LeaseBudgetExhausted(Duration leaseLeft, Duration leaseBudget, Instant dueAt)
      implements AttemptStart {
    public LeaseBudgetExhausted {
      Objects.requireNonNull(leaseLeft, "leaseLeft");
      Objects.requireNonNull(leaseBudget, "leaseBudget");
      Objects.requireNonNull(dueAt, "dueAt");
    }
  }

  /**
   * The claim is not owned under a live lease, its cycle deadline has passed, its cycle's attempt
   * budget is used, its endpoint is disabled or deleted, or an attempt is already started; nothing
   * was written.
   */
  record NotStarted() implements AttemptStart {}
}
