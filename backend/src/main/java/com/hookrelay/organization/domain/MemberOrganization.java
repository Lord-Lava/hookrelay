package com.hookrelay.organization.domain;

import com.hookrelay.console.Role;
import java.util.Objects;

/**
 * An active organization together with the role of the user it was read for.
 *
 * @param organization the organization
 * @param role the user's role in it
 */
public record MemberOrganization(Organization organization, Role role) {

  public MemberOrganization {
    Objects.requireNonNull(organization, "organization");
    Objects.requireNonNull(role, "role");
  }
}
