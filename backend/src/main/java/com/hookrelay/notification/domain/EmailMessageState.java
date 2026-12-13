package com.hookrelay.notification.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * The state of an {@code email_messages} row ({@code docs/EMAIL_PLAN.md} Section 7.1, decision
 * D-E10). Legal transitions are enforced by the SQL of each statement, which names the source state
 * in its {@code WHERE} clause; this enum mirrors the diagram so that tests can check every pair.
 *
 * <pre>
 *   [enqueue]        -> PENDING | CANCELLED (email disabled)
 *   PENDING          -> SENDING (claim) | FAILED (expired) | CANCELLED (transactional cancellation)
 *   RETRY_SCHEDULED  -> SENDING (claim) | FAILED (expired) | CANCELLED (transactional cancellation)
 *   SENDING          -> SENT | RETRY_SCHEDULED (retry, release, recovery) | FAILED | CANCELLED (policy)
 *   SENT, FAILED, CANCELLED are terminal
 * </pre>
 */
public enum EmailMessageState {
  PENDING,
  SENDING,
  RETRY_SCHEDULED,
  SENT,
  FAILED,
  CANCELLED;

  private static final Map<EmailMessageState, Set<EmailMessageState>> NEXT =
      Map.of(
          PENDING, EnumSet.of(SENDING, FAILED, CANCELLED),
          RETRY_SCHEDULED, EnumSet.of(SENDING, FAILED, CANCELLED),
          SENDING, EnumSet.of(SENT, RETRY_SCHEDULED, FAILED, CANCELLED),
          SENT, EnumSet.noneOf(EmailMessageState.class),
          FAILED, EnumSet.noneOf(EmailMessageState.class),
          CANCELLED, EnumSet.noneOf(EmailMessageState.class));

  /** Whether the row waits for a claim ({@code PENDING} or {@code RETRY_SCHEDULED}). */
  public boolean waiting() {
    return this == PENDING || this == RETRY_SCHEDULED;
  }

  /** Whether the state is final ({@code SENT}, {@code FAILED} or {@code CANCELLED}). */
  public boolean terminal() {
    return this == SENT || this == FAILED || this == CANCELLED;
  }

  /** Whether the diagram has an edge from {@code from} to {@code to}. */
  public static boolean canTransition(EmailMessageState from, EmailMessageState to) {
    return NEXT.get(from).contains(to);
  }

  /** Whether a new row may be inserted in {@code state}. */
  public static boolean canEnqueueAs(EmailMessageState state) {
    return state == PENDING || state == CANCELLED;
  }
}
