package com.hookrelay.organization.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.hookrelay.console.Role;
import com.hookrelay.notification.application.EmailComposer;
import com.hookrelay.notification.application.EmailNotificationService;
import com.hookrelay.notification.application.EmailNotificationService.QueuedEmail;
import com.hookrelay.notification.application.NotificationEmailProperties;
import com.hookrelay.notification.application.NotificationEmailProperties.Budget;
import com.hookrelay.notification.application.NotificationEmailProperties.Invitations;
import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.notification.domain.EmailSubjectType;
import com.hookrelay.notification.infrastructure.resend.ResendProperties;
import com.hookrelay.notification.template.DashboardLinks;
import com.hookrelay.organization.domain.Invitation;
import com.hookrelay.organization.domain.InvitationStatus;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests of {@link InvitationMail} ({@code docs/EMAIL_PLAN.md} Sections 8 and 15, E3;
 * D-E05, D-E12, D-E39, D-E40).
 */
@ExtendWith(MockitoExtension.class)
class InvitationMailTest {

  private static final Instant NOW = Instant.parse("2026-12-12T10:00:00Z");
  private static final String TOKEN = "hri_" + "T".repeat(43);
  private static final String HASH = "b".repeat(64);
  private static final UUID ORGANIZATION = UUID.randomUUID();

  @Mock private EmailNotificationService emails;

  // ==================== QUEUE TESTS ====================

  @Test
  void givenSevenDayInvitation_whenQueued_thenInvitationNowAndReminderAfterThreeDays() {
    // Given
    InvitationMail mail = mail(new Invitations(null, null));
    Invitation invitation = invitation(Duration.ofDays(7), "inviter@example.com");

    // When
    mail.queue(invitation, "Acme", TOKEN, HASH);

    // Then
    ArgumentCaptor<QueuedEmail> queued = ArgumentCaptor.forClass(QueuedEmail.class);
    verify(emails, times(2)).enqueue(queued.capture());
    QueuedEmail first = queued.getAllValues().get(0);
    QueuedEmail reminder = queued.getAllValues().get(1);
    assertThat(first.kind()).isEqualTo(EmailKind.INVITATION);
    assertThat(first.firstDue()).isNull();
    assertThat(first.dedupeKey()).isEqualTo("INVITATION:" + invitation.id());
    assertThat(first.subjectId()).isEqualTo(invitation.id());
    assertThat(first.subjectFingerprint()).isEqualTo(HASH);
    assertThat(first.kindDeadline()).isEqualTo(invitation.expiresAt());
    assertThat(first.recipientUserId()).isNull();
    assertThat(first.envelope().to()).isEqualTo("invitee@example.com");
    assertThat(first.envelope().text())
        .contains("inviter@example.com invited you to join Acme")
        .contains("#token=" + TOKEN);
    assertThat(reminder.kind()).isEqualTo(EmailKind.INVITATION_REMINDER);
    assertThat(reminder.firstDue()).isEqualTo(NOW.plus(Duration.ofHours(72)));
    assertThat(reminder.dedupeKey()).isEqualTo("INVITATION_REMINDER:" + invitation.id());
    assertThat(reminder.kindDeadline()).isEqualTo(invitation.expiresAt());
  }

  @Test
  void givenDeletedInviter_whenQueued_thenNeutralInviterPhrase() {
    // Given
    InvitationMail mail = mail(new Invitations(Duration.ZERO, null));

    // When
    mail.queue(invitation(Duration.ofDays(7), null), "Acme", TOKEN, HASH);

    // Then
    ArgumentCaptor<QueuedEmail> queued = ArgumentCaptor.forClass(QueuedEmail.class);
    verify(emails).enqueue(queued.capture());
    assertThat(queued.getValue().envelope().text())
        .startsWith("A member of the organization invited you");
  }

  @ParameterizedTest
  @CsvSource({
    // validity, reminder expected: 72 h + 24 h = 96 h is the shortest validity with a reminder
    "PT95H59M, false",
    "PT96H, true",
    "PT96H1M, true",
    "PT24H, false"
  })
  void givenValidity_whenQueued_thenReminderOnlyWhenEnoughRemains(
      Duration validity, boolean reminder) {
    // Given
    InvitationMail mail = mail(new Invitations(null, null));

    // When
    mail.queue(invitation(validity, "inviter@example.com"), "Acme", TOKEN, HASH);

    // Then
    verify(emails, times(reminder ? 2 : 1)).enqueue(any());
  }

  @Test
  void givenRemindersOff_whenQueued_thenInvitationOnly() {
    // Given
    InvitationMail mail = mail(new Invitations(Duration.ZERO, null));

    // When
    mail.queue(invitation(Duration.ofDays(29), "inviter@example.com"), "Acme", TOKEN, HASH);

    // Then
    verify(emails, times(1)).enqueue(any());
  }

  // ==================== CANCEL AND STATE TESTS ====================

  @Test
  void givenInvitations_whenCancelled_thenSubjectsCancelledInTheOrganization() {
    // Given
    InvitationMail mail = mail(new Invitations(null, null));
    List<UUID> ids = List.of(UUID.randomUUID(), UUID.randomUUID());

    // When
    mail.cancel(ORGANIZATION, ids, CancelReason.INVITATION_CLOSED);

    // Then
    verify(emails)
        .cancelForSubjects(
            ORGANIZATION, EmailSubjectType.INVITATION, ids, CancelReason.INVITATION_CLOSED);
  }

  @Test
  void givenNoInvitations_whenCancelledOrStatesRead_thenNoStatement() {
    // Given
    InvitationMail mail = mail(new Invitations(null, null));

    // When
    mail.cancel(ORGANIZATION, List.of(), CancelReason.INVITATION_CLOSED);

    // Then
    assertThat(mail.deliveryStates(ORGANIZATION, List.of())).isEmpty();
    verify(emails, never()).cancelForSubjects(any(), any(), anyCollection(), any());
    verify(emails, never()).invitationDeliveryStates(any(), anyCollection());
  }

  @Test
  void givenAddress_whenRecipientLimitAsked_thenNothingExcluded() {
    // Given
    InvitationMail mail = mail(new Invitations(null, null));

    // When
    mail.recipientLimit(ORGANIZATION, "invitee@example.com");

    // Then
    verify(emails).invitationRecipientLimit("invitee@example.com", ORGANIZATION, null);
  }

  private InvitationMail mail(Invitations invitations) {
    NotificationEmailProperties properties =
        new NotificationEmailProperties(
            true,
            null,
            "notifications@notify.example.com",
            null,
            null,
            null,
            "test",
            null,
            null,
            null,
            new Budget(0, 0),
            invitations,
            null,
            null,
            new ResendProperties(
                "https://127.0.0.1:1", "re_synthetic_not_a_secret", null, null, null, null, null));
    return new InvitationMail(
        emails,
        new EmailComposer(properties),
        new DashboardLinks("https://app.example.com"),
        properties,
        Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private static Invitation invitation(Duration validity, String inviterEmail) {
    return new Invitation(
        UUID.randomUUID(),
        ORGANIZATION,
        "invitee@example.com",
        Role.DEVELOPER,
        InvitationStatus.PENDING,
        NOW,
        NOW.plus(validity),
        UUID.randomUUID(),
        inviterEmail);
  }
}
