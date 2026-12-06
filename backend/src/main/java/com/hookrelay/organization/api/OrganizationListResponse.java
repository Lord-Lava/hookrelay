package com.hookrelay.organization.api;

import java.util.List;

/**
 * {@code GET /v1/console/organizations}: the caller's active organizations by name, at most 100.
 *
 * @param organizations the organizations
 */
public record OrganizationListResponse(List<OrganizationResponse> organizations) {}
