package com.hookrelay.organization.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.hookrelay.auth.user.UserStatus;
import com.hookrelay.notification.application.EmailNotificationService;
import com.hookrelay.notification.application.EmailSendPolicy.Decision;
import com.hookrelay.notification.application.EmailSendPolicy.EmailSendContext;
import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.organization.repository.EmailEligibilityRepository;
import com.hookrelay.organization.repository.EmailEligibilityRepository.Recipient;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests of {@link OrganizationEmailSendPolicy}, the send-time check ({@code
 * docs/EMAIL_PLAN.md} Section 8.2, D-E13, D-E64).
 */
@ExtendWith(MockitoExtension.class)
class OrganizationEmailSendPolicyTest {

  private static final UUID MESSAGE = UUID.randomUUID();
  private static final UUID ORGANIZATION = UUID.randomUUID();
  private static final UUID INVITATION = UUID.randomUUID();
  private static final UUID USER = UUID.randomUUID();
  private static final String ADDRESS = "member@example.com";
  private static final String HASH = "a".repeat(64);
  private static final Instant NOW = Instant.parse("2026-12-12T10:00:00Z");

  @Mock private EmailEligibilityRepository eligibility;
  @Mock private EmailNotificationService emails;

  @InjectMocks private OrganizationEmailSendPolicy policy;

  // ==================== INVITATION TESTS ====================

  @Test
  void givenOpenInvitationWithTheSameToken_whenInvitationDecided_thenAllowed() {
    // Given
    when(eligibility.openInvitationHasToken(ORGANIZATION, INVITATION, HASH, NOW))
        .thenReturn(Optional.of(true));

    // When
    Decision decision = policy.decide(invitation(EmailKind.INVITATION));

    // Then: the invitation email itself is not re-counted against the caps
    assertThat(decision).isEqualTo(Decision.ALLOW);
    verify(emails, never()).invitationRecipientLimit(any(), any(), any());
  }

  @ParameterizedTest
  @EnumSource(
      value = EmailKind.class,
      names = {"INVITATION", "INVITATION_REMINDER"})
  void givenClosedInvitation_whenDecided_thenRefusedAsClosed(EmailKind kind) {
    // Given: accepted, revoked, expired or of a deactivated organization
    when(eligibility.openInvitationHasToken(ORGANIZATION, INVITATION, HASH, NOW))
        .thenReturn(Optional.empty());

    // When / Then
    assertThat(policy.decide(invitation(kind)))
        .isEqualTo(new Decision.Refuse(CancelReason.INVITATION_CLOSED));
  }

  @Test
  void givenReplacedToken_whenDecided_thenRefusedAsReplaced() {
    // Given
    when(eligibility.openInvitationHasToken(ORGANIZATION, INVITATION, HASH, NOW))
        .thenReturn(Optional.of(false));

    // When / Then
    assertThat(policy.decide(invitation(EmailKind.INVITATION_REMINDER)))
        .isEqualTo(new Decision.Refuse(CancelReason.TOKEN_REPLACED));
  }

  @Test
  void givenInvitationWithoutFingerprint_whenDecided_thenRefusedWithoutARead() {
    // Given: a wiped row
    EmailSendContext wiped =
        new EmailSendContext(
            MESSAGE, EmailKind.INVITATION, ORGANIZATION, null, ADDRESS, INVITATION, null, NOW);

    // When / Then
    assertThat(policy.decide(wiped)).isEqualTo(new Decision.Refuse(CancelReason.INVITATION_CLOSED));
    verify(eligibility, never()).openInvitationHasToken(any(), any(), any(), any());
  }

  @Test
  void givenReminderBeyondTheRecipientCaps_whenDecided_thenRefusedAsLimited() {
    // Given
    when(eligibility.openInvitationHasToken(ORGANIZATION, INVITATION, HASH, NOW))
        .thenReturn(Optional.of(true));
    when(emails.invitationRecipientLimit(ADDRESS, ORGANIZATION, MESSAGE))
        .thenReturn(Optional.of(Duration.ofHours(3)));

    // When / Then
    assertThat(policy.decide(invitation(EmailKind.INVITATION_REMINDER)))
        .isEqualTo(new Decision.Refuse(CancelReason.RECIPIENT_LIMIT));
  }

