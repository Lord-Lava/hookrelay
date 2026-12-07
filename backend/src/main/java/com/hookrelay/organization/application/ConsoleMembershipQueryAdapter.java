package com.hookrelay.organization.application;

import com.hookrelay.console.ConsoleMembershipQuery;
import com.hookrelay.organization.repository.OrganizationRepository;
import java.util.List;
import java.util.UUID;

/**
 * The memberships of {@code GET /v1/console/me} ({@code docs/AUTH_PLAN.md} step A.3, F), for the
 * {@code auth} package through the leaf interface {@link ConsoleMembershipQuery} (Section 5.11):
 * one statement keyed by the caller's own user ID, deactivated organizations excluded.
 */
public class ConsoleMembershipQueryAdapter implements ConsoleMembershipQuery {

  private final OrganizationRepository organizations;

  public ConsoleMembershipQueryAdapter(OrganizationRepository organizations) {
    this.organizations = organizations;
  }

  @Override
  public List<MembershipSummary> activeMembershipsOf(UUID userId) {
    return organizations.activeOrganizationsOf(userId, MAX_LISTED).stream()
        .map(membership ->
            new MembershipSummary(
                membership.organization().id(),
                membership.organization().name(),
                membership.role()))
        .toList();
  }
}
