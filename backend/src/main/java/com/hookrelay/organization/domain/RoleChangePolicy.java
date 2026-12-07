package com.hookrelay.organization.domain;

import com.hookrelay.console.Role;
import java.util.Objects;

/**
 * Who may change or remove whose membership ({@code docs/AUTH_PLAN.md} Section 6.2, step A.3;
 * ADR-030), as pure functions. The last-owner invariant is not part of it: {@code
 * MembershipService} applies it under the organization row lock, and a deferred trigger enforces it
 * at commit.
 *
 * <p><b>Rank rule</b> (actor and target are different members): an owner may change or remove any
 * membership and grant any role; an admin may change or remove only a membership whose current role
 * ranks below admin (developer, viewer), and grant only such a role; a developer or viewer may
 * change or remove no other membership. Granting {@code owner} is therefore an owner-only action.
 *
 * <p><b>Self rule</b> (the actor is the target; it replaces the rank rule): any member may lower
 * their own role to any lower role, keep it (a no-op) and leave; raising one's own role is always
 * refused.
 *
 * <p><b>Invitation rule</b> (step A.4, H.1): an invitation grants its role as the rank rule lets
 * its creator grant it to a newcomer ({@link #mayInvite}). It is decided with the creator's current
 * role, so an invitation whose creator was removed or lowered stops granting what the creator no
 * longer may grant.
 */
public final class RoleChangePolicy {

  private RoleChangePolicy() {}

  /**
   * Whether {@code actor} may move a membership from {@code targetCurrent} to {@code targetNew}.
   *
   * @param self whether the membership is the actor's own; then {@code targetCurrent} is the
   *     actor's role
   */
  public static boolean mayChange(Role actor, Role targetCurrent, Role targetNew, boolean self) {
    Objects.requireNonNull(actor, "actor");
    Objects.requireNonNull(targetCurrent, "targetCurrent");
    Objects.requireNonNull(targetNew, "targetNew");
    if (self) {
      return actor == targetCurrent && targetNew.rank() <= targetCurrent.rank();
    }
    return switch (actor) {
      case OWNER -> true;
      case ADMIN -> belowAdmin(targetCurrent) && belowAdmin(targetNew);
      case DEVELOPER, VIEWER -> false;
    };
  }

  /**
   * Whether {@code actor} may remove a membership whose role is {@code target}.
   *
   * @param self whether the membership is the actor's own (leaving), which every role may
   */
  public static boolean mayRemove(Role actor, Role target, boolean self) {
    Objects.requireNonNull(actor, "actor");
    Objects.requireNonNull(target, "target");
    if (self) {
      return actor == target;
    }
    return switch (actor) {
      case OWNER -> true;
      case ADMIN -> belowAdmin(target);
      case DEVELOPER, VIEWER -> false;
    };
  }

  /**
   * Whether a member whose role is {@code actor} may invite a newcomer to {@code invited}: the rank
   * rule applied to a viewer-ranked newcomer, so owners invite anyone, admins developers and
   * viewers only, and developers and viewers no one.
   */
  public static boolean mayInvite(Role actor, Role invited) {
    return mayChange(actor, Role.VIEWER, invited, false);
  }

  private static boolean belowAdmin(Role role) {
    return role.rank() < Role.ADMIN.rank();
  }
}
