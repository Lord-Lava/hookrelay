package com.hookrelay.organization.application;

import com.hookrelay.auth.apikey.ApiKeyRepository;
import com.hookrelay.auth.console.ConsoleActionLimiter;
import com.hookrelay.auth.console.ConsoleRateLimitedException;
import com.hookrelay.console.ConsoleAction;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditTargetType;
import com.hookrelay.organization.domain.Organization;
import com.hookrelay.organization.repository.InvitationRepository;
import com.hookrelay.organization.repository.OrganizationRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;

/**
 * Deactivates an organization ({@code docs/AUTH_PLAN.md} step A.7, H.3; decision D-A12, ADR-032):
 * the owner's stop of all use at once. One transaction:
 *
 * <ol>
 *   <li>the organization's {@code organization-deactivate} quota is charged (step A.8,
 *       charge-on-success: a deactivation that fails rolls the charge back), before any lock;
 *   <li>the organization row {@code FOR NO KEY UPDATE} while it is active, with the caller's role
 *       re-read ({@link OrganizationMutationGuard}, {@code ORG_DEACTIVATE}: owners only); a
 *       deactivated organization or a removed caller is 404, a lowered role 403. (From {@code
 *       docs/BILLING_PLAN.md} B.6 on, the billing deactivation guard runs here, after the
 *       organization lock and before {@code billing_accounts}.)
 *   <li>{@code confirmName}, trimmed, must be the stored name exactly, otherwise 400 and nothing
 *       changes;
 *   <li>{@code deactivated_at} and {@code deactivated_by_user_id} are set; every active API key of
 *       its projects and every open invitation is revoked by the caller; one {@code
 *       ORGANIZATION_DEACTIVATED} audit row records the two counts.
 * </ol>
 *
 * <p>Endpoints, subscriptions, events, deliveries and the dispatcher are untouched: accepted work
 * reaches its terminal states and ages out through retention (G1). Memberships stay for the audit
 * history and an operator's reactivation ({@code docs/identity-operations.md}). Every console route
 * of the organization and its projects answers 404 from the commit on (the membership lookup
 * excludes deactivated organizations), and each revoked key 401 on its next request.
 */
public class OrganizationDeactivationService {

  private final OrganizationRepository organizations;
  private final InvitationRepository invitations;
  private final ApiKeyRepository apiKeys;
  private final OrganizationMutationGuard guard;
  private final OrganizationAuditService audit;
  private final ConsoleActionLimiter actionLimiter;
  private final InvitationMail mail;
  private final SecurityMail security;

  public OrganizationDeactivationService(
      OrganizationRepository organizations,
      InvitationRepository invitations,
      ApiKeyRepository apiKeys,
      OrganizationMutationGuard guard,
      OrganizationAuditService audit,
      ConsoleActionLimiter actionLimiter,
      InvitationMail mail,
      SecurityMail security) {
    this.mail = Objects.requireNonNull(mail, "mail");
    this.security = Objects.requireNonNull(security, "security");
    this.organizations = organizations;
    this.invitations = invitations;
    this.apiKeys = apiKeys;
    this.guard = guard;
    this.audit = audit;
    this.actionLimiter = actionLimiter;
  }

  /**
   * Deactivates the authorized organization.
   *
   * @param confirmName the name the caller typed, or null
   * @return when it was deactivated and what was revoked
   * @throws ConsoleRateLimitedException when the organization's deactivation quota is used
   * @throws OrganizationNotFoundException when it was deactivated, or the caller removed, after the
   *     permission check
   * @throws InsufficientRoleException when the caller is no longer an owner
   * @throws ConfirmationMismatchException when {@code confirmName} is not the current name
   */
  @Transactional
  public Deactivation deactivate(UUID organizationId, String confirmName) {
    actionLimiter.acquire(ConsoleAction.ORGANIZATION_DEACTIVATE, organizationId);
    guard.lockForCaller(organizationId);
    Organization current =
        organizations.findActive(organizationId).orElseThrow(OrganizationNotFoundException::new);
    if (confirmName == null || !current.name().equals(confirmName.strip())) {
      throw new ConfirmationMismatchException();
    }
    UUID actor = ConsoleContext.require().userId();
    Instant deactivatedAt =
        organizations
            .deactivate(organizationId, actor)
            .orElseThrow(OrganizationNotFoundException::new);
    int revokedApiKeys = apiKeys.revokeAllOfOrganization(organizationId, actor);
    List<UUID> revoked = invitations.revokeAllOpen(organizationId, actor);
    // Their waiting mails go with them (docs/EMAIL_PLAN.md Section 8.4, R7)
    mail.cancel(organizationId, revoked, CancelReason.ORGANIZATION_DEACTIVATED);
    int revokedInvitations = revoked.size();
    audit.record(
        organizationId,
        null,
        AuditAction.ORGANIZATION_DEACTIVATED,
        AuditTargetType.ORGANIZATION,
        organizationId,
        Map.of(
            AuditAction.REVOKED_API_KEYS,
            Integer.toString(revokedApiKeys),
            AuditAction.REVOKED_INVITATIONS,
            Integer.toString(revokedInvitations)));
    // The owners and admins as they are now (memberships stay); never fails the deactivation
    security.organizationDeactivated(
        organizationId, current.name(), actor, revokedApiKeys, revokedInvitations);
    return new Deactivation(deactivatedAt, revokedApiKeys, revokedInvitations);
  }

  /**
   * The outcome of a deactivation.
   *
   * @param deactivatedAt when it took effect (database clock)
   * @param revokedApiKeys how many active API keys were revoked
   * @param revokedInvitations how many open invitations were revoked
   */
  public record Deactivation(Instant deactivatedAt, int revokedApiKeys, int revokedInvitations) {}
}
