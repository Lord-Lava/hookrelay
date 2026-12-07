package com.hookrelay.organization.domain;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * A stored row of {@code organization_audit_events} as the audit log shows it (step A.3 of {@code
 * docs/AUTH_PLAN.md}, H.6). The action and target type are the stored text, so a row written by a
 * newer build still reads.
 *
 * @param id the row ID
 * @param projectId the project the action concerned, or null
 * @param actorType {@code USER}, {@code OPERATOR} or {@code SYSTEM}
 * @param actorUserId the acting user, or null
 * @param actorEmail the acting user's stored email, or null (none, or a deleted user)
 * @param action the {@link AuditAction} name
 * @param targetType the {@link AuditTargetType} name
 * @param targetId the target, or null
 * @param details the allowlisted details object
 * @param requestId the request's correlation ID, or null
 * @param createdAt when the row was written
 */
public record AuditEvent(
    UUID id,
    UUID projectId,
    String actorType,
    UUID actorUserId,
    String actorEmail,
    String action,
    String targetType,
    UUID targetId,
    Map<String, Object> details,
    String requestId,
    Instant createdAt) {

  public AuditEvent {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(actorType, "actorType");
    Objects.requireNonNull(action, "action");
    Objects.requireNonNull(targetType, "targetType");
    Objects.requireNonNull(createdAt, "createdAt");
    // Not Map.copyOf: a details value written by an operator may be JSON null.
    details =
        Collections.unmodifiableMap(
            new LinkedHashMap<>(Objects.requireNonNull(details, "details")));
  }
}
