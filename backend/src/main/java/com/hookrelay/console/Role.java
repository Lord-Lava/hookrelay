package com.hookrelay.console;

import static com.hookrelay.console.Permission.API_KEY_MANAGE;
import static com.hookrelay.console.Permission.API_KEY_READ;
import static com.hookrelay.console.Permission.AUDIT_READ;
import static com.hookrelay.console.Permission.BILLING_MANAGE;
import static com.hookrelay.console.Permission.BILLING_READ;
import static com.hookrelay.console.Permission.DELIVERY_READ;
import static com.hookrelay.console.Permission.DELIVERY_REPLAY;
import static com.hookrelay.console.Permission.ENDPOINT_READ;
import static com.hookrelay.console.Permission.ENDPOINT_WRITE;
import static com.hookrelay.console.Permission.EVENT_READ;
import static com.hookrelay.console.Permission.INVITATION_MANAGE;
import static com.hookrelay.console.Permission.MEMBER_MANAGE;
import static com.hookrelay.console.Permission.MEMBER_READ;
import static com.hookrelay.console.Permission.ORG_DEACTIVATE;
import static com.hookrelay.console.Permission.ORG_READ;
import static com.hookrelay.console.Permission.ORG_UPDATE;
import static com.hookrelay.console.Permission.PROJECT_MANAGE;
import static com.hookrelay.console.Permission.PROJECT_READ;
import static com.hookrelay.console.Permission.USAGE_READ;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * The role of an organization membership ({@code organization_memberships.role}; {@code
 * docs/AUTH_PLAN.md} Section 6.2, step A.3; ADR-030). The role-to-permission matrix lives here, in
 * code, and is restated row by row in {@code RoleTest}; changing it means changing the plan, the
 * enum and the test together.
 *
 * <p>{@link #rank()} orders the roles for the rank rule of membership changes (owner 4, admin 3,
 * developer 2, viewer 1; {@code RoleChangePolicy}). The database and the console API spell a role
 * in lower case ({@link #databaseValue()}).
 */
public enum Role {
  OWNER(
      4,
      EnumSet.of(
          ORG_READ,
          ORG_UPDATE,
          ORG_DEACTIVATE,
          MEMBER_READ,
          MEMBER_MANAGE,
          INVITATION_MANAGE,
          AUDIT_READ,
          PROJECT_READ,
          PROJECT_MANAGE,
          API_KEY_READ,
          API_KEY_MANAGE,
          ENDPOINT_READ,
          ENDPOINT_WRITE,
          EVENT_READ,
          DELIVERY_READ,
          DELIVERY_REPLAY,
          USAGE_READ,
          BILLING_READ,
          BILLING_MANAGE)),
  ADMIN(
      3,
      EnumSet.of(
          ORG_READ,
          ORG_UPDATE,
          MEMBER_READ,
          MEMBER_MANAGE,
          INVITATION_MANAGE,
          AUDIT_READ,
          PROJECT_READ,
          PROJECT_MANAGE,
          API_KEY_READ,
          API_KEY_MANAGE,
          ENDPOINT_READ,
          ENDPOINT_WRITE,
          EVENT_READ,
          DELIVERY_READ,
          DELIVERY_REPLAY,
          USAGE_READ,
          BILLING_READ)),
  DEVELOPER(
      2,
      EnumSet.of(
          ORG_READ,
          MEMBER_READ,
          PROJECT_READ,
          API_KEY_READ,
          API_KEY_MANAGE,
          ENDPOINT_READ,
          ENDPOINT_WRITE,
          EVENT_READ,
          DELIVERY_READ,
          DELIVERY_REPLAY,
          USAGE_READ)),
  VIEWER(
      1,
      EnumSet.of(
          ORG_READ,
          MEMBER_READ,
          PROJECT_READ,
          API_KEY_READ,
          ENDPOINT_READ,
          EVENT_READ,
          DELIVERY_READ,
          USAGE_READ));

  private final int rank;
  private final Set<Permission> permissions;

  Role(int rank, EnumSet<Permission> permissions) {
    this.rank = rank;
    this.permissions = permissions;
  }

  /** The rank of the rank rule: owner 4, admin 3, developer 2, viewer 1. */
  public int rank() {
    return rank;
  }

  /** The permissions of this role, as a new set the caller may change. */
  public EnumSet<Permission> permissions() {
    return EnumSet.copyOf(permissions);
  }

  /** Whether this role holds {@code permission}. */
  public boolean allows(Permission permission) {
    return permissions.contains(permission);
  }

  /** The lower-case spelling of the database and the console API, for example {@code owner}. */
  public String databaseValue() {
    return name().toLowerCase(Locale.ROOT);
  }

  /**
   * The role a stored {@code organization_memberships.role} names.
   *
   * @throws IllegalStateException for any other value: the column's CHECK allows only the four
   *     lower-case names, so another value is a corrupt row, not input
   */
  public static Role fromDatabase(String value) {
    return parse(value)
        .orElseThrow(() -> new IllegalStateException("Unknown membership role in the database"));
  }

  /** The role {@code value} spells exactly in lower case, or empty for anything else. */
  public static Optional<Role> parse(String value) {
    if (value == null) {
      return Optional.empty();
    }
    for (Role role : values()) {
      if (role.databaseValue().equals(value)) {
        return Optional.of(role);
      }
    }
    return Optional.empty();
  }
}
