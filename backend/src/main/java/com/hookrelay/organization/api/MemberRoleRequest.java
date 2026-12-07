package com.hookrelay.organization.api;

import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.console.Role;

/**
 * The body of {@code PATCH /v1/console/organizations/{organizationId}/members/{userId}} ({@code
 * docs/openapi.yaml} schema {@code MemberRoleRequest}). Unknown properties are ignored.
 *
 * @param role the new role: {@code owner}, {@code admin}, {@code developer} or {@code viewer}
 */
public record MemberRoleRequest(String role) {

  /** The fixed detail of a refused role. */
  static final String ROLE_DETAIL = "role must be one of owner, admin, developer, viewer";

  /**
   * The requested role.
   *
   * @throws InvalidRequestException for anything but one of the four lower-case names
   */
  Role validatedRole() {
    return Role.parse(role).orElseThrow(() -> new InvalidRequestException(ROLE_DETAIL));
  }
}
