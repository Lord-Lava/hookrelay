package com.hookrelay.organization.api;

import com.hookrelay.organization.domain.MemberOrganization;
import java.time.Instant;
import java.util.UUID;

/**
 * An organization as the console shows it to a member ({@code docs/openapi.yaml} schema {@code
 * Organization}).
 *
 * @param id the organization ID
 * @param name its name
 * @param role the caller's role in it
 * @param createdAt when it was created
 */
public record OrganizationResponse(UUID id, String name, String role, Instant createdAt) {

  static OrganizationResponse of(MemberOrganization membership) {
    return new OrganizationResponse(
        membership.organization().id(),
        membership.organization().name(),
        membership.role().databaseValue(),
        membership.organization().createdAt());
  }
}
