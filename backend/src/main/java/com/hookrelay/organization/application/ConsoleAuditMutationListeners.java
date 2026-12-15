package com.hookrelay.organization.application;

import com.hookrelay.auth.TenantContext;
import com.hookrelay.auth.console.ConsoleActionLimiter;
import com.hookrelay.console.ConsoleAction;
import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsoleMutationGuard;
import com.hookrelay.delivery.application.DeliveryMutationListener;
import com.hookrelay.endpoint.application.EndpointMutationListener;
import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditTargetType;
import com.hookrelay.project.application.ProjectNotFoundException;
import com.hookrelay.project.repository.ProjectRepository;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The console's side of the endpoint, subscription and replay mutations that the console mirrors of
 * the machine routes run through the existing services ({@code docs/AUTH_PLAN.md} step A.6, D;
 * Section 5.11). It acts only when {@link ConsoleContext} holds the caller of a console project
 * route; for a machine request (an API key) it does nothing: no lock, no audit row.
 *
 * <ul>
 *   <li>{@code before...}: the console mutation's first lock, {@link
 *       ConsoleMutationGuard#lockActiveOrganizationOfProject}: the project's organization row
 *       {@code FOR NO KEY UPDATE} while it is active, then the caller's membership and role re-read
 *       and the route's permission applied again (Section 5.6). A deactivation, a removal or a
 *       lowered role that committed after the permission interceptor's check turns the mutation
 *       into a 404 or 403 with nothing changed. Then the project row {@code FOR KEY SHARE} (lock
 *       order step 5): the lock that the audit row's composite foreign key takes at the end, taken
 *       before the service locks its own rows (Section 5.6). It was added when a machine endpoint
 *       creation held the project row {@code FOR UPDATE} and, waiting for the console change's
 *       endpoint row (the same URL in the active-URL unique index), deadlocked with the audit
 *       insert; since the creation locks the row {@code FOR NO KEY UPDATE} (second ADR-019
 *       amendment of 2026-12-15) that cycle cannot form, and the pre-lock keeps the lock order. A
 *       console secret rotation is first charged to the project's {@code endpoint-secret-rotate}
 *       quota (step A.8), before those locks (Section 5.6, "Combined order"): inside the rotation's
 *       transaction, so a rotation that fails is not charged. Machine rotations are never charged.
 *   <li>{@code on...}: one {@code organization_audit_events} row in the mutation's transaction,
 *       with the caller as the actor, the project as {@code project_id} and the endpoint or the
 *       delivery as the target. Subscriptions record their validated {@code eventType}, a replay
 *       its new {@code cycleNumber}; nothing else (no URL, description, secret or payload).
 * </ul>
 */
