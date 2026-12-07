package com.hookrelay.organization.api;

/**
 * The body of {@code POST /v1/console/organizations/{organizationId}/deactivate} ({@code
 * docs/openapi.yaml} schema {@code OrganizationDeactivationRequest}; step A.7 of {@code
 * docs/AUTH_PLAN.md}). The organization is the path's, authorized through the caller's membership;
 * an unknown property is ignored.
 *
 * @param confirmName the organization's current name, which the owner types to confirm; compared
 *     exactly after trimming
 */
public record OrganizationDeactivationRequest(String confirmName) {}
