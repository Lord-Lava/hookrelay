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
  PROJECT_CREATED,
  PROJECT_RENAMED,
  API_KEY_CREATED,
  API_KEY_REVOKED,
  ENDPOINT_CREATED,
  ENDPOINT_UPDATED,
  ENDPOINT_ENABLED,
  ENDPOINT_DISABLED,
  ENDPOINT_DELETED,
  ENDPOINT_SECRET_ROTATED,
  SUBSCRIPTION_ADDED,
  SUBSCRIPTION_REMOVED,
  DELIVERY_REPLAYED,
  USER_DELETED;

  private final Set<String> detailKeys;

  AuditAction(String... detailKeys) {
    this.detailKeys = Set.of(detailKeys);
  }

  /** The keys the action's {@code details} object may hold. */
  public Set<String> detailKeys() {
    return detailKeys;
  }
}
