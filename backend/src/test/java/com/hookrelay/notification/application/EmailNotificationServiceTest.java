package com.hookrelay.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.hookrelay.notification.application.EmailNotificationService.QueuedEmail;
import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.notification.domain.EmailEnvelope;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.notification.repository.EmailMessageRepository;
import com.hookrelay.notification.repository.EmailMessageRepository.NewEmailMessage;
import com.hookrelay.security.EmailContentCipher;
import com.hookrelay.security.SigningProperties;
import com.hookrelay.testsupport.time.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Pure unit tests of {@link EmailNotificationService} ({@code docs/EMAIL_PLAN.md} Sections 7 and 8;
 * decisions D-E08, D-E18, D-E29): the deadline rule, the frozen encrypted envelope, the disabled
 * mode and the best-effort enqueue. The SQL is proven by {@code EmailOutboxIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class EmailNotificationServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-14T10:00:00Z");
  private static final UUID ORGANIZATION = UUID.fromString("0b5a6a0e-0000-4000-8000-000000000001");
  private static final String SYNTHETIC_MASTER_KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=";
  private static final String FINGERPRINT = "a".repeat(64);

  @Mock private EmailMessageRepository repository;
  @Mock private PlatformTransactionManager transactionManager;
  @Mock private TransactionStatus transactionStatus;

  private final MutableClock clock = new MutableClock(NOW);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final EmailContentCipher cipher =
      new EmailContentCipher(new SigningProperties(SYNTHETIC_MASTER_KEY, "v1", Map.of()));

  @BeforeEach
  void openTransaction() {
    TransactionSynchronizationManager.initSynchronization();
    TransactionSynchronizationManager.setActualTransactionActive(true);
    lenient().when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
  }

  @AfterEach
  void closeTransaction() {
    TransactionSynchronizationManager.clearSynchronization();
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  // ==================== ENQUEUE TESTS ====================

  @Test
  void givenSecurityNotification_whenEnqueued_thenEncryptedFrozenEnvelopeExpiringAfterMaxAge() {
    // Given
    QueuedEmail email = securityEmail();

    // When
    UUID id = service(true).enqueue(email);

    // Then
    NewEmailMessage inserted = insertedPending();
    assertThat(inserted.id()).isEqualTo(id);
    assertThat(inserted.availableAt()).isEqualTo(NOW);
    assertThat(inserted.expiresAt()).isEqualTo(NOW.plus(Duration.ofHours(23)));
    assertThat(inserted.recipientAddress()).isEqualTo("owner@example.com");
    assertThat(inserted.createdAt()).isEqualTo(NOW);
    EmailEnvelope frozen =
        EmailContentCodec.decode(cipher.decrypt(inserted.id(), inserted.content()));
    assertThat(frozen).usingRecursiveComparison().isEqualTo(email.envelope());
  }

  @Test
  void givenReminderDueLater_whenEnqueued_thenItsAgeRunsFromItsDueTime() {
    // Given: a reminder due in 72 h of an invitation valid for 7 days
    Instant due = NOW.plus(Duration.ofHours(72));
    QueuedEmail reminder =
        invitationEmail(EmailKind.INVITATION_REMINDER, due, NOW.plus(Duration.ofDays(7)));

    // When
    service(true).enqueue(reminder);

    // Then: min(first due + 23 h, the invitation's expiry)
    NewEmailMessage inserted = insertedPending();
    assertThat(inserted.availableAt()).isEqualTo(due);
    assertThat(inserted.expiresAt()).isEqualTo(due.plus(Duration.ofHours(23)));
    assertThat(inserted.subjectFingerprint()).isEqualTo(FINGERPRINT);
  }

  @Test
  void givenInvitationExpiringBeforeMaxAge_whenEnqueued_thenExpiresWithTheInvitation() {
    // Given: an invitation that expires in 2 h
    Instant invitationExpiry = NOW.plus(Duration.ofHours(2));
    QueuedEmail invitation = invitationEmail(EmailKind.INVITATION, null, invitationExpiry);

    // When
    service(true).enqueue(invitation);

    // Then
    assertThat(insertedPending().expiresAt()).isEqualTo(invitationExpiry);
  }

  @Test
  void givenKindDeadlineNotAfterFirstDue_whenEnqueued_thenRefused() {
    // Given: a reminder that would be due after its invitation expired
    QueuedEmail reminder =
        invitationEmail(
            EmailKind.INVITATION_REMINDER,
            NOW.plus(Duration.ofDays(8)),
            NOW.plus(Duration.ofDays(7)));

    // When / Then
    assertThatThrownBy(() -> service(true).enqueue(reminder))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("An email's deadline must be after its first due time");
    verify(repository, never()).insertPending(any());
  }

  @Test
  void givenNoTransaction_whenEnqueue_thenIllegalState() {
    // Given
    TransactionSynchronizationManager.setActualTransactionActive(false);

    // When / Then
    assertThatThrownBy(() -> service(true).enqueue(securityEmail()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Email is queued only inside the business transaction");
  }

  @Test
  void givenEmailDisabled_whenEnqueued_thenCancelledEmailDisabledWithoutContent() {
    // Given
    when(repository.insertCancelledIfAbsent(any(), eq(CancelReason.EMAIL_DISABLED)))
        .thenReturn(true);

    // When
    service(false).enqueue(securityEmail());

    // Then
    ArgumentCaptor<NewEmailMessage> inserted = ArgumentCaptor.forClass(NewEmailMessage.class);
    verify(repository).insertCancelledIfAbsent(inserted.capture(), eq(CancelReason.EMAIL_DISABLED));
    assertThat(inserted.getValue().content()).isNull();
    verify(repository, never()).insertPending(any());
  }

  // ==================== BEST-EFFORT TESTS (D-E29) ====================

  @Test
  void givenInsertFails_whenEnqueuedBestEffort_thenEmptyAndCountedWithoutThrowing() {
    // Given: the savepoint's insert fails
    when(repository.insertPendingIfAbsent(any()))
        .thenThrow(new DataIntegrityViolationException("check violation"));

    // When
    Optional<UUID> queued = service(true).enqueueBestEffort(securityEmail());

    // Then
    assertThat(queued).isEmpty();
    verify(transactionManager).rollback(transactionStatus);
    assertThat(
            registry
                .get("hookrelay.email.messages")
                .tags("kind", "api_key_created", "outcome", "enqueue_failed", "reason", "none")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void givenRepeatedDedupeKey_whenEnqueuedBestEffort_thenEmptyWithoutAFailure() {
    // Given
    when(repository.insertPendingIfAbsent(any())).thenReturn(false);

    // When
    Optional<UUID> queued = service(true).enqueueBestEffort(securityEmail());

    // Then
    assertThat(queued).isEmpty();
    assertThat(registry.find("hookrelay.email.messages").counters())
        .allSatisfy(counter -> assertThat(counter.count()).isZero());
  }

  @Test
  void givenInsert_whenEnqueuedBestEffortAndCommitted_thenCountedAfterTheCommit() {
    // Given
    when(repository.insertPendingIfAbsent(any())).thenReturn(true);

    // When
    Optional<UUID> queued = service(true).enqueueBestEffort(securityEmail());

    // Then: nothing counted before the commit, one enqueued after it
    assertThat(queued).isPresent();
    assertThat(registry.find("hookrelay.email.messages").counters())
        .allSatisfy(counter -> assertThat(counter.count()).isZero());
    TransactionSynchronizationManager.getSynchronizations().forEach(sync -> sync.afterCommit());
    assertThat(
            registry
                .get("hookrelay.email.messages")
                .tags("kind", "api_key_created", "outcome", "enqueued", "reason", "none")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  // ==================== REQUEST VALIDATION TESTS ====================

  @ParameterizedTest
  @EnumSource(
      value = EmailKind.class,
      names = {"INVITATION", "INVITATION_REMINDER"})
  void givenInvitationKindWithoutFingerprint_whenBuilt_thenRefused(EmailKind kind) {
    // When / Then
    assertThatThrownBy(() ->
            new QueuedEmail(
                kind,
                ORGANIZATION,
                null,
                UUID.randomUUID(),
                null,
                kind.name() + ":" + UUID.randomUUID(),
                envelope("invitee@example.com"),
                null,
                null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("An invitation email needs the token's SHA-256 as lower-case hex");
  }

  @Test
  void givenSecurityKindWithFingerprintOrWithoutRecipient_whenBuilt_thenRefused() {
    // When / Then
    assertThatThrownBy(() ->
            new QueuedEmail(
                EmailKind.API_KEY_CREATED,
                ORGANIZATION,
                UUID.randomUUID(),
                UUID.randomUUID(),
                FINGERPRINT,
                "API_KEY_CREATED:" + UUID.randomUUID(),
                envelope("owner@example.com"),
                null,
                null))
        .hasMessage("Only invitation emails carry a fingerprint");
    assertThatThrownBy(() ->
            new QueuedEmail(
                EmailKind.API_KEY_CREATED,
                ORGANIZATION,
                null,
                UUID.randomUUID(),
                null,
                "API_KEY_CREATED:" + UUID.randomUUID(),
                envelope("owner@example.com"),
                null,
                null))
        .hasMessage("A notification needs its recipient user");
  }

  @Test
  void givenWrongOrganizationOrDedupeKey_whenBuilt_thenRefused() {
    // When / Then: the account-deletion notice has no organization, every other kind has one
    assertThatThrownBy(() ->
            new QueuedEmail(
                EmailKind.ACCOUNT_DELETION_REQUESTED,
                ORGANIZATION,
                UUID.randomUUID(),
                UUID.randomUUID(),
                null,
                "ACCOUNT_DELETION_REQUESTED:" + UUID.randomUUID(),
                envelope("user@example.com"),
                null,
                null))
        .hasMessage("organizationId must be set exactly for organization-scoped kinds");
    assertThatThrownBy(() ->
            new QueuedEmail(
                EmailKind.API_KEY_CREATED,
                ORGANIZATION,
                UUID.randomUUID(),
                UUID.randomUUID(),
                null,
                "API_KEY_REVOKED:" + UUID.randomUUID(),
                envelope("owner@example.com"),
                null,
                null))
        .hasMessage("dedupeKey must start with the kind");
  }

  // ==================== HELPERS ====================

  private EmailNotificationService service(boolean enabled) {
    NotificationEmailProperties properties =
        enabled
            ? EmailTestProperties.enabled("https://api.resend.com", "worker-a")
            : new NotificationEmailProperties(
                false, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null);
    return new EmailNotificationService(
        repository, cipher, properties, new EmailMeters(registry), transactionManager, clock);
  }

  private NewEmailMessage insertedPending() {
    ArgumentCaptor<NewEmailMessage> inserted = ArgumentCaptor.forClass(NewEmailMessage.class);
    verify(repository).insertPending(inserted.capture());
    return inserted.getValue();
  }

  private static QueuedEmail securityEmail() {
    return new QueuedEmail(
        EmailKind.API_KEY_CREATED,
        ORGANIZATION,
        UUID.randomUUID(),
        UUID.randomUUID(),
        null,
        "API_KEY_CREATED:" + UUID.randomUUID() + ":" + UUID.randomUUID(),
        envelope("Owner@Example.com"),
        null,
        null);
  }

  private static QueuedEmail invitationEmail(EmailKind kind, Instant firstDue, Instant deadline) {
    return new QueuedEmail(
        kind,
        ORGANIZATION,
        null,
        UUID.randomUUID(),
        FINGERPRINT,
        kind.name() + ":" + UUID.randomUUID(),
        envelope("invitee@example.com"),
        firstDue,
        deadline);
  }

  private static EmailEnvelope envelope(String to) {
    return new EmailEnvelope(
        "notifications@notify.example.com",
        "HookRelay",
        null,
        to,
        "HookRelay: a test notification",
        "A test notification.",
        "<p>A test notification.</p>",
        List.of());
  }
}
