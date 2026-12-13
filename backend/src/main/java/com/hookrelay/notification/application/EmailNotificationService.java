package com.hookrelay.notification.application;

import com.hookrelay.common.logging.LogContext;
import com.hookrelay.notification.application.EmailMeters.Outcome;
import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.notification.domain.EmailEnvelope;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.notification.domain.EmailSubjectType;
import com.hookrelay.notification.repository.EmailMessageRepository;
import com.hookrelay.notification.repository.EmailMessageRepository.DeliveryState;
import com.hookrelay.notification.repository.EmailMessageRepository.Erasure;
import com.hookrelay.notification.repository.EmailMessageRepository.NewEmailMessage;
import com.hookrelay.notification.repository.EmailMessageRepository.RecipientLoad;
import com.hookrelay.notification.repository.EmailMessageRepository.Transition;
import com.hookrelay.security.EmailContentCipher;
import com.hookrelay.security.EmailContentCipher.EncryptedContent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Queues transactional email in the caller's business transaction ({@code docs/EMAIL_PLAN.md}
 * Sections 5 and 8; decisions D-E07, D-E08, D-E29, D-E40). The caller renders the envelope; this
 * service freezes it: encrypted under the message's own additional data, it is what every attempt
 * sends (R5). Delivery is asynchronous: the dispatch loop sends after the commit, and a rolled-back
 * transaction leaves nothing to send.
 *
 * <ul>
 *   <li>{@link #enqueue} for the invitation kinds: atomic with the caller, any failure propagates
 *       and rolls the caller back (the email is the product there).
 *   <li>{@link #enqueueBestEffort} for the security kinds: the insert runs in a savepoint with
 *       {@code ON CONFLICT DO NOTHING}, and a failure is counted and logged without the address
 *       instead of thrown, so a notification never rolls back the security action or its audit row
 *       (D-E29, R10).
 *   <li>{@link #cancelForSubjects}: the transactional cancellation of Section 8.4 (R7).
 * </ul>
 *
 * <p>While {@code hookrelay.notification.email.enabled=false} a message is recorded as {@code
 * CANCELLED} with {@code EMAIL_DISABLED} at once, without content, and nothing is sent.
 *
 * <p>Logs never carry an address, a subject, a body or a link; the lines name the message ID, kind
 * and organization.
 */
public class EmailNotificationService {

  private static final Logger LOG = LoggerFactory.getLogger(EmailNotificationService.class);

  /** A request ID as {@code RequestIdFilter} accepts it; anything else is not stored. */
  private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

  private static final Pattern FINGERPRINT = Pattern.compile("[a-f0-9]{64}");

  /** The {@code reason} tag of a notification the security cap suppressed (Section 15). */
  static final String SECURITY_CAP = "security_cap";

  /** Organizations whose suppression WARN line was written within the last window, bounded. */
  private static final int MAX_WARNED_ORGANIZATIONS = 10_000;

  private final Map<CapBucket, Instant> capWarnedAt = new ConcurrentHashMap<>();

  private final EmailMessageRepository repository;
  private final EmailContentCipher cipher;
  private final NotificationEmailProperties properties;
  private final EmailMeters meters;
  private final Clock clock;
  private final TransactionTemplate savepoint;

  public EmailNotificationService(
      EmailMessageRepository repository,
      EmailContentCipher cipher,
      NotificationEmailProperties properties,
      EmailMeters meters,
      PlatformTransactionManager transactionManager,
      Clock clock) {
    this.repository = Objects.requireNonNull(repository, "repository");
    this.cipher = Objects.requireNonNull(cipher, "cipher");
    this.properties = Objects.requireNonNull(properties, "properties");
    this.meters = Objects.requireNonNull(meters, "meters");
    this.clock = Objects.requireNonNull(clock, "clock");
    savepoint = new TransactionTemplate(transactionManager);
    savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
  }

  /**
   * Queues {@code email} in the caller's transaction, atomically with it.
   *
   * @return the message ID
   * @throws IllegalStateException outside a transaction
   * @throws DuplicateKeyException when the dedupe key was queued before
   * @throws RuntimeException any failure, which rolls the caller back
   */
  public UUID enqueue(QueuedEmail email) {
    requireTransaction();
    Prepared prepared = prepare(email);
    if (prepared.content() == null) {
      insertCancelled(prepared);
    } else {
      repository.insertPending(prepared.message());
      countAfterCommit(email.kind(), Outcome.ENQUEUED, null);
    }
    return prepared.message().id();
  }

  /**
   * Queues {@code email} without ever failing the caller: the envelope is encrypted before any SQL,
   * the insert runs in a savepoint and ignores a repeated dedupe key, and a failure of any step is
   * counted ({@code outcome="enqueue_failed"}) and logged without the address.
   *
   * @return the message ID, or empty when the message was not queued (a failure, or the dedupe key
   *     was queued before)
   * @throws IllegalStateException outside a transaction (a programming error, not a delivery one)
   */
  public Optional<UUID> enqueueBestEffort(QueuedEmail email) {
    requireTransaction();
    Prepared prepared;
    try {
      prepared = prepare(email);
    } catch (RuntimeException failure) {
      enqueueFailed(email, failure);
      return Optional.empty();
    }
    try {
      Boolean inserted =
          savepoint.execute(status -> {
            if (prepared.content() == null) {
              return repository.insertCancelledIfAbsent(
                  prepared.message(), CancelReason.EMAIL_DISABLED);
            }
            return repository.insertPendingIfAbsent(prepared.message());
          });
      if (!Boolean.TRUE.equals(inserted)) {
        return Optional.empty();
      }
      countAfterCommit(
          email.kind(),
          prepared.content() == null ? Outcome.CANCELLED : Outcome.ENQUEUED,
          prepared.content() == null ? CancelReason.EMAIL_DISABLED.name() : null);
      return Optional.of(prepared.message().id());
    } catch (RuntimeException failure) {
      enqueueFailed(email, failure);
      return Optional.empty();
    }
  }

  /**
   * Cancels the waiting messages of {@code subjectIds} of {@code subjectType} in the organization,
   * in the caller's transaction, wiping their content and token hash (Section 8.4, R7, R8). A
   * message that is being sent is left to its worker; the send-time check is the backstop.
   *
   * @return the number of messages cancelled
   * @throws IllegalStateException outside a transaction
   */
  public int cancelForSubjects(
      UUID organizationId,
      EmailSubjectType subjectType,
      Collection<UUID> subjectIds,
      CancelReason reason) {
    requireTransaction();
    List<Transition> cancelled =
        repository.cancelWaitingForSubjects(
            organizationId, subjectType, subjectIds, reason, clock.instant());
    for (Transition transition : cancelled) {
      countAfterCommit(transition.kind(), Outcome.CANCELLED, reason.name());
    }
    return cancelled.size();
  }

  /**
   * Cancels {@code userId}'s waiting messages of the organization in the caller's transaction, with
   * their content wiped (a former member, features review M2).
   *
   * @return how many were cancelled
   */
  public int cancelForRecipient(UUID organizationId, UUID userId, CancelReason reason) {
    requireTransaction();
    List<Transition> cancelled =
        repository.cancelWaitingForRecipient(organizationId, userId, reason, clock.instant());
    for (Transition transition : cancelled) {
      countAfterCommit(transition.kind(), Outcome.CANCELLED, reason.name());
    }
    return cancelled.size();
  }

  /**
   * The delivery status of each invitation's newest invitation email ({@code docs/EMAIL_PLAN.md}
   * Section 10.1), scoped by the authorized organization: invitations without a message, or of
   * another organization, are absent.
   */
  public Map<UUID, DeliveryState> invitationDeliveryStates(
      UUID organizationId, Collection<UUID> invitationIds) {
    return repository.invitationDeliveryStates(organizationId, invitationIds);
  }

  /**
   * Whether one more invitation-kind mail to {@code address} from {@code organizationId} stays
   * within both recipient caps of Section 15 (R6): the per-(organization, address) cap and the
   * global per-address cap, over {@code limits.recipient-window}. Invitations and reminders count
   * alike; {@code excluded} leaves a reminder that checks itself out of the count.
   *
   * @return empty when the mail is allowed, otherwise how long until a counted mail stops counting
   *     (at least one second)
   */
  public Optional<Duration> invitationRecipientLimit(
      String address, UUID organizationId, UUID excluded) {
    NotificationEmailProperties.Limits limits = properties.limits();
    Instant now = clock.instant();
    RecipientLoad load =
        repository.recipientLoad(
            address.toLowerCase(Locale.ROOT),
            organizationId,
            now,
            limits.recipientWindow(),
            excluded);
    Instant oldest = null;
    if (load.inOrganization() + 1 > limits.invitationEmailsPerOrganizationAddress()) {
      oldest = load.oldestInOrganization();
    }
    if (load.everywhere() + 1 > limits.invitationEmailsPerAddress()) {
      oldest =
          oldest == null || load.oldestEverywhere().isAfter(oldest)
              ? load.oldestEverywhere()
              : oldest;
    }
    if (oldest == null) {
      return Optional.empty();
    }
    Duration wait = Duration.between(now, oldest.plus(limits.recipientWindow()));
    return Optional.of(wait.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1) : wait);
  }

  // ==================== SECURITY NOTIFICATIONS (E4) ====================

  /**
   * The recipients of one security event that stay below the cap of Section 15 per {@code
   * limits.security-window}, in their order. Signing-secret rotations are capped per recipient
   * (decision D-E69 as amended by the maintainer, 2026-12-13): each person gets at most {@code
   * limits.rotation-emails-per-organization} of them per organization, however large the group, so
   * a burst of rotations never suppresses role-change, API-key or member mails. The other security
   * kinds share {@code limits.security-emails-per-organization} per organization: an event is
   * queued whole or suppressed whole. Plain reads of recent rows, without a lock, so the caps are
   * approximate under concurrency by design and never serialize the action (D-E23). Each suppressed
   * mail is counted ({@code reason="security_cap"}) after the commit, and one WARN line is written
   * per organization, bucket and window; the action itself is never refused (D-E29, R10).
   *
   * @param organizationId the event's organization, or null for a user-level kind (never capped)
   */
  public List<UUID> securityCapAllowed(EmailKind kind, UUID organizationId, List<UUID> recipients) {
    if (organizationId == null || recipients.isEmpty()) {
      return recipients;
    }
    NotificationEmailProperties.Limits limits = properties.limits();
    Instant now = clock.instant();
    Instant since = now.minus(limits.securityWindow());
    boolean rotations = kind == EmailKind.ENDPOINT_SIGNING_SECRET_ROTATED;
    List<UUID> allowed;
    if (rotations) {
      Set<UUID> atCap =
          repository.rotationRecipientsAtCap(
              organizationId, since, recipients, limits.rotationEmailsPerOrganization());
      allowed = recipients.stream().filter(recipient -> !atCap.contains(recipient)).toList();
    } else {
      int cap = limits.securityEmailsPerOrganization();
      allowed = repository.securityLoad(organizationId, since, cap) < cap ? recipients : List.of();
    }
    int suppressed = recipients.size() - allowed.size();
    if (suppressed > 0) {
      for (int recipient = 0; recipient < suppressed; recipient++) {
        countAfterCommit(kind, Outcome.SUPPRESSED, SECURITY_CAP);
      }
      warnCapReached(kind, organizationId, rotations, now, limits.securityWindow());
    }
    return allowed;
  }

  private void warnCapReached(
      EmailKind kind, UUID organizationId, boolean rotations, Instant now, Duration window) {
    CapBucket bucket = new CapBucket(organizationId, rotations);
    Instant warned = capWarnedAt.get(bucket);
    if (warned == null || !warned.plus(window).isAfter(now)) {
      if (capWarnedAt.size() >= MAX_WARNED_ORGANIZATIONS) {
        capWarnedAt.clear();
      }
      capWarnedAt.put(bucket, now);
      LOG.atWarn()
          .setMessage("Security notifications suppressed: the organization reached its hourly cap")
          .addKeyValue("kind", kind.name())
          .addKeyValue("organizationId", organizationId)
          .addKeyValue("rotations", rotations)
          .log();
    }
  }

  /** One organization's bucket of the security cap, for the throttled WARN line. */
  private record CapBucket(UUID organizationId, boolean rotations) {}

  /**
   * Counts and logs (without an address) a security notification that could not be prepared: a
   * failed lookup, render or encryption of its caller. The action it notifies about is not affected
   * (D-E29).
   */
  public void notificationFailed(EmailKind kind, UUID organizationId, RuntimeException failure) {
    meters.count(kind, Outcome.ENQUEUE_FAILED, null);
    LOG.atWarn()
        .setMessage("Email not queued; the action it notifies about is not affected")
        .addKeyValue("kind", kind.name())
        .addKeyValue("organizationId", organizationId)
        .addKeyValue("errorClass", failure.getClass().getSimpleName())
        .log();
  }

  /**
   * The erasure of Section 14.2, in offboarding transaction 2 under its locks: the deleted user's
   * waiting mails other than the deletion notice, and with {@code confirmedAddress} the waiting
   * invitation mails to it, are cancelled ({@code RECIPIENT_DELETED}); every terminal mail of the
   * user, and with the address every terminal invitation mail to it, loses its address. The
   * deletion notice keeps its address until it is terminal; that transition erases it because the
   * user is {@code DELETED} by then.
   *
   * @param confirmedAddress the live-confirmed normalized address, or null
   * @return how many waiting mails were cancelled
   * @throws IllegalStateException outside a transaction
   */
  public int eraseForDeletedUser(UUID userId, String confirmedAddress) {
    requireTransaction();
    Erasure erasure =
        repository.eraseForDeletedUser(
            userId,
            confirmedAddress == null ? null : confirmedAddress.toLowerCase(Locale.ROOT),
            clock.instant());
    for (Transition transition : erasure.cancelled()) {
      countAfterCommit(transition.kind(), Outcome.CANCELLED, CancelReason.RECIPIENT_DELETED.name());
    }
    LOG.atInfo()
        .setMessage("Deleted user's email addresses erased from the queue")
        .addKeyValue("cancelled", erasure.cancelled().size())
        .addKeyValue("erased", erasure.addressesErased())
        .addKeyValue("deferred", erasure.deferred())
        .log();
    return erasure.cancelled().size();
  }

  // ==================== HELPERS ====================

  private Prepared prepare(QueuedEmail email) {
    Instant now = clock.instant();
    Instant firstDue =
        email.firstDue() == null || email.firstDue().isBefore(now) ? now : email.firstDue();
    Instant expiresAt = firstDue.plus(properties.retry().maxAge());
    if (email.kindDeadline() != null && email.kindDeadline().isBefore(expiresAt)) {
      expiresAt = email.kindDeadline();
    }
    if (!expiresAt.isAfter(firstDue)) {
      throw new IllegalArgumentException("An email's deadline must be after its first due time");
    }
    UUID id = UUID.randomUUID();
    EncryptedContent content =
        properties.enabled()
            ? cipher.encrypt(id, EmailContentCodec.encode(email.envelope()))
            : null;
    NewEmailMessage message =
        new NewEmailMessage(
            id,
            email.kind(),
            email.organizationId(),
            email.recipientUserId(),
            email.envelope().to().toLowerCase(Locale.ROOT),
            email.subjectId(),
            email.subjectFingerprint(),
            email.dedupeKey(),
            content,
            firstDue,
            expiresAt,
            requestId(),
            now);
    return new Prepared(message, content);
  }

  private void insertCancelled(Prepared prepared) {
    if (!repository.insertCancelledIfAbsent(prepared.message(), CancelReason.EMAIL_DISABLED)) {
      throw new DuplicateKeyException("An email with this dedupe key was queued before");
    }
    countAfterCommit(
        prepared.message().kind(), Outcome.CANCELLED, CancelReason.EMAIL_DISABLED.name());
  }

  private void enqueueFailed(QueuedEmail email, RuntimeException failure) {
    notificationFailed(email.kind(), email.organizationId(), failure);
  }

  /** Counts after the caller's transaction committed, so a rollback counts nothing. */
  private void countAfterCommit(EmailKind kind, Outcome outcome, String reason) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            meters.count(kind, outcome, reason);
          }
        });
  }

  private static void requireTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Email is queued only inside the business transaction");
    }
  }

  private static String requestId() {
    String requestId = MDC.get(LogContext.REQUEST_ID);
    return requestId != null && REQUEST_ID.matcher(requestId).matches() ? requestId : null;
  }

  /** A message ready to insert; {@code content} is null when email is disabled. */
  private record Prepared(NewEmailMessage message, EncryptedContent content) {}

  // ==================== VALUES ====================

  /**
   * One email to one recipient.
   *
   * @param kind the template kind; its subject type, priority and template version are the kind's
   * @param organizationId the organization, null only for {@code ACCOUNT_DELETION_REQUESTED}
   * @param recipientUserId the recipient user, null for the invitation kinds
   * @param subjectId the invitation, membership, API key, endpoint or user the mail is about
   * @param subjectFingerprint the invitation token's SHA-256 (lower-case hex) for invitation kinds,
   *     null otherwise
   * @param dedupeKey {@code <KIND>:<invitationId>} for invitation kinds, {@code
   *     <KIND>:<eventId>:<recipientUserId>} otherwise (D-E29)
   * @param envelope the rendered mail; its recipient is the row's address
   * @param firstDue when it is due first, null for now (a reminder: later)
   * @param kindDeadline a deadline of the kind (an invitation's expiry), or null; the message's
   *     fixed deadline is {@code min(firstDue + max-age, kindDeadline)} (D-E08)
   */
  public record QueuedEmail(
      EmailKind kind,
      UUID organizationId,
      UUID recipientUserId,
      UUID subjectId,
      String subjectFingerprint,
      String dedupeKey,
      EmailEnvelope envelope,
      Instant firstDue,
      Instant kindDeadline) {

    public QueuedEmail {
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(subjectId, "subjectId");
      Objects.requireNonNull(dedupeKey, "dedupeKey");
      Objects.requireNonNull(envelope, "envelope");
      if (dedupeKey.isBlank() || dedupeKey.length() > 160) {
        throw new IllegalArgumentException("dedupeKey must be 1 to 160 characters");
      }
      if (!dedupeKey.startsWith(kind.name() + ':')) {
        throw new IllegalArgumentException("dedupeKey must start with the kind");
      }
      if (kind.organizationScoped() != (organizationId != null)) {
        throw new IllegalArgumentException(
            "organizationId must be set exactly for organization-scoped kinds");
      }
      if (kind.invitation()) {
        if (recipientUserId != null) {
          throw new IllegalArgumentException("An invitation email has no recipient user");
        }
        if (subjectFingerprint == null || !FINGERPRINT.matcher(subjectFingerprint).matches()) {
          throw new IllegalArgumentException(
              "An invitation email needs the token's SHA-256 as lower-case hex");
        }
      } else {
        if (recipientUserId == null) {
          throw new IllegalArgumentException("A notification needs its recipient user");
        }
        if (subjectFingerprint != null) {
          throw new IllegalArgumentException("Only invitation emails carry a fingerprint");
        }
      }
    }

    @Override
    public String toString() {
      return "QueuedEmail[kind=" + kind + ", subjectId=" + subjectId + "]";
    }
  }
}
