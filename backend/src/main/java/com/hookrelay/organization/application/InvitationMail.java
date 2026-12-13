package com.hookrelay.organization.application;

import com.hookrelay.notification.application.EmailComposer;
import com.hookrelay.notification.application.EmailNotificationService;
import com.hookrelay.notification.application.EmailNotificationService.QueuedEmail;
import com.hookrelay.notification.application.NotificationEmailProperties;
import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.notification.domain.EmailEnvelope;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.notification.domain.EmailSubjectType;
import com.hookrelay.notification.repository.EmailMessageRepository.DeliveryState;
import com.hookrelay.notification.template.DashboardLinks;
import com.hookrelay.notification.template.EmailParameter;
import com.hookrelay.notification.template.TemplateId;
import com.hookrelay.organization.domain.Invitation;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The invitation's mails ({@code docs/EMAIL_PLAN.md} Sections 8 and 15, E3; decisions D-E05, D-E12,
 * D-E39, D-E40): the invitation email, due at once, and the reminder, due {@code
 * invitations.reminder-after} later when at least {@code invitations.reminder-min-remaining} of the
 * invitation's validity would remain then. Both carry the token only inside their encrypted
 * envelope and the token's hash as the message fingerprint; both expire with the invitation at the
 * latest. Everything runs in the caller's transaction: a rolled-back invitation sends nothing, and
 * a failure to queue rolls the invitation back (the email is the product here).
 */
public class InvitationMail {

  private static final String INVITER_FALLBACK = "A member of the organization";

  private final EmailNotificationService emails;
  private final EmailComposer composer;
  private final DashboardLinks links;
  private final NotificationEmailProperties properties;
  private final Clock clock;

  public InvitationMail(
      EmailNotificationService emails,
      EmailComposer composer,
      DashboardLinks links,
      NotificationEmailProperties properties,
      Clock clock) {
    this.emails = Objects.requireNonNull(emails, "emails");
    this.composer = Objects.requireNonNull(composer, "composer");
    this.links = Objects.requireNonNull(links, "links");
    this.properties = Objects.requireNonNull(properties, "properties");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /**
   * Whether one more invitation mail to {@code address} from the organization stays within the
   * recipient caps; the caller holds the address's advisory lock (Section 15).
   *
   * @return empty when allowed, else the wait until a counted mail stops counting
   */
  public Optional<Duration> recipientLimit(UUID organizationId, String address) {
    return emails.invitationRecipientLimit(address, organizationId, null);
  }

  /**
   * Queues the invitation email and, when it fits, the reminder, in the caller's transaction.
   *
   * @param invitation the invitation just inserted
   * @param organizationName the organization's current name
   * @param token the raw token, which exists only in this request and in the encrypted envelopes
   * @param tokenHash the token's SHA-256 as stored in {@code organization_invitations.token_hash}
   */
  public void queue(
      Invitation invitation, String organizationName, String token, String tokenHash) {
    Map<String, EmailParameter> parameters =
        Map.of(
            "organization", EmailParameter.text(organizationName),
            "inviter",
                // Plain user text, not EmailParameter.email: the creator's stored address
                // comes from the identity provider and need not have a recipient's shape
                // (features review M1)
                invitation.createdByEmail() == null || invitation.createdByEmail().isBlank()
                    ? EmailParameter.fixed(INVITER_FALLBACK)
                    : EmailParameter.text(invitation.createdByEmail()),
            "role", EmailParameter.fixed(invitation.role().databaseValue()),
            "expiresAt", EmailParameter.time(invitation.expiresAt()),
            "acceptLink", EmailParameter.link(links.accept(token)));
    emails.enqueue(
        queued(
            EmailKind.INVITATION,
            composer.compose(TemplateId.INVITATION, invitation.email(), parameters),
            invitation,
            tokenHash,
            null));
    reminderDue(invitation.expiresAt())
        .ifPresent(due ->
            emails.enqueue(
                queued(
                    EmailKind.INVITATION_REMINDER,
                    composer.compose(
                        TemplateId.INVITATION_REMINDER, invitation.email(), parameters),
                    invitation,
                    tokenHash,
                    due)));
  }

  /**
   * Cancels the waiting mails of {@code invitationIds} in the caller's transaction (Section 8.4,
   * R7): their content and token hash are wiped at once.
   */
  public void cancel(UUID organizationId, Collection<UUID> invitationIds, CancelReason reason) {
    if (!invitationIds.isEmpty()) {
      emails.cancelForSubjects(organizationId, EmailSubjectType.INVITATION, invitationIds, reason);
    }
  }

  /**
   * The state of each invitation's newest invitation email, scoped by the authorized organization
   * (Section 10.1, review M7); invitations without one are absent.
   */
  public Map<UUID, DeliveryState> deliveryStates(UUID organizationId, Collection<UUID> ids) {
    return ids.isEmpty() ? Map.of() : emails.invitationDeliveryStates(organizationId, ids);
  }

  /** When the reminder is due, or empty when reminders are off or too little validity remains. */
  Optional<Instant> reminderDue(Instant invitationExpiresAt) {
    NotificationEmailProperties.Invitations settings = properties.invitations();
    if (!settings.remindersEnabled()) {
      return Optional.empty();
    }
    Instant due = clock.instant().plus(settings.reminderAfter());
    return Duration.between(due, invitationExpiresAt).compareTo(settings.reminderMinRemaining())
            >= 0
        ? Optional.of(due)
        : Optional.empty();
  }

  private static QueuedEmail queued(
      EmailKind kind,
      EmailEnvelope envelope,
      Invitation invitation,
      String tokenHash,
      Instant due) {
    return new QueuedEmail(
        kind,
        invitation.organizationId(),
        null,
        invitation.id(),
        tokenHash,
        kind.name() + ":" + invitation.id(),
        envelope,
        due,
        invitation.expiresAt());
  }
}