  @Test
  void givenReminderWithinTheRecipientCaps_whenDecided_thenAllowed() {
    // Given
    when(eligibility.openInvitationHasToken(ORGANIZATION, INVITATION, HASH, NOW))
        .thenReturn(Optional.of(true));
    when(emails.invitationRecipientLimit(ADDRESS, ORGANIZATION, MESSAGE))
        .thenReturn(Optional.empty());

    // When / Then
    assertThat(policy.decide(invitation(EmailKind.INVITATION_REMINDER))).isEqualTo(Decision.ALLOW);
  }

  // ==================== USER-ADDRESSED TESTS ====================

  @Test
  void givenActiveVerifiedRecipientOfAnActiveOrganization_whenDecided_thenAllowed() {
    // Given
    when(eligibility.recipient(USER))
        .thenReturn(Optional.of(new Recipient(UserStatus.ACTIVE, true, false, ADDRESS)));
    when(eligibility.organizationActive(ORGANIZATION)).thenReturn(true);
    when(eligibility.member(ORGANIZATION, USER)).thenReturn(true);

    // When / Then
    assertThat(policy.decide(userMessage(EmailKind.API_KEY_CREATED, ADDRESS)))
        .isEqualTo(Decision.ALLOW);
  }

  @ParameterizedTest
  @EnumSource(
      value = EmailKind.class,
      names = {
        "MEMBER_JOINED",
        "MEMBER_ROLE_CHANGED",
        "MEMBER_REMOVED",
        "MEMBER_LEFT",
        "API_KEY_CREATED",
        "API_KEY_REVOKED",
        "ENDPOINT_SIGNING_SECRET_ROTATED"
      })
  void givenFormerMember_whenOrganizationMailDecided_thenRefusedAsIneligible(EmailKind kind) {
    // Given: removed, or left, after the mail was queued (features review M2)
    when(eligibility.recipient(USER))
        .thenReturn(Optional.of(new Recipient(UserStatus.ACTIVE, true, false, ADDRESS)));
    when(eligibility.organizationActive(ORGANIZATION)).thenReturn(true);
    when(eligibility.member(ORGANIZATION, USER)).thenReturn(false);

    // When / Then
    assertThat(policy.decide(userMessage(kind, ADDRESS)))
        .isEqualTo(new Decision.Refuse(CancelReason.RECIPIENT_INELIGIBLE));
  }

  @Test
  void givenRemovedMember_whenTheirOwnRemovalNoticeDecided_thenAllowedWithoutAMembershipRead() {
    // Given: the notice that tells a removed user so goes to a non-member by design
    when(eligibility.recipient(USER))
        .thenReturn(Optional.of(new Recipient(UserStatus.ACTIVE, true, false, ADDRESS)));
    when(eligibility.organizationActive(ORGANIZATION)).thenReturn(true);

    // When / Then: the removed user's copy is the MEMBER_REMOVED mail whose subject is its
    // recipient
    assertThat(
            policy.decide(
                new EmailSendContext(
                    MESSAGE,
                    EmailKind.MEMBER_REMOVED,
                    ORGANIZATION,
                    USER,
                    ADDRESS,
                    USER,
                    null,
                    NOW)))
        .isEqualTo(Decision.ALLOW);
    verify(eligibility, never()).member(any(), any());
  }

  @Test
  void givenChangedAddress_whenDecided_thenRefusedAsIneligible() {
    // Given
    when(eligibility.recipient(USER))
        .thenReturn(
            Optional.of(new Recipient(UserStatus.ACTIVE, true, false, "other@example.com")));

    // When / Then
    assertThat(policy.decide(userMessage(EmailKind.MEMBER_JOINED, ADDRESS)))
        .isEqualTo(new Decision.Refuse(CancelReason.RECIPIENT_INELIGIBLE));
  }

