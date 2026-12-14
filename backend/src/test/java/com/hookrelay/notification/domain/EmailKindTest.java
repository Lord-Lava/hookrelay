package com.hookrelay.notification.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** Unit tests of {@link EmailKind}: the catalogue of {@code docs/EMAIL_PLAN.md} Section 8.1. */
class EmailKindTest {

  @Test
  void givenCatalogue_whenCounted_thenElevenKinds() {
    // When / Then
    assertThat(EmailKind.values()).hasSize(11);
  }

  @Test
  void givenKinds_whenGroupedByPriority_thenMatchDecisionDE46() {
    // When
    Map<Integer, EnumSet<EmailKind>> byPriority =
        Arrays.stream(EmailKind.values())
            .collect(
                Collectors.groupingBy(
                    EmailKind::priority,
                    Collectors.toCollection(() -> EnumSet.noneOf(EmailKind.class))));

    // Then
    assertThat(byPriority)
        .containsOnlyKeys(1, 2, 3, 4)
        .containsEntry(
            1,
            EnumSet.of(
                EmailKind.API_KEY_CREATED,
                EmailKind.API_KEY_REVOKED,
                EmailKind.ENDPOINT_SIGNING_SECRET_ROTATED,
                EmailKind.MEMBER_ROLE_CHANGED,
                EmailKind.MEMBER_REMOVED,
                EmailKind.ORGANIZATION_DEACTIVATED,
                EmailKind.ACCOUNT_DELETION_REQUESTED))
        .containsEntry(2, EnumSet.of(EmailKind.INVITATION))
        .containsEntry(3, EnumSet.of(EmailKind.MEMBER_JOINED, EmailKind.MEMBER_LEFT))
        .containsEntry(4, EnumSet.of(EmailKind.INVITATION_REMINDER));
  }

  @Test
  void givenKinds_whenClassified_thenOnlyTheInvitationKindsAreNotSecurityKinds() {
    // When / Then
    assertThat(Arrays.stream(EmailKind.values()).filter(kind -> !kind.security()))
        .containsExactly(EmailKind.INVITATION, EmailKind.INVITATION_REMINDER);
    assertThat(EmailKind.INVITATION.subjectType()).isEqualTo(EmailSubjectType.INVITATION);
    assertThat(Arrays.stream(EmailKind.values()).filter(kind -> !kind.organizationScoped()))
        .containsExactly(EmailKind.ACCOUNT_DELETION_REQUESTED);
  }

  @Test
  void givenKinds_whenTagged_thenLowerCaseNamesMatchingTheColumnRule() {
    // When / Then
    assertThat(Arrays.stream(EmailKind.values()))
        .allSatisfy(kind -> {
          assertThat(kind.name()).matches("^[A-Z][A-Z0-9_]{2,47}$");
          assertThat(kind.tagValue()).isEqualTo(kind.name().toLowerCase(Locale.ROOT));
          assertThat(kind.templateVersion()).isEqualTo(1);
        });
  }
}
