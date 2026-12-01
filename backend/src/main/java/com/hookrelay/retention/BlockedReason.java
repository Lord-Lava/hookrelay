package com.hookrelay.retention;

/**
 * Why a row past its retention age is kept. {@link #code()} is the {@code reason} tag of {@code
 * hookrelay.retention.blocked} and the value the event rule's classifier returns; the set is
 * closed, so the tag stays bounded. A blocked row is never deleted: an operator resolves the cause
 * (remediation step R8.6 owns the runbook).
 */
public enum BlockedReason {
  /** The event still has a PENDING, RETRY_SCHEDULED or IN_PROGRESS delivery. */
  ACTIVE_DELIVERIES("active_deliveries"),
  /** The event's outbox row is still PENDING or IN_FLIGHT. */
  UNPUBLISHED_OUTBOX("unpublished_outbox"),
  /** The event, or a PUBLISHED outbox row, has no fan-out: fan-out is not proven. */
  MISSING_FANOUT("missing_fanout"),
  /** A delivery of the event has a replay-audit row younger than {@code audit-age}. */
  YOUNG_REPLAY_AUDIT("young_replay_audit");

  private final String code;

  BlockedReason(String code) {
    this.code = code;
  }

  public String code() {
    return code;
  }

  /** The reason with {@code code}. */
  static BlockedReason ofCode(String code) {
    for (BlockedReason reason : values()) {
      if (reason.code.equals(code)) {
        return reason;
      }
    }
    throw new IllegalArgumentException("Unknown retention block reason");
  }
}
