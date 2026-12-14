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
import com.hookrelay.testsupport.email.EmailFixtures;
import com.hookrelay.testsupport.email.EmailFixtures.Recipient;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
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
    assertThat(repository.recoverExpiredLeases(later, 200, 40)).isEmpty();
    assertThat(repository.expireOverdue(later, 200)).isEmpty();
    assertThat(repository.claim("worker-b", later, LEASE, 20, 0, 0).messages()).isEmpty();
    assertThat(repository.markSent(fence, "resend", "id", later)).isFalse();
    assertThat(repository.scheduleRetry(fence, later, true, "HTTP_5XX", later)).isEmpty();
    assertThat(repository.scheduleRetryWithoutRequest(fence, later, "UNEXPECTED_FAILURE", later))
        .isEmpty();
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

  // ==================== ERASURE TESTS (docs/EMAIL_PLAN.md Section 14.2, review M2) ==========

  /** Every statement that makes a row terminal, applied to the rows of {@code ids}. */
  enum TerminalStatement {
    MARK_SENT,
    FAIL_CLAIMED,
    CANCEL_CLAIMED,
    RETRY_PAST_DEADLINE,
    RELEASE_PAST_DEADLINE,
    EXPIRE_OVERDUE,
    RECOVER_PAST_DEADLINE,
    CANCEL_FOR_SUBJECTS
  }

  @ParameterizedTest
  @EnumSource(TerminalStatement.class)
  void givenDeletedRecipientUser_whenRowMadeTerminal_thenAddressErasedAndOthersKept(
      TerminalStatement statement) {
    // Given: one message to a user whose account was deleted, and one to an active user
    EmailFixtures fixtures = new EmailFixtures(jdbc);
    Recipient deleted = fixtures.user("deleted");
    Recipient active = fixtures.user("active");
    UUID subject = UUID.randomUUID();
    UUID toDeleted = insertFor(deleted, subject);
    UUID toActive = insertFor(active, subject);
    fixtures.markDeleted(deleted.id());

    // When
    terminate(statement, subject);

    // Then: the terminal row of the deleted user holds no address; the other keeps its own
    assertThat(state(toDeleted)).isIn("SENT", "FAILED", "CANCELLED");
    assertThat(state(toActive)).isEqualTo(state(toDeleted));
    assertThat(address(toDeleted)).isNull();
    assertThat(address(toActive)).isEqualTo(active.address());
  }

  private void terminate(TerminalStatement statement, UUID subject) {
    Instant late = START.plus(MAX_AGE).plusSeconds(1);
    switch (statement) {
      case EXPIRE_OVERDUE -> assertThat(repository.expireOverdue(late, 10)).hasSize(2);
      case CANCEL_FOR_SUBJECTS ->
          assertThat(
                  repository.cancelWaitingForSubjects(
                      organizationId,
                      EmailSubjectType.API_KEY,
                      List.of(subject),
                      CancelReason.RECIPIENT_DELETED,
                      START))
              .hasSize(2);
      case RECOVER_PAST_DEADLINE -> {
        claimAll();
        assertThat(repository.recoverExpiredLeases(late, 10, 40)).hasSize(2);
      }
      default -> {
        for (ClaimedEmail claimed : claimAll()) {
          Fence fence = claimed.fence(OWNER);
          switch (statement) {
            case MARK_SENT ->
                assertThat(repository.markSent(fence, "resend", "provider-id", START)).isTrue();
            case FAIL_CLAIMED ->
                assertThat(
                        repository.failClaimed(
                            fence, FailureReason.PROVIDER_REJECTED, "resend", START))
                    .isTrue();
            case CANCEL_CLAIMED ->
                assertThat(
                        repository.cancelClaimed(fence, CancelReason.RECIPIENT_INELIGIBLE, START))
                    .isTrue();
            case RETRY_PAST_DEADLINE ->
                assertThat(repository.scheduleRetry(fence, late, true, "HTTP_5XX", START))
                    .contains(EmailMessageState.FAILED);
            case RELEASE_PAST_DEADLINE ->
                assertThat(repository.releaseUnchanged(fence, "PROVIDER_AUTH", late))
                    .contains(EmailMessageState.FAILED);
            default -> throw new IllegalArgumentException(statement.name());
          }
        }
      }
    }
  }

  private List<ClaimedEmail> claimAll() {
    List<ClaimedEmail> claimed = repository.claim(OWNER, START, LEASE, 2, 0, 0).messages();
    assertThat(claimed).hasSize(2);
    return claimed;
  }

  private UUID insertFor(Recipient recipient, UUID subject) {
    UUID id = UUID.randomUUID();
    repository.insertPending(
        new NewEmailMessage(
            id,
            EmailKind.API_KEY_CREATED,
            organizationId,
            recipient.id(),
            recipient.address(),
            subject,
            null,
            "API_KEY_CREATED:" + id,
            new EncryptedContent(new byte[] {1, 2, 3}, new byte[12], "v1"),
            START,
            START.plus(MAX_AGE),
            null,
            START));
    return id;
  }

  private String address(UUID id) {
    return jdbc.queryForObject(
        "SELECT recipient_address FROM email_messages WHERE id = ?", String.class, id);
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
    repository.recoverExpiredLeases(afterLease, 200, 40);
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
  void givenFailureBeforeAnyRequest_whenRetryScheduled_thenCountedWithTheAttemptGivenBack() {
    // Given: a claimed row (attempts 1)
    UUID id = insert(START, MAX_AGE);
    ClaimedEmail claimed = claimOne(START);

    // When
    Optional<EmailMessageState> state =
        repository.scheduleRetryWithoutRequest(
            claimed.fence(OWNER), START.plusSeconds(15), "UNEXPECTED_FAILURE", START);

    // Then: waiting again, one counted failure, no provider request counted
    assertThat(state).contains(EmailMessageState.RETRY_SCHEDULED);
    Map<String, Object> row = jdbc.queryForMap("SELECT * FROM email_messages WHERE id = ?", id);
    assertThat(row)
        .containsEntry("attempts", 0)
        .containsEntry("retry_step", 1)
        .containsEntry("last_error_code", "UNEXPECTED_FAILURE");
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

  // ==================== RECOVERY SAFETY STOP TESTS (review L5) ====================

  @Test
  void givenCrashedAttemptsAroundTheSafetyStop_whenRecovered_thenOnlyTheFortiethFails() {
    // Given: two crashed messages with 38 and 39 counted failures before the crash
    UUID belowStop = insert(START, MAX_AGE);
    UUID atStop = insert(START, MAX_AGE);
    repository.claim(OWNER, START, LEASE, 2, 0, 0);
    jdbc.update("UPDATE email_messages SET retry_step = 38 WHERE id = ?", belowStop);
    jdbc.update("UPDATE email_messages SET retry_step = 39 WHERE id = ?", atStop);

    // When: their leases expire
    List<Transition> recovered =
        repository.recoverExpiredLeases(START.plus(LEASE).plusSeconds(1), 10, 40);

    // Then: the crash is a counted failure; the 40th fails MAX_ATTEMPTS, content wiped
    assertThat(recovered).hasSize(2);
    assertThat(state(belowStop)).isEqualTo("RETRY_SCHEDULED");
    assertThat(
            jdbc.queryForObject(
                "SELECT retry_step FROM email_messages WHERE id = ?", Integer.class, belowStop))
        .isEqualTo(39);
    assertThat(state(atStop)).isEqualTo("FAILED");
    assertThat(
            jdbc.queryForMap(
                "SELECT last_error_code, retry_step, content_ciphertext FROM email_messages WHERE id = ?",
                atStop))
        .containsEntry("last_error_code", "MAX_ATTEMPTS")
        .containsEntry("retry_step", 40)
        .containsEntry("content_ciphertext", null);
  }

  @Test
  void givenCrashedAttemptAtTheSafetyStopPastTheDeadline_whenRecovered_thenFailedExpired() {
    // Given
    UUID id = insert(START, MAX_AGE);
    repository.claim(OWNER, START, LEASE, 1, 0, 0);
    jdbc.update("UPDATE email_messages SET retry_step = 39 WHERE id = ?", id);

    // When: recovered after the deadline
    repository.recoverExpiredLeases(START.plus(MAX_AGE).plusSeconds(1), 10, 40);

    // Then: the deadline is the reason
    assertThat(state(id)).isEqualTo("FAILED");
    assertThat(
            jdbc.queryForObject(
                "SELECT last_error_code FROM email_messages WHERE id = ?", String.class, id))
        .isEqualTo("EXPIRED");
  }

  // ==================== SENT CODE TESTS (review L2) ====================

  @Test
  void givenEarlierRateLimit_whenMarkedSent_thenNoStaleCodeAndMissingIdRecorded() {
    // Given: two messages rate limited once, then claimed again
    UUID withId = insert(START, MAX_AGE);
    UUID withoutId = insert(START, MAX_AGE);
    for (ClaimedEmail claimed : repository.claim(OWNER, START, LEASE, 2, 0, 0).messages()) {
      repository.scheduleRetry(claimed.fence(OWNER), START, false, "RATE_LIMITED", START);
    }
    List<ClaimedEmail> again = repository.claim(OWNER, START, LEASE, 2, 0, 0).messages();

    // When
    repository.markSent(fenceOf(again, withId), "resend", "provider-id", START);
    repository.markSent(fenceOf(again, withoutId), "resend", null, START);

    // Then
    assertThat(
            jdbc.queryForObject(
                "SELECT last_error_code FROM email_messages WHERE id = ?", String.class, withId))
        .isNull();
    assertThat(
            jdbc.queryForObject(
                "SELECT last_error_code FROM email_messages WHERE id = ?", String.class, withoutId))
        .isEqualTo(EmailMessageRepository.PROVIDER_ID_MISSING);
  }

  // ==================== BUDGET WINDOW TESTS (R1, R2) ====================

  @Test
  void givenSentAroundUtcMidnightAndWindowStart_whenBudgetRead_thenWindowsStartAtTheirBoundaries() {
    // Given: sends one millisecond either side of the UTC day start and of the start of the
    // rolling 31-day window (decision D-E45), and one exactly at the window's start
    Instant now = Instant.parse("2026-12-14T10:00:00Z");
    Instant dayStart = Instant.parse("2026-12-14T00:00:00Z");
    Instant windowStart = now.minus(EmailMessageRepository.MONTHLY_WINDOW);
    seedSent(dayStart.minusMillis(1));
    seedSent(dayStart);
    seedSent(windowStart.minusMillis(1));
    seedSent(windowStart);
    seedSent(windowStart.plusMillis(1));
    insert(START, MAX_AGE);
    claimOne(START);

    // When
    BudgetUse use = repository.budgetUse(now);

    // Then: the day holds the send at its start; the window holds the sends after its start (a send
    // exactly 31 days ago has left it) and the two of today and yesterday; the message in flight is
    // reserved
    assertThat(use.sentToday()).isEqualTo(1);
    assertThat(use.sentInWindow()).isEqualTo(3);
    assertThat(use.reserved()).isEqualTo(1);
  }

  /**
   * How a message ended (decision 54, D-E71 as clarified on 2026-12-13): it counts against the
   * budget once any attempt had an unknown outcome, whatever came after, because that attempt may
   * have been sent; a message whose answers were all definitive never counts.
   */
  enum TerminalHistory {
    SERVER_ERRORS_THEN_SAFETY_STOP(0, "FAILED"),
    SERVER_ERRORS_THEN_EXPIRED(0, "FAILED"),
    DEFINITIVE_ANSWERS_ONLY_THEN_REJECTED(0, "FAILED"),
    CRASH_THEN_EXPIRED(1, "FAILED"),
    TIMEOUT_THEN_EXPIRED(1, "FAILED"),
    TIMEOUT_THEN_SERVER_ERROR_THEN_EXPIRED(1, "FAILED"),
    TIMEOUT_THEN_RATE_LIMIT_THEN_SERVER_ERRORS_THEN_EXPIRED(1, "FAILED"),
    TIMEOUT_THEN_CONCURRENT_REQUEST_THEN_REJECTED(1, "FAILED"),
    TIMEOUTS_THEN_SAFETY_STOP(1, "FAILED"),
    TIMEOUT_THEN_CANCELLED(1, "CANCELLED"),
    CANCELLED_BEFORE_ANY_REQUEST(0, "CANCELLED"),
    PROVIDER_REJECTED(0, "FAILED"),
    NO_REQUEST(0, "FAILED");

    final int counted;
    final String state;

    TerminalHistory(int counted, String state) {
      this.counted = counted;
      this.state = state;
    }
  }

  @Test
  void
      givenWaitingRetryWithAnUnknownOutcome_whenBudgetRead_thenReservedUntilItEndsAndCountedOnce() {
    // Given: one message whose request timed out, waiting for its retry, and one whose answer was a
    // server error, waiting too (core final re-check 1)
    insert(START, Duration.ofHours(1));
    repository.scheduleRetryOutcomeUnknown(
        claimOne(START).fence(OWNER), START.plusSeconds(60), "TIMEOUT", START);
    insert(START, Duration.ofHours(1));
    repository.scheduleRetry(
        claimOne(START).fence(OWNER), START.plusSeconds(60), true, "HTTP_5XX", START);

    // When
    BudgetUse waiting = repository.budgetUse(START);
    repository.expireOverdue(START.plus(Duration.ofHours(2)), 200);
    BudgetUse ended = repository.budgetUse(START.plus(Duration.ofHours(2)));

    // Then: the possibly sent one holds its unit while it waits, as a SENDING row does, and only
    // once it has ended does the terminal count take it over: never both, never neither
    assertThat(waiting.sentToday()).isZero();
    assertThat(waiting.reserved()).isEqualTo(1);
    assertThat(ended.sentToday()).isEqualTo(1);
    assertThat(ended.sentInWindow()).isEqualTo(1);
    assertThat(ended.reserved()).isZero();
  }

  // ==================== RESERVED RETRIES AT THE LIMIT (core final review) ====================

  @Test
  void givenAsManyDueRetriesWithAnUnknownOutcomeAsTheDailyLimit_whenClaimed_thenAllAreClaimed() {
    // Given: three messages claimed together, each of whose requests timed out, due again: they
    // fill a daily limit of 3 with reservations
    List<UUID> ids =
        List.of(insert(START, MAX_AGE), insert(START, MAX_AGE), insert(START, MAX_AGE));
    List<ClaimedEmail> first = repository.claim(OWNER, START, LEASE, 3, 0, 0).messages();
    assertThat(first).extracting(ClaimedEmail::id).containsExactlyInAnyOrderElementsOf(ids);
    for (ClaimedEmail message : first) {
      repository.scheduleRetryOutcomeUnknown(message.fence(OWNER), START, "TIMEOUT", START);
    }
    BudgetUse before = repository.budgetUse(START);
    assertThat(before.sentToday()).isZero();
    assertThat(before.reserved()).isEqualTo(3);

    // When
    Claim claim = repository.claim(OWNER, START, LEASE, 10, 3, 0);

    // Then: their units are already reserved, so their retries need no free unit, and each is
    // still counted once
    assertThat(claim.messages())
        .extracting(ClaimedEmail::id)
        .containsExactlyInAnyOrderElementsOf(ids);
    assertThat(repository.budgetUse(START).reserved()).isEqualTo(3);
  }

  @Test
  void givenOneBelowTheLimitWithAReservedRetryAndAPlainMessage_whenClaimed_thenOnlyTheRetry() {
    // Given: one send today under a daily limit of 2, one timed-out message due again, and one
    // new message due first
    seedSent(START.minusSeconds(60));
    UUID retry = insert(START, MAX_AGE);
    repository.scheduleRetryOutcomeUnknown(claimOne(START).fence(OWNER), START, "TIMEOUT", START);
    UUID plain = insert(START.minusSeconds(30), MAX_AGE);

    // When
    Claim claim = repository.claim(OWNER, START, LEASE, 10, 2, 0);

    // Then: the retry moves its reserved unit; the plain message would need a third
    assertThat(claim.messages()).extracting(ClaimedEmail::id).containsExactly(retry);
    assertThat(state(plain)).isEqualTo("PENDING");
  }

  @Test
  void givenAReservedRetryAndPlainMessages_whenClaimed_thenTheRetryTakesNoSecondUnit() {
    // Given: a daily limit of 2, nothing sent, one timed-out message due again and two new ones
    UUID retry = insert(START, MAX_AGE);
    repository.scheduleRetryOutcomeUnknown(claimOne(START).fence(OWNER), START, "TIMEOUT", START);
    insert(START, MAX_AGE);
    insert(START, MAX_AGE);

    // When
    Claim claim = repository.claim(OWNER, START, LEASE, 10, 2, 0);
    BudgetUse use = repository.budgetUse(START);

    // Then: the retry and one new message, each counted once, and the limit is never exceeded
    assertThat(claim.messages()).hasSize(2);
    assertThat(claim.messages()).extracting(ClaimedEmail::id).contains(retry);
    assertThat(use.sentToday() + use.reserved()).isEqualTo(2);
    assertThat(repository.claim(OWNER, START, LEASE, 10, 2, 0).messages()).isEmpty();
  }

  static Stream<Arguments> budgetPredicates() {
    return Stream.of(
        Arguments.of(
            "idx_email_messages_outcome_unknown", EmailMessageRepository.BUDGET_COUNTED_UNSENT),
        Arguments.of(
            "idx_email_messages_waiting_outcome_unknown",
            EmailMessageRepository.BUDGET_RESERVED_WAITING));
  }

  @ParameterizedTest
  @MethodSource("budgetPredicates")
  void givenABudgetPredicate_whenComparedWithItsPartialIndex_thenTheyAreTheSame(
      String index, String predicate) {
    // Given: PostgreSQL's own form of the shared predicate, from a scratch index dropped below
    jdbc.execute(
        "CREATE INDEX scratch_budget_predicate ON email_messages (terminal_at) WHERE " + predicate);
    try {
      // When
      String migration = indexPredicate(index);
      String shared = indexPredicate("scratch_budget_predicate");

      // Then: the budget's count can walk the index of V36 (EmailClaimPlanIntegrationTest), and the
      // retention floor uses the same constant
      assertThat(migration).isNotBlank().isEqualTo(shared);
    } finally {
      jdbc.execute("DROP INDEX scratch_budget_predicate");
    }
  }

  private String indexPredicate(String index) {
    return jdbc.queryForObject(
        "SELECT pg_get_expr(indpred, indrelid) FROM pg_index WHERE indexrelid = ?::regclass",
        String.class,
        index);
  }

  @ParameterizedTest
  @EnumSource(TerminalHistory.class)
  void givenTerminalMessage_whenBudgetRead_thenCountedOnceAnyAttemptHadAnUnknownOutcome(
      TerminalHistory history) {
    // Given: a message driven to its end through the repository with realistic attempts
    UUID subject = UUID.randomUUID();
    insert(START, Duration.ofHours(1), organizationId, subject);
    Instant end = START.plus(Duration.ofHours(2));
    switch (history) {
      case SERVER_ERRORS_THEN_SAFETY_STOP -> {
        for (int attempt = 1; attempt < 40; attempt++) {
          repository.scheduleRetry(claimOne(START).fence(OWNER), START, true, "HTTP_5XX", START);
        }
        repository.failClaimed(
            claimOne(START).fence(OWNER), FailureReason.MAX_ATTEMPTS, "resend", START);
      }
      case SERVER_ERRORS_THEN_EXPIRED -> {
        repository.scheduleRetry(claimOne(START).fence(OWNER), START, true, "HTTP_5XX", START);
        repository.expireOverdue(end, 200);
      }
      case DEFINITIVE_ANSWERS_ONLY_THEN_REJECTED -> {
        repository.scheduleRetry(claimOne(START).fence(OWNER), START, true, "HTTP_5XX", START);
        repository.scheduleRetry(claimOne(START).fence(OWNER), START, false, "RATE_LIMITED", START);
        repository.scheduleRetry(
            claimOne(START).fence(OWNER), START, false, "CONCURRENT_IDEMPOTENT_REQUESTS", START);
        repository.failClaimed(
            claimOne(START).fence(OWNER), FailureReason.PROVIDER_REJECTED, "resend", START);
      }
      case CRASH_THEN_EXPIRED -> {
        claimOne(START);
        repository.recoverExpiredLeases(START.plus(LEASE), 200, 40);
        repository.expireOverdue(end, 200);
      }
      case TIMEOUT_THEN_EXPIRED -> {
        repository.scheduleRetryOutcomeUnknown(
            claimOne(START).fence(OWNER), START, "TIMEOUT", START);
        repository.expireOverdue(end, 200);
      }
      case TIMEOUT_THEN_SERVER_ERROR_THEN_EXPIRED -> {
        repository.scheduleRetryOutcomeUnknown(
            claimOne(START).fence(OWNER), START, "TIMEOUT", START);
        repository.scheduleRetry(claimOne(START).fence(OWNER), START, true, "HTTP_5XX", START);
        repository.expireOverdue(end, 200);
      }
      case TIMEOUT_THEN_RATE_LIMIT_THEN_SERVER_ERRORS_THEN_EXPIRED -> {
        repository.scheduleRetryOutcomeUnknown(
            claimOne(START).fence(OWNER), START, "TIMEOUT", START);
        repository.scheduleRetry(claimOne(START).fence(OWNER), START, false, "RATE_LIMITED", START);
        repository.scheduleRetry(claimOne(START).fence(OWNER), START, true, "HTTP_5XX", START);
        repository.scheduleRetry(claimOne(START).fence(OWNER), START, true, "HTTP_5XX", START);
        repository.expireOverdue(end, 200);
      }
      case TIMEOUT_THEN_CONCURRENT_REQUEST_THEN_REJECTED -> {
        // A 409 concurrent_idempotent_requests means the earlier request is still in flight, and
        // invalid_idempotent_request says nothing about whether it was sent
        repository.scheduleRetryOutcomeUnknown(
            claimOne(START).fence(OWNER), START, "TIMEOUT", START);
        repository.scheduleRetry(
            claimOne(START).fence(OWNER), START, false, "CONCURRENT_IDEMPOTENT_REQUESTS", START);
        repository.failClaimed(
            claimOne(START).fence(OWNER),
            FailureReason.PROVIDER_IDEMPOTENCY_CONFLICT,
            "resend",
            START);
      }
      case TIMEOUTS_THEN_SAFETY_STOP -> {
        for (int attempt = 1; attempt < 40; attempt++) {
          repository.scheduleRetryOutcomeUnknown(
              claimOne(START).fence(OWNER), START, "TIMEOUT", START);
        }
        repository.failClaimed(
            claimOne(START).fence(OWNER), FailureReason.MAX_ATTEMPTS, "resend", true, START);
      }
      case TIMEOUT_THEN_CANCELLED -> {
        // The invitee accepts while the retry waits: the first request may have been sent
        repository.scheduleRetryOutcomeUnknown(
            claimOne(START).fence(OWNER), START, "TIMEOUT", START);
        repository.cancelWaitingForSubjects(
            organizationId,
            EmailSubjectType.API_KEY,
            List.of(subject),
            CancelReason.INVITATION_CLOSED,
            START);
      }
      case CANCELLED_BEFORE_ANY_REQUEST ->
          repository.cancelWaitingForSubjects(
              organizationId,
              EmailSubjectType.API_KEY,
              List.of(subject),
              CancelReason.INVITATION_CLOSED,
              START);
      case PROVIDER_REJECTED ->
          repository.failClaimed(
              claimOne(START).fence(OWNER), FailureReason.PROVIDER_REJECTED, "resend", START);
      case NO_REQUEST ->
          repository.failClaimed(
              claimOne(START).fence(OWNER), FailureReason.CONTENT_UNAVAILABLE, null, START);
    }

    // When
    BudgetUse use = repository.budgetUse(end);

    // Then: a terminal row counts once any of its requests may have been accepted
    assertThat(jdbc.queryForObject("SELECT state FROM email_messages", String.class))
        .isEqualTo(history.state);
    assertThat(use.sentToday()).isEqualTo(history.counted);
    assertThat(use.sentInWindow()).isEqualTo(history.counted);
    assertThat(use.reserved()).isZero();
  }

  @Test
  void givenMonthlyBudgetUsedUpThirtyOneDaysAgo_whenTheThirtyFirstDayEnds_thenTheBudgetReturns() {
    // Given: a monthly budget of 3, used up by sends at 10:00 on 13 November (D-E45)
    Instant sent = Instant.parse("2026-11-13T10:00:00Z");
    seedSent(sent);
    seedSent(sent);
    seedSent(sent);
    Instant before = sent.plus(EmailMessageRepository.MONTHLY_WINDOW).minusSeconds(1);
    Instant at = sent.plus(EmailMessageRepository.MONTHLY_WINDOW);
    insert(before.minus(Duration.ofMinutes(1)), MAX_AGE);

    // When: claimed one second before the sends are 31 days old, and when they are
    int claimedBefore = repository.claim(OWNER, before, LEASE, 1, 0, 3).messages().size();
    int claimedAt = repository.claim(OWNER, at, LEASE, 1, 0, 3).messages().size();

    // Then: a calendar month (1 December) would have freed the budget twelve days earlier; the
    // rolling window frees it on the 31st day only
    assertThat(claimedBefore).isZero();
    assertThat(claimedAt).isOne();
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
    assertThatThrownBy(() -> repository.recoverExpiredLeases(START, limit, 40))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> repository.expireOverdue(START, limit))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 200})
  void givenHousekeepingLimitAtTheBounds_whenRun_thenAccepted(int limit) {
    // When / Then
    assertThat(repository.recoverExpiredLeases(START, limit, 40)).isEmpty();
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
