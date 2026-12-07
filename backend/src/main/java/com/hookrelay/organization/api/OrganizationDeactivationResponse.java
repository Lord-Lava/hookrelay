package com.hookrelay.organization.api;

import com.hookrelay.organization.application.OrganizationDeactivationService.Deactivation;
import java.time.Instant;

/**
 * The answer of a deactivation ({@code docs/openapi.yaml} schema {@code OrganizationDeactivation};
 * step A.7 of {@code docs/AUTH_PLAN.md}).
 *
 * @param deactivatedAt when it took effect
 * @param revokedApiKeys how many active API keys of its projects were revoked
 * @param revokedInvitations how many open invitations were revoked
 */
public record OrganizationDeactivationResponse(
    Instant deactivatedAt, int revokedApiKeys, int revokedInvitations) {

  static OrganizationDeactivationResponse of(Deactivation deactivation) {
    return new OrganizationDeactivationResponse(
        deactivation.deactivatedAt(),
        deactivation.revokedApiKeys(),
        deactivation.revokedInvitations());
  }
}
