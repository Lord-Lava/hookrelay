package com.hookrelay.organization.domain;

import java.util.Set;

/**
 * What a row of {@code organization_audit_events} records ({@code docs/AUTH_PLAN.md} step A.3,
 * ADR-031). The column's CHECK only keeps the value well-formed, so this enum is the list of
 * actions; the step that introduces an action adds it here (Phase B adds its own).
 *
 * <p>{@link #detailKeys()} is the allowlist of the action's {@code details} object: the audit
 * service refuses any other key, so no free text from a request, secret, token, raw key, payload or
 * name reaches the log. An action whose step has not defined details yet allows none.
 */
public enum AuditAction {
  ORGANIZATION_CREATED,
  ORGANIZATION_RENAMED,
  ORGANIZATION_DEACTIVATED,
  /** Details: the granted {@code role}, and a fixed {@code reason} (an operator assignment). */
  MEMBERSHIP_ADDED("role", "reason"),
  /** Details: the previous role {@code from} and the new role {@code to}. */
  MEMBERSHIP_ROLE_CHANGED("from", "to"),
  /** Details: the removed member's {@code role}. */
  MEMBERSHIP_REMOVED("role"),
  /** Details: the leaving member's {@code role}. */
  MEMBERSHIP_LEFT("role"),
  /** Details: the invited {@code role} (step A.4; the address is never copied into the log). */
  INVITATION_CREATED("role"),
  /**
   * Details: the revoked invitation's {@code role}, and the fixed {@code reason} {@code replaced}
   * when a new invitation to the same address replaced it (step A.4).
   */
  INVITATION_REVOKED("role", "reason"),
  /** Details: the accepted invitation's {@code role} (step A.4). */
  INVITATION_ACCEPTED("role"),
  /** Step A.5; details empty (a project name can be personal data). */
  PROJECT_CREATED,
  /** Step A.5; details empty. */
  PROJECT_RENAMED,
  /**
   * Details: the new key's public {@code keyPrefix} (step A.5), the only value that is not a
   * lower-case token; never the secret or its hash.
   */
  API_KEY_CREATED(AuditAction.KEY_PREFIX),
  /** Step A.5; details empty. */
  API_KEY_REVOKED,
  /** Step A.6, a console endpoint mutation; details empty (a URL can carry secrets). */
  ENDPOINT_CREATED,
  /** Step A.6; details empty. */
  ENDPOINT_UPDATED,
  /** Step A.6; details empty. */
  ENDPOINT_ENABLED,
  /** Step A.6; details empty. */
  ENDPOINT_DISABLED,
  /** Step A.6; details empty. */
  ENDPOINT_DELETED,
  /** Step A.6; details empty (never the secret). */
  ENDPOINT_SECRET_ROTATED,
  /**
   * Details: the subscription's validated {@code eventType} (step A.6); the target is the endpoint.
   */
  SUBSCRIPTION_ADDED(AuditAction.EVENT_TYPE),
  /** Details: the removed subscription's validated {@code eventType} (step A.6). */
  SUBSCRIPTION_REMOVED(AuditAction.EVENT_TYPE),
  /** Details: the {@code cycleNumber} the console replay opened (step A.6). */
  DELIVERY_REPLAYED(AuditAction.CYCLE_NUMBER),
  USER_DELETED;

  /** The details key of an API key's public prefix (step A.5). */
  public static final String KEY_PREFIX = "keyPrefix";

  /** The details key of a subscription's event type (step A.6). */
  public static final String EVENT_TYPE = "eventType";

  /** The details key of the cycle a replay opened, a positive decimal integer (step A.6). */
  public static final String CYCLE_NUMBER = "cycleNumber";

  private final Set<String> detailKeys;

  AuditAction(String... detailKeys) {
    this.detailKeys = Set.of(detailKeys);
  }

  /** The keys the action's {@code details} object may hold. */
  public Set<String> detailKeys() {
    return detailKeys;
  }
}
