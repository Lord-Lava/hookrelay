package com.hookrelay.notification.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.delivery.repository.AbstractDeliveryIntegrationTest;
import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.notification.domain.EmailMessageState;
import com.hookrelay.notification.domain.EmailSubjectType;
import com.hookrelay.notification.domain.FailureReason;
import com.hookrelay.notification.repository.EmailMessageRepository.BudgetUse;
import com.hookrelay.notification.repository.EmailMessageRepository.Claim;
import com.hookrelay.notification.repository.EmailMessageRepository.ClaimedEmail;
import com.hookrelay.notification.repository.EmailMessageRepository.Fence;
import com.hookrelay.notification.repository.EmailMessageRepository.NewEmailMessage;
import com.hookrelay.notification.repository.EmailMessageRepository.Transition;
import com.hookrelay.security.EmailContentCipher.EncryptedContent;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * The statements of {@link EmailMessageRepository} one by one against PostgreSQL ({@code
 * docs/EMAIL_PLAN.md} Section 7.1, rules 1 to 5): every statement leaves a terminal row alone,
 * every post-claim write is fenced on the lease owner and the attempt, no statement ever moves
 * {@code expires_at}, a retry or release at or past the deadline fails the row instead of violating
 * {@code ck_email_expiry}, and the budget windows start at the UTC midnight. The time of every
 * statement is a bound parameter, so the tests pass instants and never sleep.
 */
class EmailMessageRepositoryIntegrationTest extends AbstractDeliveryIntegrationTest {

  private static final Instant START = Instant.parse("2026-12-14T10:00:00Z");
  private static final Duration LEASE = Duration.ofMinutes(2);
  private static final Duration MAX_AGE = Duration.ofHours(23);
  private static final String OWNER = "worker-a";

  private EmailMessageRepository repository;

  @BeforeEach
  void setUpRepository() {
    repository = new EmailMessageRepository(new NamedParameterJdbcTemplate(jdbc), tx);
  }

  // ==================== TERMINAL ROW TESTS ====================

  @ParameterizedTest
  @EnumSource(
      value = EmailMessageState.class,
      names = {"SENT", "FAILED", "CANCELLED"})
  void givenTerminalRow_whenEveryStatementRuns_thenNoRowChanged(EmailMessageState terminal) {
    // Given: a row driven to a terminal state through the repository, and its former fence
    UUID id = insert(START, MAX_AGE);
    ClaimedEmail claimed = claimOne(START);
    Fence fence = claimed.fence(OWNER);
    makeTerminal(fence, terminal, START);
    String before = snapshot(id);
    Instant later = START.plus(Duration.ofDays(2));

    // When / Then: nothing finds the row, so nothing changes it
    assertThat(repository.recoverExpiredLeases(later, 200)).isEmpty();
    assertThat(repository.expireOverdue(later, 200)).isEmpty();
    assertThat(repository.claim("worker-b", later, LEASE, 20, 0, 0).messages()).isEmpty();
    assertThat(repository.markSent(fence, "resend", "id", later)).isFalse();
    assertThat(repository.scheduleRetry(fence, later, true, "HTTP_5XX", later)).isEmpty();
    assertThat(repository.releaseUnchanged(fence, "PROVIDER_AUTH", later)).isEmpty();
    assertThat(repository.failClaimed(fence, FailureReason.PROVIDER_REJECTED, "resend", later))
        .isFalse();
    assertThat(repository.cancelClaimed(fence, CancelReason.INVITATION_CLOSED, later)).isFalse();
    assertThat(
            repository.cancelWaitingForSubjects(
                organizationId,
                EmailSubjectType.API_KEY,
                List.of(claimed.subjectId()),
                CancelReason.INVITATION_CLOSED,
                later))
        .isEmpty();
    assertThat(snapshot(id)).isEqualTo(before);
  }

  // ==================== FENCE TESTS ====================

  @Test
  void givenWaitingRowNobodyClaimed_whenFencedStatementsRun_thenNoRowChanged() {
    // Given: a pending row and a fence made up for it
    UUID id = insert(START, MAX_AGE);
    String before = snapshot(id);
    Fence fence = new Fence(id, OWNER, 1);

    // When / Then: the fence demands state SENDING, so no write applies
    assertThat(repository.markSent(fence, "resend", "id", START)).isFalse();
    assertThat(repository.scheduleRetry(fence, START, true, "HTTP_5XX", START)).isEmpty();
    assertThat(repository.releaseUnchanged(fence, "PROVIDER_AUTH", START)).isEmpty();
    assertThat(repository.failClaimed(fence, FailureReason.PROVIDER_REJECTED, "resend", START))
        .isFalse();
    assertThat(repository.cancelClaimed(fence, CancelReason.INVITATION_CLOSED, START)).isFalse();
    assertThat(snapshot(id)).isEqualTo(before);
  }

