package com.hookrelay.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link Role} and {@link Permission}: the role-to-permission matrix of {@code
 * docs/AUTH_PLAN.md} Section 6.2 restated row by row, independently of the production code, the
 * permission list of Section 6.1, the ranks of the rank rule and the lower-case spelling. Tests
 * follow BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class RoleTest {

  // ==================== PERMISSION MATRIX TESTS (SECTION 6.2) ====================

  /** Each row is one row of the Section 6.2 table: permission, owner, admin, developer, viewer. */
  @ParameterizedTest(name = "{0}: owner {1}, admin {2}, developer {3}, viewer {4}")
  @CsvSource({
    "ORG_READ,          yes, yes, yes, yes",
    "ORG_UPDATE,        yes, yes, no,  no",
    "ORG_DEACTIVATE,    yes, no,  no,  no",
    "MEMBER_READ,       yes, yes, yes, yes",
    "MEMBER_MANAGE,     yes, yes, no,  no",
    "INVITATION_MANAGE, yes, yes, no,  no",
    "AUDIT_READ,        yes, yes, no,  no",
    "PROJECT_READ,      yes, yes, yes, yes",
    "PROJECT_MANAGE,    yes, yes, no,  no",
    "API_KEY_READ,      yes, yes, yes, yes",
    "API_KEY_MANAGE,    yes, yes, yes, no",
    "ENDPOINT_READ,     yes, yes, yes, yes",
    "ENDPOINT_WRITE,    yes, yes, yes, no",
    "EVENT_READ,        yes, yes, yes, yes",
    "DELIVERY_READ,     yes, yes, yes, yes",
    "DELIVERY_REPLAY,   yes, yes, yes, no",
    "USAGE_READ,        yes, yes, yes, yes",
    "BILLING_READ,      yes, yes, no,  no",
    "BILLING_MANAGE,    yes, no,  no,  no"
  })
  void givenRoleAndPermission_whenChecked_thenMatchesPlanMatrix(
      String permission, String owner, String admin, String developer, String viewer) {
    // Given: the plan's row, by name, so a renamed constant fails here
    Permission checked = Permission.valueOf(permission);
    Map<Role, Boolean> expected = new LinkedHashMap<>();
    expected.put(Role.OWNER, yes(owner));
    expected.put(Role.ADMIN, yes(admin));
    expected.put(Role.DEVELOPER, yes(developer));
    expected.put(Role.VIEWER, yes(viewer));

    // When / Then: allows() and permissions() agree with the row for every role
    expected.forEach((role, allowed) -> {
      assertThat(role.allows(checked)).as("%s %s", role, checked).isEqualTo(allowed);
      assertThat(role.permissions().contains(checked))
          .as("%s %s", role, checked)
          .isEqualTo(allowed);
    });
  }

  @Test
  void givenPermissionListOfSection61_whenComparedWithEnum_thenSameNamesInSameOrder() {
    // Given: Section 6.1 restated
    List<String> plan =
        List.of(
            "ORG_READ",
            "ORG_UPDATE",
            "ORG_DEACTIVATE",
            "MEMBER_READ",
            "MEMBER_MANAGE",
            "INVITATION_MANAGE",
            "AUDIT_READ",
            "PROJECT_READ",
            "PROJECT_MANAGE",
            "API_KEY_READ",
            "API_KEY_MANAGE",
            "ENDPOINT_READ",
            "ENDPOINT_WRITE",
            "EVENT_READ",
            "DELIVERY_READ",
            "DELIVERY_REPLAY",
            "USAGE_READ",
            "BILLING_READ",
            "BILLING_MANAGE");

    // When
    List<String> declared = Arrays.stream(Permission.values()).map(Enum::name).toList();

    // Then: every permission is a row of the matrix test above
    assertThat(declared).containsExactlyElementsOf(plan);
  }

  @Test
  void givenPermissionsOfRole_whenModified_thenRoleUnchanged() {
    // Given
    EnumSet<Permission> copy = Role.VIEWER.permissions();

    // When
    copy.add(Permission.BILLING_MANAGE);

    // Then
    assertThat(Role.VIEWER.allows(Permission.BILLING_MANAGE)).isFalse();
    assertThat(Role.VIEWER.permissions()).doesNotContain(Permission.BILLING_MANAGE);
  }

  // ==================== RANK TESTS ====================

  @ParameterizedTest
  @CsvSource({"OWNER, 4", "ADMIN, 3", "DEVELOPER, 2", "VIEWER, 1"})
  void givenRole_whenRanked_thenMatchesRankRule(Role role, int rank) {
    // When / Then
    assertThat(role.rank()).isEqualTo(rank);
  }

  // ==================== SPELLING TESTS ====================

  @ParameterizedTest
  @CsvSource({"OWNER, owner", "ADMIN, admin", "DEVELOPER, developer", "VIEWER, viewer"})
  void givenRole_whenWrittenAndRead_thenLowerCaseRoundTrip(Role role, String value) {
    // When
    String written = role.databaseValue();

    // Then
    assertThat(written).isEqualTo(value);
    assertThat(Role.fromDatabase(written)).isEqualTo(role);
    assertThat(Role.parse(written)).contains(role);
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"OWNER", "Owner", " owner", "owner ", "superuser", "billing"})
  void givenOtherSpelling_whenParsed_thenEmpty(String value) {
    // When / Then
    assertThat(Role.parse(value)).isEmpty();
  }

  @Test
  void givenUnknownDatabaseValue_whenFromDatabase_thenIllegalStateWithoutTheValue() {
    // When / Then
    assertThatThrownBy(() -> Role.fromDatabase("root"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageNotContaining("root");
  }

  @ParameterizedTest
  @EnumSource(Role.class)
  void givenEveryRole_whenListingPermissions_thenOrgReadAndMemberReadIncluded(Role role) {
    // When / Then: membership alone grants reading the organization and its members (Section 6.2)
    assertThat(role.permissions()).contains(Permission.ORG_READ, Permission.MEMBER_READ);
  }

  private static boolean yes(String cell) {
    return switch (cell) {
      case "yes" -> true;
      case "no" -> false;
      default -> throw new IllegalArgumentException("Matrix cell must be yes or no: " + cell);
    };
  }
}
