package com.hookrelay.retention;

/**
 * The tables the retention job deletes from. {@link #tableName()} is the {@code table} tag of
 * {@code hookrelay.retention.deleted}; the set is closed, so the tag stays bounded.
 */
public enum RetentionTable {
  OUTBOX_MESSAGES("outbox_messages"),
  DELIVERY_REPLAY_AUDIT_EVENTS("delivery_replay_audit_events"),
  DELIVERY_ATTEMPTS("delivery_attempts"),
  DELIVERY_CYCLES("delivery_cycles"),
  DELIVERIES("deliveries"),
  EVENT_FANOUTS("event_fanouts"),
  EVENTS("events"),
  ENDPOINT_SUBSCRIPTIONS("endpoint_subscriptions"),
  ENDPOINT_DISPATCH_CONTROLS("endpoint_dispatch_controls"),
  ENDPOINTS("endpoints"),
  ENDPOINT_AUDIT_EVENTS("endpoint_audit_events"),
  FANOUT_REJECTIONS("fanout_rejections"),
  ORGANIZATION_AUDIT_EVENTS("organization_audit_events"),
  ORGANIZATION_INVITATIONS("organization_invitations"),
  CONSOLE_REQUEST_LIMITS("console_request_limits"),
  CONSOLE_ACTION_LIMITS("console_action_limits"),
  EMAIL_MESSAGES("email_messages");

  private final String tableName;

  RetentionTable(String tableName) {
    this.tableName = tableName;
  }

  public String tableName() {
    return tableName;
  }
}