  @Test
  void givenClaimedRow_whenFenceNamesAnotherOwnerOrAttempt_thenNoRowChanged() {
    // Given: a row claimed by worker-a with attempt 1
    UUID id = insert(START, MAX_AGE);
    ClaimedEmail claimed = claimOne(START);
    String before = snapshot(id);
    Fence otherOwner = new Fence(id, "worker-b", claimed.attempts());
    Fence otherAttempt = new Fence(id, OWNER, claimed.attempts() + 1);

    // When / Then
    for (Fence stale : List.of(otherOwner, otherAttempt)) {
      assertThat(repository.markSent(stale, "resend", "id", START)).isFalse();
      assertThat(repository.scheduleRetry(stale, START, true, "HTTP_5XX", START)).isEmpty();
      assertThat(repository.releaseUnchanged(stale, "PROVIDER_AUTH", START)).isEmpty();
      assertThat(repository.failClaimed(stale, FailureReason.PROVIDER_REJECTED, "resend", START))
          .isFalse();
      assertThat(repository.cancelClaimed(stale, CancelReason.INVITATION_CLOSED, START)).isFalse();
    }
    assertThat(snapshot(id)).isEqualTo(before);
    assertThat(repository.markSent(claimed.fence(OWNER), "resend", "id", START)).isTrue();
  }

  // ==================== DEADLINE TESTS (R4) ====================

  @Test
  void givenEveryStatement_whenRunOnLiveRows_thenExpiresAtNeverChanges() {
    // Given: three rows due now and one due in an hour, each with the deadline its insert wrote
    UUID retried = insert(START, MAX_AGE);
    UUID crashed = insert(START, MAX_AGE);
    UUID sent = insert(START, MAX_AGE);
    UUID cancelledSubject = UUID.randomUUID();
    UUID cancelled =
        insert(START.plus(Duration.ofHours(1)), MAX_AGE, organizationId, cancelledSubject);
    Instant deadline = START.plus(MAX_AGE);
    Instant cancelledDeadline = START.plus(Duration.ofHours(1)).plus(MAX_AGE);

    // When: a claim, a counted retry, a cancellation, a send, a lost lease and its recovery, a
    // second claim with two releases, a third with a failure, and the expiry
    List<ClaimedEmail> first = repository.claim(OWNER, START, LEASE, 20, 0, 0).messages();
    assertThat(first).hasSize(3);
    repository.scheduleRetry(
        fenceOf(first, retried), START.plusSeconds(60), true, "HTTP_5XX", START);
    repository.cancelWaitingForSubjects(
        organizationId,
        EmailSubjectType.API_KEY,
        List.of(cancelledSubject),
        CancelReason.INVITATION_CLOSED,
        START);
    repository.markSent(fenceOf(first, sent), "resend", "id", START);
    assertExpiresAt(deadline, retried, crashed, sent);
    assertExpiresAt(cancelledDeadline, cancelled);
    Instant afterLease = START.plus(LEASE).plusSeconds(1);
    repository.recoverExpiredLeases(afterLease, 200);
    assertExpiresAt(deadline, retried, crashed, sent);
    List<ClaimedEmail> second = repository.claim(OWNER, afterLease, LEASE, 20, 0, 0).messages();
    repository.releaseUnchanged(fenceOf(second, retried), "PROVIDER_AUTH", afterLease);
    repository.releaseUnchanged(fenceOf(second, crashed), "RATE_LIMITED", afterLease);
    assertExpiresAt(deadline, retried, crashed, sent);
    List<ClaimedEmail> third = repository.claim(OWNER, afterLease, LEASE, 20, 0, 0).messages();
    repository.failClaimed(
        fenceOf(third, crashed), FailureReason.PROVIDER_REJECTED, "resend", afterLease);
    repository.expireOverdue(deadline.plusSeconds(1), 200);

    // Then: the deadlines are the ones the inserts wrote, in every state the rows went through
    assertExpiresAt(deadline, retried, crashed, sent);
    assertExpiresAt(cancelledDeadline, cancelled);
    assertThat(state(retried)).isEqualTo("FAILED");
    assertThat(state(crashed)).isEqualTo("FAILED");
    assertThat(state(cancelled)).isEqualTo("CANCELLED");
    assertThat(state(sent)).isEqualTo("SENT");
  }