public class ConsoleAuditMutationListeners
    implements EndpointMutationListener, DeliveryMutationListener {

  private final ConsoleMutationGuard guard;
  private final ProjectRepository projects;
  private final OrganizationAuditService audit;
  private final ConsoleActionLimiter actionLimiter;
  private final SecurityMail mail;

  public ConsoleAuditMutationListeners(
      ConsoleMutationGuard guard,
      ProjectRepository projects,
      OrganizationAuditService audit,
      ConsoleActionLimiter actionLimiter,
      SecurityMail mail) {
    this.guard = guard;
    this.projects = projects;
    this.audit = audit;
    this.actionLimiter = actionLimiter;
    this.mail = Objects.requireNonNull(mail, "mail");
  }

  // ==================== ENDPOINTS AND SUBSCRIPTIONS ====================

  @Override
  public void beforeMutation(UUID projectId, EndpointMutation kind) {
    Objects.requireNonNull(kind, "kind");
    if (kind == EndpointMutation.ROTATE_SECRET && consoleCaller(projectId).isPresent()) {
      actionLimiter.acquire(ConsoleAction.ENDPOINT_SECRET_ROTATE, projectId);
    }
    lockForConsoleCaller(projectId);
  }

  @Override
  public void onEndpointCreated(UUID projectId, UUID endpointId) {
    recordEndpoint(projectId, endpointId, AuditAction.ENDPOINT_CREATED, Map.of());
  }

  @Override
  public void onEndpointUpdated(UUID projectId, UUID endpointId) {
    recordEndpoint(projectId, endpointId, AuditAction.ENDPOINT_UPDATED, Map.of());
  }

  @Override
  public void onEndpointEnabled(UUID projectId, UUID endpointId) {
    recordEndpoint(projectId, endpointId, AuditAction.ENDPOINT_ENABLED, Map.of());
  }

  @Override
  public void onEndpointDisabled(UUID projectId, UUID endpointId) {
    recordEndpoint(projectId, endpointId, AuditAction.ENDPOINT_DISABLED, Map.of());
  }

  @Override
  public void onEndpointDeleted(UUID projectId, UUID endpointId) {
    recordEndpoint(projectId, endpointId, AuditAction.ENDPOINT_DELETED, Map.of());
  }

  /**
   * The audit row for a console rotation, and for every rotation, console or machine, the
   * notification of the organization's owners and admins ({@code docs/EMAIL_PLAN.md} Section 8.1):
   * the project's organization and the actor (a user, or an API key named by its prefix) come from
   * the request's {@link TenantContext}. The notification never fails the rotation.
   */
  @Override
  public void onSecretRotated(UUID projectId, UUID endpointId, String endpointUrl) {
    recordEndpoint(projectId, endpointId, AuditAction.ENDPOINT_SECRET_ROTATED, Map.of());
    TenantContext.current()
        .filter(identity -> projectId.equals(identity.projectId()))
        .ifPresent(identity ->
            mail.secretRotated(
                identity.organizationId(), projectId, endpointId, endpointUrl, identity.actor()));
  }

  @Override
  public void onSubscriptionAdded(UUID projectId, UUID endpointId, String eventType) {
    recordEndpoint(
        projectId,
        endpointId,
        AuditAction.SUBSCRIPTION_ADDED,
        Map.of(AuditAction.EVENT_TYPE, Objects.requireNonNull(eventType, "eventType")));
  }

  @Override
  public void onSubscriptionRemoved(UUID projectId, UUID endpointId, String eventType) {
    recordEndpoint(
        projectId,
        endpointId,
        AuditAction.SUBSCRIPTION_REMOVED,
        Map.of(AuditAction.EVENT_TYPE, Objects.requireNonNull(eventType, "eventType")));
  }

  // ==================== REPLAY ====================

  @Override
  public void beforeReplay(UUID projectId) {
    lockForConsoleCaller(projectId);
  }

  @Override
  public void onReplayed(UUID projectId, UUID deliveryId, int newCycleNumber) {
    if (newCycleNumber < 1) {
      throw new IllegalArgumentException("A replay opens cycle 1 or later");
    }
    consoleCaller(projectId)
        .ifPresent(caller ->
            audit.record(
                caller.organizationId(),
                projectId,
                AuditAction.DELIVERY_REPLAYED,
                AuditTargetType.DELIVERY,
                Objects.requireNonNull(deliveryId, "deliveryId"),
                Map.of(AuditAction.CYCLE_NUMBER, Integer.toString(newCycleNumber))));
  }

  // ==================== HELPERS ====================

  /** The organization row, then the project row, for a console caller; nothing otherwise. */
  private void lockForConsoleCaller(UUID projectId) {
    Optional<ConsoleCaller> caller = consoleCaller(projectId);
    if (caller.isEmpty()) {
      return;
    }
    guard.lockActiveOrganizationOfProject(projectId);
    if (!projects.lockKeyShare(caller.get().organizationId(), projectId)) {
      throw new ProjectNotFoundException();
    }
  }

  private void recordEndpoint(
      UUID projectId, UUID endpointId, AuditAction action, Map<String, String> details) {
    consoleCaller(projectId)
        .ifPresent(caller ->
            audit.record(
                caller.organizationId(),
                projectId,
                action,
                AuditTargetType.ENDPOINT,
                Objects.requireNonNull(endpointId, "endpointId"),
                details));
  }

  /**
   * The caller of the console project route running on this thread, or empty for a machine request.
   *
   * @throws IllegalStateException for a console request whose route authorized another project (or
   *     none): a wiring fault, never a request the caller can make
   */
  private static Optional<ConsoleCaller> consoleCaller(UUID projectId) {
    Objects.requireNonNull(projectId, "projectId");
    Optional<ConsoleCaller> current = ConsoleContext.current();
    current.ifPresent(caller -> {
      if (!projectId.equals(caller.projectId())) {
        throw new IllegalStateException("The console route authorized another project");
      }
    });
    return current;
  }
}