  @Test
  void givenUnverifiedRecipient_whenDecided_thenRefusedAsIneligible() {
    // Given
    when(eligibility.recipient(USER))
        .thenReturn(Optional.of(new Recipient(UserStatus.ACTIVE, false, false, ADDRESS)));

    // When / Then
    assertThat(policy.decide(userMessage(EmailKind.MEMBER_JOINED, ADDRESS)))
        .isEqualTo(new Decision.Refuse(CancelReason.RECIPIENT_INELIGIBLE));
  }

  @Test
  void givenConflictedRecipient_whenDecided_thenRefusedAsIneligible() {
    // Given
    when(eligibility.recipient(USER))
        .thenReturn(Optional.of(new Recipient(UserStatus.ACTIVE, true, true, ADDRESS)));

    // When / Then
    assertThat(policy.decide(userMessage(EmailKind.API_KEY_REVOKED, ADDRESS)))
        .isEqualTo(new Decision.Refuse(CancelReason.RECIPIENT_INELIGIBLE));
  }

  @ParameterizedTest
  @EnumSource(
      value = UserStatus.class,
      names = {"ACTIVE"},
      mode = EnumSource.Mode.EXCLUDE)
  void givenInactiveRecipient_whenDecided_thenRefusedAsIneligible(UserStatus status) {
    // Given
    when(eligibility.recipient(USER))
        .thenReturn(Optional.of(new Recipient(status, true, false, ADDRESS)));

    // When / Then
    assertThat(policy.decide(userMessage(EmailKind.MEMBER_ROLE_CHANGED, ADDRESS)))
        .isEqualTo(new Decision.Refuse(CancelReason.RECIPIENT_INELIGIBLE));
  }

  @ParameterizedTest
  @EnumSource(UserStatus.class)
  void givenAnyRecipientStatus_whenDeletionNoticeDecided_thenAllowed(UserStatus status) {
    // Given
    when(eligibility.recipient(USER))
        .thenReturn(Optional.of(new Recipient(status, false, false, null)));

    // When / Then
    assertThat(policy.decide(userMessage(EmailKind.ACCOUNT_DELETION_REQUESTED, ADDRESS)))
        .isEqualTo(Decision.ALLOW);
  }

  @Test
  void givenMissingRecipient_whenDecided_thenRefusedAsIneligible() {
    // Given
    when(eligibility.recipient(USER)).thenReturn(Optional.empty());

    // When / Then
    assertThat(policy.decide(userMessage(EmailKind.ACCOUNT_DELETION_REQUESTED, ADDRESS)))
        .isEqualTo(new Decision.Refuse(CancelReason.RECIPIENT_INELIGIBLE));
  }

  @Test
  void givenDeactivatedOrganization_whenOrganizationScopedKindDecided_thenRefused() {
    // Given
    when(eligibility.recipient(USER))
        .thenReturn(Optional.of(new Recipient(UserStatus.ACTIVE, true, false, ADDRESS)));
    when(eligibility.organizationActive(ORGANIZATION)).thenReturn(false);

    // When / Then
    assertThat(policy.decide(userMessage(EmailKind.MEMBER_JOINED, ADDRESS)))
        .isEqualTo(new Decision.Refuse(CancelReason.ORGANIZATION_DEACTIVATED));
  }

  @Test
  void givenDeactivatedOrganization_whenDeactivationNoticeDecided_thenAllowed() {
    // Given
    when(eligibility.recipient(USER))
        .thenReturn(Optional.of(new Recipient(UserStatus.ACTIVE, true, false, ADDRESS)));

    // When / Then
    assertThat(policy.decide(userMessage(EmailKind.ORGANIZATION_DEACTIVATED, ADDRESS)))
        .isEqualTo(Decision.ALLOW);
    verify(eligibility, never()).organizationActive(any());
    verify(eligibility, never()).member(any(), any());
  }

  private static EmailSendContext invitation(EmailKind kind) {
    return new EmailSendContext(MESSAGE, kind, ORGANIZATION, null, ADDRESS, INVITATION, HASH, NOW);
  }

  private static EmailSendContext userMessage(EmailKind kind, String address) {
    return new EmailSendContext(
        MESSAGE, kind, ORGANIZATION, USER, address, UUID.randomUUID(), null, NOW);
  }
}
