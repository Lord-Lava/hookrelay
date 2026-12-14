package com.hookrelay.retention;

/** The retention job's rules, in the order one run applies them (ADR-021 addendum). */
public enum RetentionRule {
  /** R1: PUBLISHED outbox rows past {@code outbox-published-age} whose event has a fan-out. */
  PUBLISHED_OUTBOX("published_outbox"),
  /** R2: events past {@code event-retention} with every dependent row, unless blocked. */
  EVENTS("events"),
  /** R3: subscriptions soft-deleted before {@code deleted-row-age}. */
  DELETED_SUBSCRIPTIONS("deleted_subscriptions"),
  /** R4: endpoints soft-deleted before {@code deleted-row-age} that nothing references. */
  DELETED_ENDPOINTS("deleted_endpoints"),
  /** R5: {@code endpoint_audit_events} older than {@code audit-age}. */
  ENDPOINT_AUDIT("endpoint_audit"),
  /** R6: {@code delivery_replay_audit_events} older than {@code audit-age}. */
  REPLAY_AUDIT("replay_audit"),
  /** R7: {@code fanout_rejections} older than {@code fanout-rejection-age} (remediation R5.5). */
  FANOUT_REJECTIONS("fanout_rejections"),
  /**
   * R8: {@code organization_audit_events} older than {@code organization-audit-age} (step A.3 of
   * {@code docs/AUTH_PLAN.md}, ADR-031).
   */
  ORGANIZATION_AUDIT("organization_audit"),
  /**
   * R9: {@code organization_invitations} accepted, revoked or expired more than {@link
   * RetentionStore#CLOSED_INVITATION_AGE} ago (step A.4 of {@code docs/AUTH_PLAN.md}).
   */
  CLOSED_INVITATIONS("closed_invitations"),
  /**
   * R10: {@code console_request_limits} and {@code console_action_limits} rows whose window ended
   * more than {@link RetentionStore#EXPIRED_CONSOLE_LIMIT_AGE} ago (step A.8 of {@code
   * docs/AUTH_PLAN.md}).
   */
  EXPIRED_CONSOLE_LIMITS("expired_console_limits"),
  /**
   * R11: terminal {@code email_messages} rows older than {@code email-message-age} after their
   * terminal transition ({@code docs/EMAIL_PLAN.md} Section 14.1). Rows that are not terminal are
   * never selected.
   */
  EMAIL_MESSAGES("email_messages");

  private final String code;

  RetentionRule(String code) {
    this.code = code;
  }

  /** The rule's name in logs. */
  public String code() {
    return code;
  }
}