  @Test
  void givenRetryDueBeforeTheDeadline_whenScheduled_thenWaitsWithItsDeadlineUnchanged() {
    // Given: a claimed row and a retry due one millisecond before its deadline
    UUID id = insert(START, MAX_AGE);
    ClaimedEmail claimed = claimOne(START);
    Instant deadline = START.plus(MAX_AGE);

    // When
    Optional<EmailMessageState> state =
        repository.scheduleRetry(
            claimed.fence(OWNER), deadline.minusMillis(1), true, "HTTP_5XX", START);

    // Then
    assertThat(state).contains(EmailMessageState.RETRY_SCHEDULED);
    assertThat(state(id)).isEqualTo("RETRY_SCHEDULED");
    assertExpiresAt(deadline, id);
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 1, 1000})
  void givenRetryDueAtOrAfterTheDeadline_whenScheduled_thenFailedExpiredAndContentWiped(
      long millisAfterDeadline) {
    // Given: a claimed row and a retry due at the deadline, or after it
    UUID id = insert(START, MAX_AGE);
    ClaimedEmail claimed = claimOne(START);
    Instant deadline = START.plus(MAX_AGE);

    // When: no constraint violation, the row ends instead of waiting
    Optional<EmailMessageState> state =
        repository.scheduleRetry(
            claimed.fence(OWNER),
            deadline.plusMillis(millisAfterDeadline),
            true,
            "HTTP_5XX",
            START);

    // Then
    assertThat(state).contains(EmailMessageState.FAILED);
    assertThat(jdbc.queryForMap("SELECT * FROM email_messages WHERE id = ?", id))
        .containsEntry("state", "FAILED")
        .containsEntry("last_error_code", "EXPIRED")
        .containsEntry("content_ciphertext", null)
        .containsEntry("locked_by", null);
    assertExpiresAt(deadline, id);
  }

  @Test
  void givenReleaseAfterTheDeadline_whenReleased_thenFailedExpiredNotAConstraintViolation() {
    // Given: a claimed row whose deadline passed while it was out
    UUID id = insert(START, MAX_AGE);
    ClaimedEmail claimed = claimOne(START);
    Instant pastDeadline = START.plus(MAX_AGE).plusSeconds(1);

    // When
    Optional<EmailMessageState> state =
        repository.releaseUnchanged(claimed.fence(OWNER), "LEASE_BUDGET", pastDeadline);

    // Then
    assertThat(state).contains(EmailMessageState.FAILED);
    assertThat(state(id)).isEqualTo("FAILED");
  }

  // ==================== BUDGET WINDOW TESTS (R1, R2) ====================

  @Test
  void givenSentAroundUtcMidnightAndMonthStart_whenBudgetRead_thenWindowsStartAtTheirBoundaries() {
    // Given: sends one millisecond either side of the UTC day start and of the month start
    Instant now = Instant.parse("2026-12-14T10:00:00Z");
    Instant dayStart = Instant.parse("2026-12-14T00:00:00Z");
    Instant monthStart = Instant.parse("2026-12-01T00:00:00Z");
    seedSent(dayStart.minusMillis(1));
    seedSent(dayStart);
    seedSent(monthStart.minusMillis(1));
    seedSent(monthStart);
    insert(START, MAX_AGE);
    claimOne(START);

    // When
    BudgetUse use = repository.budgetUse(now);

    // Then: the day holds the send at its start, the month the two from its start on, and the
    // message in flight is reserved
    assertThat(use.sentToday()).isEqualTo(1);
    assertThat(use.sentThisMonth()).isEqualTo(3);
    assertThat(use.sending()).isEqualTo(1);
  }

  // ==================== LIMIT TESTS (R1) ====================

  @ParameterizedTest
  @ValueSource(ints = {0, 21})
  void givenClaimBatchOutsideOneToTwenty_whenClaimed_thenRefused(int batch) {
    // When / Then
    assertThatThrownBy(() -> repository.claim(OWNER, START, LEASE, batch, 0, 0))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 20})
  void givenClaimBatchAtTheBounds_whenClaimed_thenAccepted(int batch) {
    // When / Then
    assertThat(repository.claim(OWNER, START, LEASE, batch, 0, 0).messages()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 201})
  void givenHousekeepingLimitOutsideOneToTwoHundred_whenRun_thenRefused(int limit) {
    // When / Then
    assertThatThrownBy(() -> repository.recoverExpiredLeases(START, limit))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> repository.expireOverdue(START, limit))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 200})
  void givenHousekeepingLimitAtTheBounds_whenRun_thenAccepted(int limit) {
    // When / Then
    assertThat(repository.recoverExpiredLeases(START, limit)).isEmpty();
    assertThat(repository.expireOverdue(START, limit)).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", "x"})
  void givenLeaseOwnerOutsideOneToEightyCharacters_whenClaimed_thenRefused(String owner) {
    // Given: an empty, a blank and an owner of 81 characters (x repeated below)
    String tooLong = "x".repeat(81);

    // When / Then
    assertThatThrownBy(
            () -> repository.claim(owner.equals("x") ? tooLong : owner, START, LEASE, 1, 0, 0))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ==================== TENANT SCOPE TESTS ====================

  @Test
  void
      givenRowsOfTwoOrganizations_whenCancelledBySubject_thenOnlyTheNamedOrganizationsWaitingRowsChange() {
    // Given: a waiting row of the base organization, the same subject under another organization,
    // and a sending row of the base organization
    UUID subject = UUID.randomUUID();
    UUID mine = insert(START, MAX_AGE, organizationId, subject);
    UUID otherOrganization = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations (id, name) VALUES (?, 'other')", otherOrganization);
    UUID theirs = insert(START.plusSeconds(1), MAX_AGE, otherOrganization, subject);
    UUID sending = insert(START.minusSeconds(5), MAX_AGE, organizationId, subject);
    claimOne(START);
    assertThat(state(sending)).isEqualTo("SENDING");

    // When
    List<Transition> cancelled =
        repository.cancelWaitingForSubjects(
            organizationId,
            EmailSubjectType.API_KEY,
            List.of(subject),
            CancelReason.INVITATION_CLOSED,
            START);

    // Then: a guessed identifier of another tenant is no authorization, and a sending row belongs
    // to its worker
    assertThat(cancelled).extracting(Transition::id).containsExactly(mine);
    assertThat(state(mine)).isEqualTo("CANCELLED");
    assertThat(state(theirs)).isEqualTo("PENDING");
    assertThat(state(sending)).isEqualTo("SENDING");
  }

  // ==================== HELPERS ====================

  private UUID insert(Instant availableAt, Duration maxAge) {
    return insert(availableAt, maxAge, organizationId, UUID.randomUUID());
  }

  private UUID insert(Instant availableAt, Duration maxAge, UUID organization, UUID subject) {
    UUID id = UUID.randomUUID();
    repository.insertPending(
        new NewEmailMessage(
            id,
            EmailKind.API_KEY_CREATED,
            organization,
            null,
            "owner@example.com",
            subject,
            null,
            "API_KEY_CREATED:" + id,
            new EncryptedContent(new byte[] {1, 2, 3}, new byte[12], "v1"),
            availableAt,
            availableAt.plus(maxAge),
            null,
            availableAt));
    return id;
  }

  private ClaimedEmail claimOne(Instant now) {
    Claim claim = repository.claim(OWNER, now, LEASE, 1, 0, 0);
    assertThat(claim.messages()).hasSize(1);
    return claim.messages().getFirst();
  }

  private void makeTerminal(Fence fence, EmailMessageState terminal, Instant now) {
    switch (terminal) {
      case SENT -> assertThat(repository.markSent(fence, "resend", "provider-id", now)).isTrue();
      case FAILED ->
          assertThat(repository.failClaimed(fence, FailureReason.PROVIDER_REJECTED, "resend", now))
              .isTrue();
      case CANCELLED ->
          assertThat(repository.cancelClaimed(fence, CancelReason.INVITATION_CLOSED, now)).isTrue();
      default -> throw new IllegalArgumentException(terminal.name());
    }
  }

  private void seedSent(Instant sentAt) {
    UUID id = UUID.randomUUID();
    Timestamp at = Timestamp.from(sentAt);
    jdbc.update(
        """
        INSERT INTO email_messages (id, kind, template_version, organization_id, recipient_address,
            subject_type, subject_id, dedupe_key, priority, state, available_at, expires_at,
            provider, provider_message_id, created_at, sent_at, terminal_at)
        VALUES (?, 'API_KEY_CREATED', 1, ?, 'owner@example.com', 'API_KEY', ?, ?, 1, 'SENT', ?,
            ?::timestamptz + interval '23 hours', 'resend', ?, ?, ?, ?)
        """,
        id,
        organizationId,
        UUID.randomUUID(),
        "API_KEY_CREATED:" + id,
        at,
        at,
        id.toString(),
        at,
        at,
        at);
  }

  private static Fence fenceOf(List<ClaimedEmail> claimed, UUID id) {
    return claimed.stream().filter(m -> m.id().equals(id)).findFirst().orElseThrow().fence(OWNER);
  }

  private static UUID subjectOf(List<ClaimedEmail> claimed, UUID id) {
    return claimed.stream().filter(m -> m.id().equals(id)).findFirst().orElseThrow().subjectId();
  }

  private void assertExpiresAt(Instant deadline, UUID... ids) {
    for (UUID id : ids) {
      Timestamp expiresAt =
          jdbc.queryForObject(
              "SELECT expires_at FROM email_messages WHERE id = ?", Timestamp.class, id);
      assertThat(expiresAt.toInstant()).as("expires_at of %s", id).isEqualTo(deadline);
    }
  }

  private String state(UUID id) {
    return jdbc.queryForObject("SELECT state FROM email_messages WHERE id = ?", String.class, id);
  }

  private String snapshot(UUID id) {
    return jdbc.queryForObject(
        "SELECT to_jsonb(m)::text FROM email_messages m WHERE m.id = ?", String.class, id);
  }
}
