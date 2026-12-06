package com.hookrelay.organization.application;

import com.hookrelay.console.ConsoleAuditLog;
import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditTargetType;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link ConsoleAuditLog} on {@link OrganizationAuditService} ({@code docs/AUTH_PLAN.md} step A.5,
 * Section 5.11): the project and API-key mutations of {@code project} and {@code auth.apikey}
 * become {@code organization_audit_events} rows with the project as {@code project_id}, the project
 * or the key as the target, and the console request's user as the actor. The audit service enforces
 * the transaction, the console request and the details allowlist.
 */
public class ConsoleAuditLogAdapter implements ConsoleAuditLog {

  private final OrganizationAuditService audit;

  public ConsoleAuditLogAdapter(OrganizationAuditService audit) {
    this.audit = audit;
  }

  @Override
  public void projectCreated(UUID organizationId, UUID projectId) {
    audit.record(
        organizationId,
        projectId,
        AuditAction.PROJECT_CREATED,
        AuditTargetType.PROJECT,
        projectId,
        Map.of());
  }

  @Override
  public void projectRenamed(UUID organizationId, UUID projectId) {
    audit.record(
        organizationId,
        projectId,
        AuditAction.PROJECT_RENAMED,
        AuditTargetType.PROJECT,
        projectId,
        Map.of());
  }

  @Override
  public void apiKeyCreated(UUID organizationId, UUID projectId, UUID apiKeyId, String keyPrefix) {
    audit.record(
        organizationId,
        projectId,
        AuditAction.API_KEY_CREATED,
        AuditTargetType.API_KEY,
        apiKeyId,
        Map.of(AuditAction.KEY_PREFIX, Objects.requireNonNull(keyPrefix, "keyPrefix")));
  }

  @Override
  public void apiKeyRevoked(UUID organizationId, UUID projectId, UUID apiKeyId) {
    audit.record(
        organizationId,
        projectId,
        AuditAction.API_KEY_REVOKED,
        AuditTargetType.API_KEY,
        apiKeyId,
        Map.of());
  }
}
