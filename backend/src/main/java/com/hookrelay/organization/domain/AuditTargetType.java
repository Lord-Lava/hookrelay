package com.hookrelay.organization.domain;

/**
 * The kind of object an audit row's {@code target_id} identifies ({@code docs/AUTH_PLAN.md} step
 * A.3, ADR-031). A membership is identified by its member's user ID.
 */
public enum AuditTargetType {
  ORGANIZATION,
  MEMBERSHIP,
  INVITATION,
  PROJECT,
  API_KEY,
  ENDPOINT,
  SUBSCRIPTION,
  DELIVERY,
  USER
}
