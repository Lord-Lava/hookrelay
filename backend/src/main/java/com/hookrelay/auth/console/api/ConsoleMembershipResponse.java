package com.hookrelay.auth.console.api;

import com.hookrelay.console.ConsoleMembershipQuery.MembershipSummary;
import java.util.UUID;

/**
 * One membership of {@code GET /v1/console/me} ({@code docs/openapi.yaml} schema {@code
 * ConsoleMembership}).
 *
 * @param organizationId the organization
 * @param organizationName its name
 * @param role the caller's role: {@code owner}, {@code admin}, {@code developer} or {@code viewer}
 */
public record ConsoleMembershipResponse(UUID organizationId, String organizationName, String role) {

  static ConsoleMembershipResponse of(MembershipSummary membership) {
    return new ConsoleMembershipResponse(
        membership.organizationId(),
        membership.organizationName(),
        membership.role().databaseValue());
  }
}
