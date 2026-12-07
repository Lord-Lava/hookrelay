package com.hookrelay.organization.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.hookrelay.organization.domain.AuditEvent;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * One row of the organization audit log ({@code docs/openapi.yaml} schema {@code AuditEvent}).
 * {@code details} is the allowlisted object of the action, never free text, secrets or payloads.
 *
 * @param id the row ID
 * @param action the action, for example {@code MEMBERSHIP_ROLE_CHANGED}
 * @param targetType the kind of target, for example {@code MEMBERSHIP}
 * @param targetId the target, or null
 * @param projectId the project concerned, or null
 * @param actor who performed it
 * @param details the action's details
 * @param requestId the request's correlation ID, or null
 * @param createdAt when it was recorded
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AuditEventResponse(
    UUID id,
    String action,
    String targetType,
    UUID targetId,
    UUID projectId,
    AuditActorResponse actor,
    Map<String, Object> details,
    String requestId,
    Instant createdAt) {

  static AuditEventResponse of(AuditEvent event) {
    return new AuditEventResponse(
        event.id(),
        event.action(),
        event.targetType(),
        event.targetId(),
        event.projectId(),
        new AuditActorResponse(event.actorType(), event.actorUserId(), event.actorEmail()),
        event.details(),
        event.requestId(),
        event.createdAt());
  }
}
