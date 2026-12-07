package com.hookrelay.organization.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.console.Role;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link RoleChangePolicy}. The expected values are derived here from the text
 * of {@code docs/AUTH_PLAN.md} Section 6.2, independently of the production code: the rank rule
 * with its own rank table for the 4 x 4 x 4 changes and 4 x 4 removals of another member, and the
 * self table restated row by row for the 4 x 5 self combinations. Tests follow BDD naming
 * convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class RoleChangePolicyTest {

  /** Section 6.2: "Role.rank(): owner 4, admin 3, developer 2, viewer 1", restated. */
  private static final Map<Role, Integer> PLAN_RANK =
      Map.of(Role.OWNER, 4, Role.ADMIN, 3, Role.DEVELOPER, 2, Role.VIEWER, 1);

  // ==================== RANK RULE TESTS (ANOTHER MEMBER) ====================

  static Stream<Arguments> otherMemberChanges() {
    List<Arguments> cases = new ArrayList<>();
    for (Role actor : Role.values()) {
      for (Role current : Role.values()) {
        for (Role next : Role.values()) {
          cases.add(Arguments.of(actor, current, next, rankRuleAllowsChange(actor, current, next)));
        }
      }
    }
    return cases.stream();
  }

  @ParameterizedTest(name = "{0} moves another {1} to {2}: {3}")
  @MethodSource("otherMemberChanges")
  void givenActorTargetAndNewRole_whenMayChange_thenMatchesRankRule(
      Role actor, Role current, Role next, boolean expected) {
    // When
    boolean allowed = RoleChangePolicy.mayChange(actor, current, next, false);

    // Then
    assertThat(allowed).isEqualTo(expected);
  }

  static Stream<Arguments> otherMemberRemovals() {
    List<Arguments> cases = new ArrayList<>();
    for (Role actor : Role.values()) {
      for (Role target : Role.values()) {
        cases.add(Arguments.of(actor, target, rankRuleAllowsRemoval(actor, target)));
      }
    }
    return cases.stream();
  }

  @ParameterizedTest(name = "{0} removes another {1}: {2}")
  @MethodSource("otherMemberRemovals")
  void givenActorAndTarget_whenMayRemove_thenMatchesRankRule(
      Role actor, Role target, boolean expected) {
    // When
    boolean allowed = RoleChangePolicy.mayRemove(actor, target, false);

    // Then
    assertThat(allowed).isEqualTo(expected);
  }

  @Test
  void givenRankRule_whenEnumerated_thenSixtyFourChangesAndSixteenRemovals() {
    // When / Then: the parameterized sources above cover every combination exactly once
    assertThat(otherMemberChanges().count()).isEqualTo(64);
    assertThat(otherMemberRemovals().count()).isEqualTo(16);
  }

  // ==================== SELF RULE TESTS (THE SELF TABLE OF SECTION 6.2) ====================

  /**
   * The self table: actor's current role, requested role, plan cell. "no-op" (200 without a change)
   * and "allowed" (the last-owner check aside) are permitted; "403" is refused.
   */
  @ParameterizedTest(name = "{0} sets own role to {1}: {2}")
  @CsvSource({
    "OWNER,     OWNER,     no-op",
    "OWNER,     ADMIN,     allowed",
    "OWNER,     DEVELOPER, allowed",
    "OWNER,     VIEWER,    allowed",
    "ADMIN,     OWNER,     403",
    "ADMIN,     ADMIN,     no-op",
    "ADMIN,     DEVELOPER, allowed",
    "ADMIN,     VIEWER,    allowed",
    "DEVELOPER, OWNER,     403",
    "DEVELOPER, ADMIN,     403",
    "DEVELOPER, DEVELOPER, no-op",
    "DEVELOPER, VIEWER,    allowed",
    "VIEWER,    OWNER,     403",
    "VIEWER,    ADMIN,     403",
    "VIEWER,    DEVELOPER, 403",
    "VIEWER,    VIEWER,    no-op"
  })
  void givenSelfChange_whenMayChange_thenMatchesSelfTable(Role actor, Role next, String cell) {
    // Given
    boolean expected =
        switch (cell) {
          case "no-op", "allowed" -> true;
          case "403" -> false;
          default -> throw new IllegalArgumentException("Unknown self-table cell " + cell);
        };

    // When
    boolean allowed = RoleChangePolicy.mayChange(actor, actor, next, true);

    // Then
    assertThat(allowed).isEqualTo(expected);
  }

  @ParameterizedTest
  @EnumSource(Role.class)
  void givenSelfLeave_whenMayRemove_thenAllowedForEveryRole(Role actor) {
    // When / Then: the self table's "leave" column is "allowed" for every role
    assertThat(RoleChangePolicy.mayRemove(actor, actor, true)).isTrue();
  }

  @Test
  void givenSelfFlagWithAnotherCurrentRole_whenChecked_thenRefused() {
    // When / Then: a self change must describe the actor's own membership
    assertThat(RoleChangePolicy.mayChange(Role.VIEWER, Role.OWNER, Role.VIEWER, true)).isFalse();
    assertThat(RoleChangePolicy.mayRemove(Role.VIEWER, Role.OWNER, true)).isFalse();
  }

  // ==================== THE RULE TEXT, RESTATED ====================

  // ==================== INVITATION RULE TESTS ====================

  @ParameterizedTest(name = "{0} invites {1}: {2}")
  @CsvSource({
    "OWNER, OWNER, true",
    "OWNER, ADMIN, true",
    "OWNER, DEVELOPER, true",
    "OWNER, VIEWER, true",
    "ADMIN, OWNER, false",
    "ADMIN, ADMIN, false",
    "ADMIN, DEVELOPER, true",
    "ADMIN, VIEWER, true",
    "DEVELOPER, OWNER, false",
    "DEVELOPER, ADMIN, false",
    "DEVELOPER, DEVELOPER, false",
    "DEVELOPER, VIEWER, false",
    "VIEWER, OWNER, false",
    "VIEWER, ADMIN, false",
    "VIEWER, DEVELOPER, false",
    "VIEWER, VIEWER, false"
  })
  void givenActorAndInvitedRole_whenMayInvite_thenOwnersAnyoneAdminsBelowAdminOthersNoOne(
      Role actor, Role invited, boolean expected) {
    // When
    boolean allowed = RoleChangePolicy.mayInvite(actor, invited);

    // Then: AUTH_PLAN A.4 H.1, "admins may invite developer and viewer only; owners anyone"
    assertThat(allowed).isEqualTo(expected);
  }

  /**
   * "An actor may change or remove a target membership ... only when: the actor is an owner; or the
   * actor is an admin, the target's current role rank is below 3 and the new role rank is below 3."
   */
  private static boolean rankRuleAllowsChange(Role actor, Role current, Role next) {
    if (actor == Role.OWNER) {
      return true;
    }
    return actor == Role.ADMIN && PLAN_RANK.get(current) < 3 && PLAN_RANK.get(next) < 3;
  }

  /** The same rule for a removal: there is no new role. */
  private static boolean rankRuleAllowsRemoval(Role actor, Role target) {
    if (actor == Role.OWNER) {
      return true;
    }
    return actor == Role.ADMIN && PLAN_RANK.get(target) < 3;
  }
}
