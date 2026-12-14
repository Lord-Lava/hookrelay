package com.hookrelay.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.notification.application.EmailDispatchJob;
import com.hookrelay.notification.application.EmailDispatchJob.TickResult;
import com.hookrelay.notification.application.EmailErrorCodes;
import com.hookrelay.notification.application.EmailMeters;
import com.hookrelay.notification.application.EmailNotificationService;
import com.hookrelay.notification.application.EmailNotificationService.QueuedEmail;
import com.hookrelay.notification.application.EmailSendPolicy;
import com.hookrelay.notification.application.EmailSendPolicy.Decision;
import com.hookrelay.notification.application.EmailSender;
import com.hookrelay.notification.application.EmailTestProperties;
import com.hookrelay.notification.application.NotificationEmailProperties;
import com.hookrelay.notification.application.NotificationEmailProperties.Budget;
import com.hookrelay.notification.application.OutgoingEmail;
import com.hookrelay.notification.application.SendOutcome;
import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.notification.domain.EmailMessageState;
import com.hookrelay.notification.domain.EmailSubjectType;
import com.hookrelay.notification.infrastructure.capture.CaptureEmailSender;
import com.hookrelay.notification.infrastructure.resend.ResendClient;
import com.hookrelay.notification.infrastructure.resend.ResendEmailSender;
import com.hookrelay.notification.infrastructure.resend.ResendProperties;
import com.hookrelay.notification.repository.EmailMessageRepository;
import com.hookrelay.notification.repository.EmailMessageRepository.ClaimedEmail;
import com.hookrelay.notification.repository.EmailMessageRepository.DeliveryState;
import com.hookrelay.security.EmailContentCipher;
import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.email.EmailFixtures;
import com.hookrelay.testsupport.email.EmailFixtures.Recipient;
import com.hookrelay.testsupport.email.FakeResendServer;
import com.hookrelay.testsupport.email.FakeResendServer.Answer;
import com.hookrelay.testsupport.email.FakeResendServer.Delivered;
import com.hookrelay.testsupport.email.FakeResendServer.RecordedRequest;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.MutableClock;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.TestCertificates;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The email outbox end to end against PostgreSQL and the fake Resend API over loopback TLS ({@code
 * docs/EMAIL_PLAN.md} Sections 7 and 18, E5): enqueue in the business transaction, the dispatch
 * loop, retries, expiry and recovery, the sending budget, the holds, fencing and the content wipe.
 *
 * <p>Time is the context's {@link MutableClock} (decision D-E30): every statement compares with it,
 * so hours of retries and outages pass without a sleep. The context's dispatch loop is not
 * scheduled ({@code worker.scheduling-enabled=false}); tests tick it, or a loop of their own built
 * on the same repository and clock with fresh holds and meters, so that one test's hold never
 * reaches another test.
 */
@Import(EmailOutboxIntegrationTest.EmailOutboxConfiguration.class)
class EmailOutboxIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final Instant START = Instant.parse("2026-12-14T10:00:00Z");
  private static final String CONTEXT_WORKER = "worker-a";
  private static final Budget NO_BUDGET = new Budget(0, 0);
  private static final long SEED = 20261212L;

  /** The headers Resend sees besides the body; R5 requires them unchanged across retries. */
  private static final List<String> PROVIDER_HEADERS =
      List.of("authorization", "idempotency-key", "content-type", "user-agent");

  private static final FakeResendServer RESEND =
      FakeResendServer.start(EmailTestProperties.SYNTHETIC_API_KEY);

  @DynamicPropertySource
  static void email(DynamicPropertyRegistry registry) {
    String prefix = "hookrelay.notification.email.";
    registry.add(prefix + "enabled", () -> "true");
    registry.add(prefix + "provider", () -> "resend");
    registry.add(prefix + "from-address", () -> EmailFixtures.FROM);
    registry.add(prefix + "resend.base-url", RESEND::baseUrl);
    registry.add(prefix + "resend.api-key", () -> EmailTestProperties.SYNTHETIC_API_KEY);
    registry.add(prefix + "worker.instance-id", () -> CONTEXT_WORKER);
    registry.add(prefix + "worker.scheduling-enabled", () -> "false");
    registry.add(prefix + "worker.min-send-interval", () -> "0s");
    registry.add(prefix + "budget.daily-limit", () -> "0");
    registry.add(prefix + "budget.monthly-limit", () -> "0");
  }

  @Autowired private EmailNotificationService service;
  @Autowired private EmailMessageRepository repository;
  @Autowired private EmailDispatchJob contextJob;
  @Autowired private EmailContentCipher cipher;
  @Autowired private EmailSender sender;
  @Autowired private MutableClock clock;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private TransactionTemplate transactions;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private MeterRegistry contextRegistry;
  @Autowired private DataSource dataSource;

  private EmailFixtures fixtures;
  private UUID organization;
  private Recipient owner;

  @BeforeEach
  void setUp() {
    clock.set(START);
    RESEND.reset();
    fixtures = new EmailFixtures(jdbc);
    fixtures.truncate();
    organization = fixtures.organization("email outbox");
    owner = fixtures.member(organization, "owner");
  }

  @AfterAll
  static void stopFake() {
    RESEND.close();
  }

  // ==================== ERASURE (SECTION 14.2, REVIEW M5) ====================

  @Test
  void givenAccountDeleted_whenErased_thenOtherMailsCancelledAndTerminalAddressesErased() {
    // Given: two sent mails of the user, its deletion notice, a waiting mail, another user's mail
    Recipient other = fixtures.member(organization, "other");
    UUID joined = enqueue(security(EmailKind.MEMBER_JOINED));
    UUID sent = enqueue(security(EmailKind.API_KEY_CREATED));
    contextJob.tick();
    UUID notice =
        enqueue(
            new QueuedEmail(
                EmailKind.ACCOUNT_DELETION_REQUESTED,
                null,
                owner.id(),
                owner.id(),
                null,
                "ACCOUNT_DELETION_REQUESTED:" + UUID.randomUUID() + ":" + owner.id(),
                EmailFixtures.envelope(owner.address()),
                null,
                null));
    UUID waitingAgain = enqueue(security(EmailKind.MEMBER_ROLE_CHANGED));
    UUID othersMail = enqueue(EmailFixtures.security(EmailKind.MEMBER_LEFT, organization, other));

    // When
    int cancelled =
        Objects.requireNonNull(
            transactions.execute(
                status -> service.eraseForDeletedUser(owner.id(), owner.address())));

    // Then
    assertThat(cancelled).isOne();
    assertThat(fixtures.row(joined))
        .containsEntry("state", "SENT")
        .containsEntry("recipient_address", null);
    assertThat(fixtures.row(sent))
        .containsEntry("state", "SENT")
        .containsEntry("recipient_address", null);
    assertThat(fixtures.row(waitingAgain))
        .containsEntry("state", "CANCELLED")
        .containsEntry("last_error_code", "RECIPIENT_DELETED")
        .containsEntry("recipient_address", null)
        .containsEntry("content_ciphertext", null);
    assertThat(fixtures.row(notice))
        .containsEntry("state", "PENDING")
        .containsEntry("recipient_address", owner.address());
    assertThat(fixtures.row(othersMail))
        .containsEntry("state", "PENDING")
        .containsEntry("recipient_address", other.address());
  }

  @Test
  void givenInvitationRowsToDeletedAddress_whenErased_thenAddressNullDespiteNoRecipientUser() {
    // Given: a waiting and a terminal invitation mail to the user's confirmed address
    Instant expiry = START.plus(Duration.ofDays(7));
    UUID terminal =
        enqueue(EmailFixtures.invitation(organization, UUID.randomUUID(), owner.address(), expiry));
    contextJob.tick();
    UUID waiting =
        enqueue(EmailFixtures.invitation(organization, UUID.randomUUID(), owner.address(), expiry));

    // When
    transactions.executeWithoutResult(
        status -> service.eraseForDeletedUser(owner.id(), owner.address()));

    // Then
    assertThat(fixtures.row(terminal)).containsEntry("recipient_address", null);
    assertThat(fixtures.row(waiting))
        .containsEntry("state", "CANCELLED")
        .containsEntry("last_error_code", "RECIPIENT_DELETED")
        .containsEntry("recipient_address", null)
        .containsEntry("subject_fingerprint", null);
  }

  @Test
  void givenInvitationRowSendingDuringErasure_whenAccepted_thenSentWithAddressErased() {
    // Given: an invitation mail to the user's confirmed address is being sent when the erasure of
    // the account's deletion (transaction 2) commits
    UUID sending =
        enqueue(
            EmailFixtures.invitation(
                organization, UUID.randomUUID(), owner.address(), START.plus(Duration.ofDays(7))));
    EmailSender erasingMidSend = erasingDuringTheRequest(sender);

    // When
    loop("erasing-node", NO_BUDGET, erasingMidSend, message -> Decision.ALLOW).tick();

    // Then: the request in flight completes; the terminal row keeps no address (review L3)
    assertThat(fixtures.row(sending))
        .containsEntry("state", "SENT")
        .containsEntry("recipient_address", null)
        .containsEntry("subject_fingerprint", null);
    assertThat(RESEND.mailbox()).hasSize(1);
  }

  @Test
  void givenInvitationRowSendingDuringErasure_whenRetryable_thenCancelledNotSentAgain() {
    // Given: the request in flight during the erasure fails retryably
    UUID sending =
        enqueue(
            EmailFixtures.invitation(
                organization, UUID.randomUUID(), owner.address(), START.plus(Duration.ofDays(7))));
    RESEND.script(Answer.error(500, "internal_server_error"));
    Loop loop =
        loop("erasing-node", NO_BUDGET, erasingDuringTheRequest(sender), message -> Decision.ALLOW);
    loop.tick();

    // When: the retry would be due
    clock.advance(Duration.ofHours(1));
    loop.tick();

    // Then: the erasure is completed instead: cancelled, wiped, never requested again
    assertThat(fixtures.row(sending))
        .containsEntry("state", "CANCELLED")
        .containsEntry("last_error_code", "RECIPIENT_DELETED")
        .containsEntry("recipient_address", null)
        .containsEntry("content_ciphertext", null)
        .containsEntry("subject_fingerprint", null);
    assertThat(RESEND.requestsWithKey(sending.toString())).hasSize(1);
  }

  @Test
  void givenWorkerReleasesTheRowBetweenErasureStatements_whenErased_thenStillCancelledNotSent()
      throws Exception {
    // Given: an invitation mail to the owner's address that a worker is sending (core re-review
    // N2: the worker moves it back to waiting right after the erasure's first statement)
    UUID id =
        enqueue(
            EmailFixtures.invitation(
                organization, UUID.randomUUID(), owner.address(), START.plus(Duration.ofDays(7))));
    ClaimedEmail claimed =
        repository
            .claim("racing-worker", clock.instant(), Duration.ofMinutes(2), 1, 0, 0)
            .messages()
            .getFirst();
    ExecutorService worker = Executors.newSingleThreadExecutor();
    AtomicReference<Future<?>> release = new AtomicReference<>();
    Runnable afterFirstStatement =
        () -> {
          if (release.get() != null) {
            return;
          }
          release.set(
              worker.submit(() ->
                  repository.scheduleRetry(
                      claimed.fence("racing-worker"),
                      clock.instant(),
                      true,
                      "HTTP_5XX",
                      clock.instant())));
          Poll.until(
              Duration.ofSeconds(10),
              "the worker's write done or waiting for the erasure's row lock",
              () -> release.get().isDone() || waitsForARowLock());
        };
    EmailMessageRepository erasing =
        new EmailMessageRepository(hookedJdbc(afterFirstStatement), transactions);

    // When: the erasure of the owner's account (offboarding transaction 2), then a tick
    try {
      transactions.executeWithoutResult(
          status -> erasing.eraseForDeletedUser(owner.id(), owner.address(), clock.instant()));
      release.get().get(30, TimeUnit.SECONDS);
      contextJob.tick();
    } finally {
      BoundedShutdown.stopOrFail(worker, Duration.ofSeconds(10));
    }

    // Then: the erasure finished on the row the worker gave back; it was never sent again
    assertThat(fixtures.row(id))
        .containsEntry("state", "CANCELLED")
        .containsEntry("last_error_code", "RECIPIENT_DELETED")
        .containsEntry("recipient_address", null);
    assertThat(RESEND.requests()).isEmpty();
  }

  @Test
  void givenFormerMembersWaitingMails_whenCancelled_thenTheDeactivationNoticeIsKept() {
    // Given: a member notice and the organization's deactivation notice wait for the owner
    UUID joined = enqueue(security(EmailKind.MEMBER_JOINED));
    UUID deactivated = enqueue(security(EmailKind.ORGANIZATION_DEACTIVATED));

    // When: the owner is no longer a member (features re-review N2)
    int cancelled =
        Objects.requireNonNull(
            transactions.execute(status ->
                service.cancelForRecipient(
                    organization, owner.id(), CancelReason.RECIPIENT_INELIGIBLE)));

    // Then: like the send-time check, the cancellation leaves the deactivation notice alone
    assertThat(cancelled).isOne();
    assertThat(fixtures.state(joined)).isEqualTo("CANCELLED");
    assertThat(fixtures.state(deactivated)).isEqualTo("PENDING");
  }

  @Test
  void givenDeletionNoticeSentAfterAnonymisation_whenTerminal_thenAddressErased() {
    // Given: the notice waits while the account is anonymised
    UUID notice =
        enqueue(
            new QueuedEmail(
                EmailKind.ACCOUNT_DELETION_REQUESTED,
                null,
                owner.id(),
                owner.id(),
                null,
                "ACCOUNT_DELETION_REQUESTED:" + UUID.randomUUID() + ":" + owner.id(),
                EmailFixtures.envelope(owner.address()),
                null,
                null));
    transactions.executeWithoutResult(
        status -> service.eraseForDeletedUser(owner.id(), owner.address()));
    fixtures.markDeleted(owner.id());

    // When
    contextJob.tick();

    // Then: sent (the send-time check allows a deleted recipient) and the address erased
    assertThat(fixtures.row(notice))
        .containsEntry("state", "SENT")
        .containsEntry("recipient_address", null);
    assertThat(RESEND.mailbox()).hasSize(1);
  }

  // ==================== ENQUEUE TESTS ====================

  @Test
  void givenEnqueuedInRolledBackTransaction_whenLoopRuns_thenNothingSent() {
    // Given: the business transaction that queued the email rolls back
    transactions.executeWithoutResult(status -> {
      service.enqueue(security(EmailKind.API_KEY_CREATED));
      status.setRollbackOnly();
    });

    // When
    TickResult result = contextJob.tick();

    // Then
    assertThat(result.claimed()).isZero();
    assertThat(fixtures.count()).isZero();
    assertThat(RESEND.requests()).isEmpty();
  }

  @Test
  void givenEnqueued_whenLoopRuns_thenSentOnceWithProviderId() {
    // Given
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    Instant expiresAt = expiresAt(id);

    // When
    TickResult result = contextJob.tick();

    // Then
    assertThat(result.sent()).isOne();
    Map<String, Object> row = fixtures.row(id);
    assertThat(row.get("state")).isEqualTo("SENT");
    assertThat(row.get("provider")).isEqualTo("resend");
    assertThat(RESEND.mailbox()).hasSize(1);
    Delivered delivered = RESEND.mailbox().getFirst();
    assertThat(delivered.idempotencyKey()).isEqualTo(id.toString());
    assertThat(row.get("provider_message_id")).isEqualTo(delivered.id());
    assertThat(row.get("attempts")).isEqualTo(1);
    assertThat(instant(row, "sent_at")).isEqualTo(START);
    assertThat(instant(row, "terminal_at")).isEqualTo(START);
    assertThat(row.get("content_ciphertext")).isNull();
    assertThat(row.get("locked_by")).isNull();
    assertThat(instant(row, "expires_at")).isEqualTo(expiresAt);
    assertThat(RESEND.requestsWithKey(id.toString())).hasSize(1);
  }

  @Test
  void givenNoTransaction_whenEnqueue_thenIllegalState() {
    // Given
    QueuedEmail email = security(EmailKind.API_KEY_CREATED);

    // When / Then
    assertThatThrownBy(() -> service.enqueue(email))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Email is queued only inside the business transaction");
    assertThat(fixtures.count()).isZero();
  }

  @Test
  void givenRepeatedDedupeKey_whenEnqueued_thenDuplicateKeyAndCallerRolledBack() {
    // Given
    QueuedEmail email = security(EmailKind.API_KEY_CREATED);
    enqueue(email);

    // When / Then: the atomic enqueue fails, and with it the caller's transaction
    assertThatThrownBy(() -> enqueue(email)).isInstanceOf(DuplicateKeyException.class);
    assertThat(fixtures.count()).isOne();
  }

  @Test
  void givenRepeatedDedupeKey_whenEnqueuedBestEffort_thenEmptyAndCallerCommitted() {
    // Given
    QueuedEmail email = security(EmailKind.API_KEY_REVOKED);
    Optional<UUID> first = transactions.execute(status -> service.enqueueBestEffort(email));

    // When: the caller's own write and a repeated notification in one transaction
    Optional<UUID> second =
        transactions.execute(status -> {
          fixtures.organization("committed alongside");
          return service.enqueueBestEffort(email);
        });

    // Then
    assertThat(first).isPresent();
    assertThat(second).isEmpty();
    assertThat(fixtures.count()).isOne();
    assertThat(organizationCount()).isEqualTo(2);
  }

  @Test
  void givenInsertFailureInSavepoint_whenEnqueuedBestEffort_thenCallerCommitsAndFailureCounted() {
    // Given: a notification whose insert fails (its organization does not exist)
    QueuedEmail broken =
        EmailFixtures.security(EmailKind.API_KEY_CREATED, UUID.randomUUID(), owner);
    double failuresBefore = lifecycle(contextRegistry, "enqueue_failed", "none");

    // When: the caller writes, then notifies, in one transaction
    Optional<UUID> queued =
        transactions.execute(status -> {
          fixtures.organization("security action");
          return service.enqueueBestEffort(broken);
        });

    // Then: the savepoint absorbed the failure; the caller's write committed (D-E29, R10)
    assertThat(queued).isEmpty();
    assertThat(organizationCount()).isEqualTo(2);
    assertThat(fixtures.count()).isZero();
    assertThat(lifecycle(contextRegistry, "enqueue_failed", "none") - failuresBefore).isOne();
  }

  @Test
  void givenEmailDisabled_whenEnqueued_thenCancelledEmailDisabled() {
    // Given: an instance with email disabled
    EmailNotificationService disabled =
        new EmailNotificationService(
            repository,
            cipher,
            disabledProperties(),
            new EmailMeters(new SimpleMeterRegistry()),
            transactionManager,
            clock);

    // When
    UUID id = transactions.execute(status -> disabled.enqueue(security(EmailKind.API_KEY_REVOKED)));
    TickResult result = contextJob.tick();

    // Then: cancelled at once, without content or address (review L2), and never sent
    Map<String, Object> row = fixtures.row(id);
    assertThat(row.get("state")).isEqualTo("CANCELLED");
    assertThat(row.get("last_error_code")).isEqualTo("EMAIL_DISABLED");
    assertThat(row.get("content_ciphertext")).isNull();
    assertThat(row.get("recipient_address")).isNull();
    assertThat(row.get("subject_fingerprint")).isNull();
    assertThat(instant(row, "terminal_at")).isEqualTo(START);
    assertThat(result.claimed()).isZero();
    assertThat(RESEND.requests()).isEmpty();
  }

  // ==================== DISPATCH, RECOVERY AND RETRY TESTS ====================

  @Test
  void givenTwoWorkersAndFiftyMessages_whenClaimingConcurrently_thenEachSentExactlyOnceByFake()
      throws InterruptedException, ExecutionException, TimeoutException {
    // Given
    List<UUID> ids = enqueueSecurity(50);
    List<Loop> loops = List.of(loop("worker-1"), loop("worker-2"));
    AtomicInteger next = new AtomicInteger();

    // When: both instances drain the queue at the same time
    List<Integer> sent = Races.race(2, () -> drain(loops.get(next.getAndIncrement())));

    // Then: every message sent once, by one instance, with one request
    assertThat(sent.stream().mapToInt(Integer::intValue).sum()).isEqualTo(50);
    assertThat(fixtures.count("SENT")).isEqualTo(50);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM email_messages WHERE attempts <> 1", Integer.class))
        .isZero();
    assertThat(RESEND.requests()).hasSize(50);
    assertThat(RESEND.mailbox().stream().map(Delivered::idempotencyKey))
        .containsExactlyInAnyOrderElementsOf(ids.stream().map(UUID::toString).toList());
  }

  @Test
  void givenExpiredLease_whenRecovered_thenRetriedWithSameIdempotencyKey() {
    // Given: an instance that crashed after the provider accepted, before recording the outcome
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    Loop crashed = loop("crashed-node", NO_BUDGET, new CrashingSender(sender));
    assertThatThrownBy(crashed::tick).isInstanceOf(SimulatedCrash.class);
    assertThat(fixtures.state(id)).isEqualTo("SENDING");
    String firstProviderId = RESEND.mailbox().getFirst().id();

    // When: its lease expires and another instance ticks
    clock.advance(Duration.ofSeconds(121));
    TickResult result = contextJob.tick();

    // Then: recovered and sent again with the same key and bytes; the provider answers the first ID
    assertThat(result.recovered()).isOne();
    Map<String, Object> row = fixtures.row(id);
    assertThat(row.get("state")).isEqualTo("SENT");
    assertThat(row.get("provider_message_id")).isEqualTo(firstProviderId);
    assertThat(row.get("attempts")).isEqualTo(2);
    // the crash is a counted failure, so a message that crashes every time meets max-attempts
    assertThat(row.get("retry_step")).isEqualTo(1);
    List<RecordedRequest> requests = RESEND.requestsWithKey(id.toString());
    assertThat(requests).hasSize(2);
    assertThat(requests.get(1).body()).isEqualTo(requests.get(0).body());
    assertThat(RESEND.mailbox()).hasSize(1);
    assertThat(crashed.loopFailures()).isOne();
  }

  @Test
  void
      givenCrashedSendPastExpiry_whenRecoveryRuns_thenFailedExpiredContentWipedAndBatchContinues() {
    // Given: a message claimed by an instance that crashed; its lease and its deadline have passed
    UUID crashed = enqueue(security(EmailKind.API_KEY_CREATED));
    Instant expiresAt = expiresAt(crashed);
    assertThat(repository.claim("crashed-node", START, Duration.ofSeconds(60), 1, 0, 0).messages())
        .hasSize(1);
    clock.advance(Duration.ofHours(23).plusMinutes(1));
    // and two healthy messages queued since
    UUID first = enqueue(security(EmailKind.API_KEY_REVOKED));
    UUID second = enqueue(security(EmailKind.MEMBER_REMOVED));

    // When
    TickResult result = contextJob.tick();

    // Then: recovery terminates the crashed row instead of aborting; the batch is sent
    assertThat(result.recovered()).isOne();
    assertFailedExpired(crashed, expiresAt);
    assertThat(instant(fixtures.row(crashed), "terminal_at")).isEqualTo(clock.instant());
    assertThat(RESEND.requestsWithKey(crashed.toString())).isEmpty();
    assertThat(fixtures.state(first)).isEqualTo("SENT");
    assertThat(fixtures.state(second)).isEqualTo("SENT");
  }

  @Test
  void givenReleaseOfExpiredRow_whenLeaseBudgetShort_thenFailedExpiredNotConstraintViolation() {
    // Given: two messages claimed together a minute before their deadline; the first request takes
    // 105 s, so the second has less lease left than one request needs
    List<UUID> ids = enqueueSecurity(2);
    Instant expiresAt = expiresAt(ids.getFirst());
    clock.set(expiresAt.minusSeconds(60));
    AtomicBoolean slow = new AtomicBoolean(true);
    Loop loop =
        loop(
            "worker-b",
            NO_BUDGET,
            new InterceptingSender(
                sender,
                email -> {
                  if (slow.getAndSet(false)) {
                    clock.advance(Duration.ofSeconds(105));
                  }
                }));

    // When
    TickResult result = loop.tick();

    // Then: one sent; the other, released past its deadline, failed EXPIRED without a request
    assertThat(result.sent()).isOne();
    assertThat(ids.stream().map(fixtures::state)).containsExactlyInAnyOrder("SENT", "FAILED");
    UUID released = "FAILED".equals(fixtures.state(ids.get(0))) ? ids.get(0) : ids.get(1);
    assertFailedExpired(released, expiresAt);
    assertThat(fixtures.row(released).get("attempts")).isEqualTo(0);
    assertThat(RESEND.requestsWithKey(released.toString())).isEmpty();
    assertThat(loop.lifecycle("failed", "expired")).isOne();
  }

  @Test
  void givenRetryable_whenSendFails_thenRetryScheduledWithBackoff() {
    // Given
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    Instant expiresAt = expiresAt(id);
    RESEND.script(Answer.error(503, "service_unavailable"));

    // When
    contextJob.tick();

    // Then: the first counted failure, a 30 s step with equal jitter
    Map<String, Object> row = fixtures.row(id);
    assertThat(row.get("state")).isEqualTo("RETRY_SCHEDULED");
    assertThat(row.get("last_error_code")).isEqualTo("HTTP_5XX");
    assertThat(row.get("attempts")).isEqualTo(1);
    assertThat(row.get("retry_step")).isEqualTo(1);
    assertThat(instant(row, "available_at"))
        .isBetween(START.plusSeconds(15), START.plusSeconds(45));
    assertThat(row.get("content_ciphertext")).isNotNull();
    assertThat(row.get("locked_by")).isNull();
    assertThat(instant(row, "expires_at")).isEqualTo(expiresAt);
  }

  @Test
  void
      givenSixHourProviderOutage_whenClockAdvancedThroughIt_thenQueueDrainsAfterRecoveryAndNothingFailed() {
    // Given: five messages, and a provider that answers 503 for six hours
    List<UUID> ids = enqueueSecurity(5);
    Instant outageEnd = START.plus(Duration.ofHours(6));
    Loop loop =
        loop(
            "worker-b",
            NO_BUDGET,
            new InterceptingSender(
                sender,
                email -> {
                  if (clock.instant().isBefore(outageEnd)) {
                    RESEND.script(Answer.error(503, "service_unavailable"));
                  }
                }));

    // When: the loop ticks every five minutes of clock time for eight hours
    for (int tick = 0; tick < 96; tick++) {
      loop.tick();
      clock.advance(Duration.ofMinutes(5));
    }

    // Then: everything sent after the outage, each message delivered once
    assertThat(fixtures.count("SENT")).isEqualTo(5);
    assertThat(fixtures.count("FAILED")).isZero();
    for (UUID id : ids) {
      assertThat(RESEND.requestsWithKey(id.toString()).size()).isGreaterThan(1);
      assertThat(
              RESEND.mailbox().stream()
                  .filter(delivered -> id.toString().equals(delivered.idempotencyKey())))
          .hasSize(1);
    }
    assertThat(loop.lifecycle("failed", "expired")).isZero();
  }

  @Test
  void givenOutageLongerThanMaxAge_whenExpired_thenFailedExpired() {
    // Given: a provider that answers 503 for longer than the message's 23 hours
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    Instant expiresAt = expiresAt(id);
    Loop loop =
        loop(
            "worker-b",
            NO_BUDGET,
            new InterceptingSender(
                sender, email -> RESEND.script(Answer.error(503, "service_unavailable"))));

    // When: the loop ticks every ten minutes for 24 hours
    for (int tick = 0; tick < 145; tick++) {
      loop.tick();
      clock.advance(Duration.ofMinutes(10));
    }

    // Then: the deadline, not the safety stop, ended it
    assertFailedExpired(id, expiresAt);
    assertThat((Integer) fixtures.row(id).get("attempts")).isBetween(2, 39);
    assertThat(instant(fixtures.row(id), "terminal_at"))
        .isBeforeOrEqualTo(expiresAt.plus(Duration.ofMinutes(10)));
    assertThat(RESEND.mailbox()).isEmpty();
    assertThat(loop.lifecycle("failed", "expired")).isOne();
  }

  @Test
  void
      givenThreeRetries_whenFakeRecordsRequests_thenBodiesAndProviderHeadersByteIdenticalToFirst() {
    // Given: three 503 answers before the provider accepts
    UUID id = enqueue(security(EmailKind.ENDPOINT_SIGNING_SECRET_ROTATED));
    RESEND.script(
        Answer.error(503, "service_unavailable"),
        Answer.error(503, "service_unavailable"),
        Answer.error(503, "service_unavailable"));
    Loop loop = loop("worker-b");

    // When: four attempts, ten minutes of clock time apart
    for (int attempt = 0; attempt < 4; attempt++) {
      loop.tick();
      clock.advance(Duration.ofMinutes(10));
    }

    // Then: every attempt sent the first attempt's bytes and provider headers (R5)
    assertThat(fixtures.state(id)).isEqualTo("SENT");
    List<RecordedRequest> requests = RESEND.requestsWithKey(id.toString());
    assertThat(requests).hasSize(4);
    RecordedRequest first = requests.getFirst();
    for (RecordedRequest later : requests.subList(1, requests.size())) {
      assertThat(later.body()).isEqualTo(first.body());
      for (String header : PROVIDER_HEADERS) {
        // Compared without printing either value.
        assertThat(Objects.equals(later.header(header), first.header(header)))
            .as("header %s identical to the first attempt's", header)
            .isTrue();
      }
    }
    assertThat(RESEND.mailbox()).hasSize(1);
  }

  @Test
  void givenRateLimitedAndConcurrent409_whenRetried_thenRetryStepNotIncremented() {
    // Given: a rate limit, then a concurrent request of the same key, then acceptance
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    RESEND.script(
        Answer.error(429, "rate_limit_exceeded").withHeader("retry-after", "2"),
        Answer.error(409, "concurrent_idempotent_requests"));
    Loop loop = loop("worker-b");

    // When / Then: the rate limit waits the provider's two seconds, uncounted
    loop.tick();
    Map<String, Object> limited = fixtures.row(id);
    assertThat(limited.get("last_error_code")).isEqualTo("RATE_LIMITED");
    assertThat(limited.get("retry_step")).isEqualTo(0);
    assertThat(limited.get("attempts")).isEqualTo(1);
    assertThat(instant(limited, "available_at")).isEqualTo(START.plusSeconds(2));

    // When / Then: the concurrent request waits 5 s plus jitter, uncounted
    clock.advance(Duration.ofSeconds(2));
    loop.tick();
    Map<String, Object> concurrent = fixtures.row(id);
    assertThat(concurrent.get("last_error_code")).isEqualTo("CONCURRENT_REQUEST");
    assertThat(concurrent.get("retry_step")).isEqualTo(0);
    assertThat(concurrent.get("attempts")).isEqualTo(2);
    assertThat(instant(concurrent, "available_at"))
        .isBetween(clock.instant().plusSeconds(5), clock.instant().plusSeconds(10));

    // When / Then: sent, still without a counted failure
    clock.advance(Duration.ofSeconds(10));
    loop.tick();
    Map<String, Object> sent = fixtures.row(id);
    assertThat(sent.get("state")).isEqualTo("SENT");
    assertThat(sent.get("retry_step")).isEqualTo(0);
    assertThat(sent.get("attempts")).isEqualTo(3);
  }

  /**
   * One answer of the fake for each row of Section 7.3's table, through the whole loop: the state,
   * code and counters the row ends with. A null code accepts any transient code (a dropped
   * connection surfaces as a connection failure or a timeout, depending on the platform).
   */
  static Stream<Arguments> providerAnswers() {
    return Stream.of(
        Arguments.of("2xx with an ID", Answer.ok("re-accepted"), "SENT", null, 1, 0, true),
        Arguments.of(
            "oversized 2xx",
            Answer.oversized(200, 70_000),
            "SENT",
            "PROVIDER_ID_MISSING",
            1,
            0,
            false),
        Arguments.of(
            "unparseable 2xx",
            Answer.json(200, "not json"),
            "SENT",
            "PROVIDER_ID_MISSING",
            1,
            0,
            false),
        Arguments.of(
            "500",
            Answer.error(500, "application_error"),
            "RETRY_SCHEDULED",
            "HTTP_5XX",
            1,
            1,
            false),
        Arguments.of("dropped connection", Answer.drop(), "RETRY_SCHEDULED", null, 1, 1, false),
        Arguments.of(
            "422",
            Answer.error(422, "validation_error"),
            "FAILED",
            "PROVIDER_REJECTED",
            1,
            0,
            false),
        Arguments.of(
            "400 invalid key",
            Answer.error(400, "invalid_idempotency_key"),
            "FAILED",
            "PROVIDER_REJECTED",
            1,
            0,
            false),
        Arguments.of(
            "409 modified body",
            Answer.error(409, "invalid_idempotent_request"),
            "FAILED",
            "PROVIDER_IDEMPOTENCY_CONFLICT",
            1,
            0,
            false),
        Arguments.of(
            "403 unverified domain",
            Answer.error(403, "validation_error"),
            "RETRY_SCHEDULED",
            "PROVIDER_AUTH",
            0,
            0,
            false),
        Arguments.of(
            "oversized 401",
            Answer.oversized(401, 70_000),
            "RETRY_SCHEDULED",
            "PROVIDER_AUTH",
            0,
            0,
            false));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("providerAnswers")
  void givenProviderAnswer_whenLoopSends_thenRowEndsAsThePlanTableSays(
      String label,
      Answer answer,
      String state,
      String code,
      int attempts,
      int retryStep,
      boolean providerId) {
    // Given
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    Instant expiresAt = expiresAt(id);
    RESEND.script(answer);

    // When
    loop("worker-b").tick();

    // Then
    Map<String, Object> row = fixtures.row(id);
    assertThat(row.get("state")).as(label).isEqualTo(state);
    if (code == null && !"SENT".equals(state)) {
      assertThat(EmailErrorCodes.TRANSIENT).as(label).contains((String) row.get("last_error_code"));
    } else {
      assertThat(row.get("last_error_code")).as(label).isEqualTo(code);
    }
    assertThat(row.get("attempts")).as(label).isEqualTo(attempts);
    assertThat(row.get("retry_step")).as(label).isEqualTo(retryStep);
    assertThat(row.get("provider_message_id") != null).as(label).isEqualTo(providerId);
    assertThat(instant(row, "expires_at")).as(label).isEqualTo(expiresAt);
    assertThat(RESEND.requestsWithKey(id.toString())).as(label).hasSize(1);
  }

  @Test
  void givenSlowProvider_whenResponseTimeoutPasses_thenCountedRetry() throws IOException {
    // Given: a client with a one-second response timeout and an answer three seconds late
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    RESEND.script(Answer.error(500, "application_error").after(Duration.ofSeconds(3)));
    try (ResendEmailSender impatient =
        new ResendEmailSender(
            new ResendClient(
                new ResendProperties(
                    RESEND.baseUrl(),
                    EmailTestProperties.SYNTHETIC_API_KEY,
                    Duration.ofSeconds(1),
                    Duration.ofSeconds(1),
                    Duration.ofSeconds(2),
                    null,
                    null),
                "HookRelay/test",
                TestCertificates.clientSslContext()))) {
      Loop loop = loop("worker-b", NO_BUDGET, impatient);

      // When
      loop.tick();

      // Then
      Map<String, Object> row = fixtures.row(id);
      assertThat(row.get("state")).isEqualTo("RETRY_SCHEDULED");
      assertThat(row.get("last_error_code")).isIn("TIMEOUT", "TOTAL_DEADLINE_EXCEEDED");
      assertThat(row.get("retry_step")).isEqualTo(1);
      assertThat(loop.providerRequests("timeout")).isOne();
    }
  }

  @Test
  void givenFortyFiveRateLimitsInARow_whenRetried_thenSentWithoutReachingTheSafetyStop() {
    // Given: 45 rate-limit answers before the provider accepts (review L1)
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    for (int answer = 0; answer < 45; answer++) {
      RESEND.script(Answer.error(429, "rate_limit_exceeded").withHeader("retry-after", "1"));
    }
    Loop loop = loop("worker-b");

    // When: a tick every two seconds of clock time
    for (int tick = 0; tick < 46; tick++) {
      loop.tick();
      clock.advance(Duration.ofSeconds(2));
    }

    // Then: uncounted outcomes never meet max-attempts (40); only the deadline bounds them
    Map<String, Object> row = fixtures.row(id);
    assertThat(row.get("state")).isEqualTo("SENT");
    assertThat(row.get("attempts")).isEqualTo(46);
    assertThat(row.get("retry_step")).isEqualTo(0);
    assertThat(row.get("last_error_code")).isNull();
    assertThat(loop.lifecycle("failed", "max_attempts")).isZero();
  }

  @Test
  void
      givenSenderThrowingForOneMessageEveryTime_whenTicked_thenOthersSentAndItStopsAtMaxAttempts() {
    // Given: a sender that fails unexpectedly for one message, every time (review L5)
    UUID poison = enqueue(security(EmailKind.API_KEY_CREATED));
    UUID healthy = enqueue(security(EmailKind.API_KEY_REVOKED));
    Loop loop =
        loop(
            "worker-b",
            NO_BUDGET,
            new InterceptingSender(
                sender,
                email -> {
                  if (email.messageId().equals(poison)) {
                    throw new IllegalStateException("unexpected");
                  }
                }));

    // When: the first tick, then a tick every hour of clock time for a day
    TickResult first = loop.tick();
    for (int tick = 0; tick < 24; tick++) {
      clock.advance(Duration.ofHours(1));
      loop.tick();
    }

    // Then: the batch went on at once; the poison message retried as counted failures until the
    // deadline or the safety stop ended it, never stalling a lease
    assertThat(first.sent()).isOne();
    assertThat(fixtures.state(healthy)).isEqualTo("SENT");
    Map<String, Object> row = fixtures.row(poison);
    assertThat(row.get("state")).isEqualTo("FAILED");
    assertThat(row.get("last_error_code")).isIn("EXPIRED", "MAX_ATTEMPTS");
    assertThat((Integer) row.get("retry_step")).isPositive();
    assertThat(RESEND.requestsWithKey(poison.toString())).isEmpty();
    assertThat(loop.loopFailures()).isZero();
  }

  // ==================== BUDGET TESTS (R1, R2) ====================

  @Test
  void givenDailyBudgetMinusOne_whenClaiming_thenOneMoreClaimed() {
    // Given: a daily budget of 5 with 4 sent today, and 3 due messages
    fixtures.sentRows(4, organization, owner, START.minus(Duration.ofHours(1)));
    List<UUID> due = enqueueSecurity(3);
    Loop loop = loop("worker-b", new Budget(5, 0));

    // When
    TickResult result = loop.tick();

    // Then
    assertThat(result.claimed()).isOne();
    assertThat(result.sent()).isOne();
    assertThat(due.stream().map(fixtures::state))
        .containsExactlyInAnyOrder("SENT", "PENDING", "PENDING");
    assertThat(loop.gauge(HookRelayMeters.EMAIL_BUDGET_DAILY_REMAINING)).isZero();
  }

  @Test
  void givenDailyBudgetReached_whenClaiming_thenNothingClaimedAndRowsUntouched() {
    // Given
    fixtures.sentRows(5, organization, owner, START.minus(Duration.ofHours(1)));
    List<UUID> due = enqueueSecurity(2);
    List<String> before = due.stream().map(fixtures::snapshot).toList();
    Loop loop = loop("worker-b", new Budget(5, 0));

    // When
    TickResult result = loop.tick();

    // Then: held in the table, not by the instance
    assertThat(result.claimed()).isZero();
    assertThat(result.held()).isFalse();
    assertThat(due.stream().map(fixtures::snapshot).toList()).isEqualTo(before);
    assertThat(RESEND.requests()).isEmpty();
  }

  @Test
  void givenDailyBudgetPlusOneDue_whenClaiming_thenExactlyBudgetSent() {
    // Given
    enqueueSecurity(6);
    Loop loop = loop("worker-b", new Budget(5, 0));

    // When
    TickResult result = loop.tick();

    // Then: exactly the budget, also when ticked again the same day
    assertThat(result.sent()).isEqualTo(5);
    assertThat(fixtures.count("SENT")).isEqualTo(5);
    assertThat(fixtures.count("PENDING")).isOne();
    assertThat(loop.tick().claimed()).isZero();
  }

  @Test
  void givenTwoInstancesAtLastBudgetUnit_whenClaimingConcurrently_thenOnlyOneClaims()
      throws InterruptedException, ExecutionException, TimeoutException {
    // Given: one unit of the daily budget left and four due messages
    fixtures.sentRows(4, organization, owner, START.minus(Duration.ofHours(1)));
    enqueueSecurity(4);
    List<Loop> loops =
        List.of(loop("worker-1", new Budget(5, 0)), loop("worker-2", new Budget(5, 0)));
    AtomicInteger next = new AtomicInteger();

    // When
    List<TickResult> results = Races.race(2, () -> loops.get(next.getAndIncrement()).tick());

    // Then: the advisory lock let exactly one claim the last unit
    assertThat(results.stream().mapToInt(TickResult::claimed).sum()).isOne();
    assertThat(fixtures.count("SENT")).isEqualTo(5);
    assertThat(fixtures.count("PENDING")).isEqualTo(3);
  }

  @Test
  void givenBudgetUsedUp_whenUtcMidnightPasses_thenHeldRowsSent() {
    // Given
    fixtures.sentRows(5, organization, owner, START.minus(Duration.ofHours(1)));
    List<UUID> held = enqueueSecurity(2);
    Loop loop = loop("worker-b", new Budget(5, 0));
    assertThat(loop.tick().claimed()).isZero();

    // When: the UTC day rolls over
    clock.set(Instant.parse("2026-12-15T00:00:00Z"));
    TickResult result = loop.tick();

    // Then
    assertThat(result.sent()).isEqualTo(2);
    assertThat(held.stream().map(fixtures::state)).containsOnly("SENT");
  }

  @Test
  void givenMonthlyBudgetReached_whenDailyLeft_thenHeld() {
    // Given: 20 of a monthly budget of 20 sent earlier this month, none today
    fixtures.sentRows(20, organization, owner, Instant.parse("2026-12-02T12:00:00Z"));
    UUID due = enqueue(security(EmailKind.API_KEY_CREATED));
    Loop loop = loop("worker-b", new Budget(10, 20));

    // When
    TickResult result = loop.tick();

    // Then
    assertThat(result.claimed()).isZero();
    assertThat(fixtures.state(due)).isEqualTo("PENDING");
    assertThat(loop.gauge(HookRelayMeters.EMAIL_BUDGET_DAILY_REMAINING)).isEqualTo(10.0);
    assertThat(loop.gauge(HookRelayMeters.EMAIL_BUDGET_MONTHLY_REMAINING)).isZero();
  }

  @Test
  void givenMonthlyBudgetMinusOne_whenClaiming_thenOneMoreClaimed() {
    // Given: 19 of a monthly budget of 20 sent earlier this month, no daily window, 3 due
    fixtures.sentRows(19, organization, owner, Instant.parse("2026-12-02T12:00:00Z"));
    List<UUID> due = enqueueSecurity(3);
    Loop loop = loop("worker-b", new Budget(0, 20));

    // When
    TickResult result = loop.tick();

    // Then: the last unit is used; the rest is held untouched
    assertThat(result.claimed()).isOne();
    assertThat(result.sent()).isOne();
    assertThat(due.stream().map(fixtures::state))
        .containsExactlyInAnyOrder("SENT", "PENDING", "PENDING");
    assertThat(loop.gauge(HookRelayMeters.EMAIL_BUDGET_MONTHLY_REMAINING)).isZero();
  }

  @Test
  void givenMonthlyBudgetPlusOneDue_whenClaiming_thenExactlyBudgetSent() {
    // Given: 18 of a monthly budget of 20 sent earlier this month, and 3 due (one too many)
    fixtures.sentRows(18, organization, owner, Instant.parse("2026-12-02T12:00:00Z"));
    enqueueSecurity(3);
    Loop loop = loop("worker-b", new Budget(0, 20));

    // When
    TickResult result = loop.tick();

    // Then: exactly the budget, also when ticked again
    assertThat(result.sent()).isEqualTo(2);
    assertThat(fixtures.count("SENT")).isEqualTo(20);
    assertThat(fixtures.count("PENDING")).isOne();
    assertThat(loop.tick().claimed()).isZero();
  }

  @Test
  void givenBudgetHeldPastDeadline_whenTick_thenFailedExpiredCounted() {
    // Given: a monthly budget used up for the rest of the month
    fixtures.sentRows(20, organization, owner, Instant.parse("2026-12-02T12:00:00Z"));
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    Instant expiresAt = expiresAt(id);
    Loop loop = loop("worker-b", new Budget(0, 20));
    assertThat(loop.tick().claimed()).isZero();

    // When: the message's deadline passes while it is held
    clock.set(expiresAt);
    TickResult result = loop.tick();

    // Then
    assertThat(result.expired()).isOne();
    assertFailedExpired(id, expiresAt);
    assertThat(loop.lifecycle("failed", "expired")).isOne();
  }

  @Test
  void givenConstrainedBudget_whenClaiming_thenPriorityThenOldestFirst() {
    // Given: two priority-3 and two priority-1 kinds, queued a minute apart, oldest first
    UUID joined = enqueue(security(EmailKind.MEMBER_JOINED));
    clock.advance(Duration.ofMinutes(1));
    UUID created = enqueue(security(EmailKind.API_KEY_CREATED));
    clock.advance(Duration.ofMinutes(1));
    UUID left = enqueue(security(EmailKind.MEMBER_LEFT));
    clock.advance(Duration.ofMinutes(1));
    UUID revoked = enqueue(security(EmailKind.API_KEY_REVOKED));
    clock.advance(Duration.ofMinutes(1));
    Loop loop = loop("worker-b", new Budget(3, 0));

    // When: the budget allows three
    loop.tick();

    // Then: both priority-1 messages, then the oldest priority-3 one (D-E46)
    assertThat(fixtures.state(created)).isEqualTo("SENT");
    assertThat(fixtures.state(revoked)).isEqualTo("SENT");
    assertThat(fixtures.state(joined)).isEqualTo("SENT");
    assertThat(fixtures.state(left)).isEqualTo("PENDING");
  }

  // ==================== HOLD AND DEADLINE TESTS (R3, R4) ====================

  @Test
  void givenDailyQuota429_whenSending_thenReleasedUnchangedAndInstanceHeldUntilUtcMidnight() {
    // Given
    List<UUID> ids = enqueueSecurity(2);
    RESEND.script(Answer.error(429, "daily_quota_exceeded"));
    Loop loop = loop("worker-b");

    // When
    TickResult result = loop.tick();

    // Then: one request; both messages released unchanged; the instance holds
    assertThat(result.held()).isTrue();
    assertThat(RESEND.requests()).hasSize(1);
    for (UUID id : ids) {
      assertReleasedUnchanged(id, "DAILY_QUOTA_EXCEEDED", START);
    }
    assertThat(loop.hold("quota")).isOne();
    // a tick just before midnight sends nothing
    clock.set(Instant.parse("2026-12-14T23:59:59Z"));
    assertThat(loop.tick().claimed()).isZero();
    assertThat(RESEND.requests()).hasSize(1);
    // after midnight and its jitter, both are sent
    clock.set(Instant.parse("2026-12-15T00:01:01Z"));
    assertThat(loop.tick().sent()).isEqualTo(2);
    assertThat(loop.hold("quota")).isZero();
  }

  @Test
  void givenMonthlyQuota429_whenSending_thenHeldAndRecheckedHourly() {
    // Given
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    RESEND.script(Answer.error(429, "monthly_quota_exceeded"));
    Loop loop = loop("worker-b");

    // When
    assertThat(loop.tick().held()).isTrue();

    // Then: released unchanged; nothing sent before the hourly re-check, then sent
    assertReleasedUnchanged(id, "MONTHLY_QUOTA_EXCEEDED", START);
    clock.advance(Duration.ofMinutes(59));
    assertThat(loop.tick().claimed()).isZero();
    clock.advance(Duration.ofMinutes(1));
    assertThat(loop.tick().sent()).isOne();
    assertThat(RESEND.requests()).hasSize(2);
  }

  @Test
  void givenRateLimited429_whenSending_thenMessageDelayedRestReleasedAndInstancePausedUntilDue() {
    // Given: two due messages and a rate limit answer with a 30 s Retry-After
    List<UUID> ids = enqueueSecurity(2);
    RESEND.script(Answer.error(429, "rate_limit_exceeded").withHeader("retry-after", "30"));
    Loop loop = loop("worker-b");

    // When
    TickResult result = loop.tick();

    // Then: one request; the instance pauses (the team's limit may be another environment's);
    // the limited message waits for the provider's delay, uncounted, the other is released as it
    // was
    assertThat(result.held()).isTrue();
    assertThat(result.sent()).isZero();
    assertThat(RESEND.requests()).hasSize(1);
    List<Map<String, Object>> rows = ids.stream().map(fixtures::row).toList();
    assertThat(rows).allSatisfy(row -> assertThat(row.get("state")).isEqualTo("RETRY_SCHEDULED"));
    assertThat(rows)
        .filteredOn(row -> instant(row, "available_at").equals(START.plusSeconds(30)))
        .hasSize(1)
        .allSatisfy(row -> {
          assertThat(row.get("last_error_code")).isEqualTo("RATE_LIMITED");
          assertThat(row.get("retry_step")).isEqualTo(0);
          assertThat(row.get("attempts")).isEqualTo(1);
        });
    assertThat(rows)
        .filteredOn(row -> instant(row, "available_at").equals(START))
        .hasSize(1)
        .allSatisfy(row -> {
          assertThat(row.get("last_error_code")).isEqualTo("RATE_LIMITED");
          assertThat(row.get("attempts")).isEqualTo(0);
        });
    assertThat(loop.hold("quota")).isZero();
    assertThat(loop.hold("auth")).isZero();

    // When: a tick inside the pause, and one when it ends
    clock.advance(Duration.ofSeconds(29));
    TickResult paused = loop.tick();
    int requestsInThePause = RESEND.requests().size();
    clock.advance(Duration.ofSeconds(1));
    TickResult resumed = loop.tick();

    // Then: nothing is claimed in the pause; afterwards both are sent
    assertThat(paused.held()).isTrue();
    assertThat(paused.claimed()).isZero();
    assertThat(requestsInThePause).isOne();
    assertThat(resumed.sent()).isEqualTo(2);
    assertThat(ids.stream().map(fixtures::state)).containsOnly("SENT");
  }

  @Test
  void givenRevokedKey_whenSending_thenMessagesReleasedUnchangedAndLoopPaused() throws IOException {
    // Given: three messages and an instance whose key the provider refuses
    List<UUID> ids = enqueueSecurity(3);
    try (ResendEmailSender revoked = sender("re_revoked_synthetic_key_not_a_secret")) {
      Loop loop = loop("worker-b", NO_BUDGET, revoked);

      // When
      TickResult result = loop.tick();

      // Then: one request; the whole batch released unchanged; the loop pauses, still healthy
      assertThat(result.held()).isTrue();
      assertThat(RESEND.requests()).hasSize(1);
      for (UUID id : ids) {
        assertReleasedUnchanged(id, "PROVIDER_AUTH", START);
      }
      assertThat(loop.hold("auth")).isOne();
      assertThat(loop.providerRequests("auth_failure")).isOne();
      clock.advance(Duration.ofMinutes(1));
      TickResult paused = loop.tick();
      assertThat(paused.held()).isTrue();
      assertThat(paused.claimed()).isZero();
      assertThat(RESEND.requests()).hasSize(1);
      assertThat(loop.loopFailures()).isZero();
    }
  }

  @Test
  void givenAuthPauseNearDeadline_whenClockPassesExpiry_thenFailedExpiredAndExpiresAtUnchanged() {
    // Given: a provider-auth failure two minutes before the deadline
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    Instant expiresAt = expiresAt(id);
    clock.set(expiresAt.minus(Duration.ofMinutes(2)));
    RESEND.script(Answer.error(401, "validation_error"));
    Loop loop = loop("worker-b");
    assertThat(loop.tick().held()).isTrue();
    assertThat(expiresAt(id)).isEqualTo(expiresAt);

    // When: the deadline passes during the five-minute pause
    clock.set(expiresAt.plusSeconds(1));
    TickResult result = loop.tick();

    // Then
    assertThat(result.expired()).isOne();
    assertFailedExpired(id, expiresAt);
  }

  @Test
  void givenRateLimitNearDeadline_whenClockPassesExpiry_thenFailedExpiredAndExpiresAtUnchanged() {
    // Given: a rate limit five seconds before the deadline, due again three seconds later
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    Instant expiresAt = expiresAt(id);
    clock.set(expiresAt.minusSeconds(5));
    RESEND.script(Answer.error(429, "rate_limit_exceeded").withHeader("retry-after", "3"));
    Loop loop = loop("worker-b");
    loop.tick();
    assertThat(fixtures.state(id)).isEqualTo("RETRY_SCHEDULED");

    // When: the next tick comes after the deadline
    clock.set(expiresAt.plusSeconds(1));
    TickResult result = loop.tick();

    // Then
    assertThat(result.expired()).isOne();
    assertFailedExpired(id, expiresAt);
    assertThat(RESEND.requests()).hasSize(1);
  }

  @Test
  void givenQuotaHoldNearDeadline_whenClockPassesExpiry_thenFailedExpiredAndExpiresAtUnchanged() {
    // Given: a daily quota hold that starts two minutes before the deadline
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    Instant expiresAt = expiresAt(id);
    clock.set(expiresAt.minus(Duration.ofMinutes(2)));
    RESEND.script(Answer.error(429, "daily_quota_exceeded"));
    Loop loop = loop("worker-b");
    assertThat(loop.tick().held()).isTrue();

    // When: the deadline passes during the hold
    clock.set(expiresAt.plusSeconds(1));
    TickResult result = loop.tick();

    // Then
    assertThat(result.expired()).isOne();
    assertFailedExpired(id, expiresAt);
  }

  @Test
  void givenBudgetHoldNearDeadline_whenClockPassesExpiry_thenFailedExpiredAndExpiresAtUnchanged() {
    // Given: today's budget used up two minutes before the deadline
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    Instant expiresAt = expiresAt(id);
    clock.set(expiresAt.minus(Duration.ofMinutes(2)));
    fixtures.sentRows(5, organization, owner, clock.instant().minus(Duration.ofHours(1)));
    Loop loop = loop("worker-b", new Budget(5, 0));
    assertThat(loop.tick().claimed()).isZero();

    // When
    clock.set(expiresAt.plusSeconds(1));
    TickResult result = loop.tick();

    // Then
    assertThat(result.expired()).isOne();
    assertFailedExpired(id, expiresAt);
    assertThat(RESEND.requests()).isEmpty();
  }

  @Test
  void
      givenConcurrent409NearDeadline_whenClockPassesExpiry_thenFailedExpiredAndExpiresAtUnchanged() {
    // Given: a concurrent request of the key 15 s before the deadline, due again within 10 s
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    Instant expiresAt = expiresAt(id);
    clock.set(expiresAt.minusSeconds(15));
    RESEND.script(Answer.error(409, "concurrent_idempotent_requests"));
    Loop loop = loop("worker-b");
    loop.tick();
    assertThat(fixtures.state(id)).isEqualTo("RETRY_SCHEDULED");

    // When
    clock.set(expiresAt.plusSeconds(1));
    TickResult result = loop.tick();

    // Then
    assertThat(result.expired()).isOne();
    assertFailedExpired(id, expiresAt);
  }

  @Test
  void givenRetryDelayReachingDeadline_whenRateLimited_thenFailedExpiredAtOnce() {
    // Given: a rate limit whose delay ends after the deadline
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    Instant expiresAt = expiresAt(id);
    clock.set(expiresAt.minusSeconds(5));
    RESEND.script(Answer.error(429, "rate_limit_exceeded").withHeader("retry-after", "60"));
    Loop loop = loop("worker-b");

    // When
    loop.tick();

    // Then: no futile wait; the deadline is unchanged
    assertFailedExpired(id, expiresAt);
    assertThat(loop.lifecycle("failed", "expired")).isOne();
  }

  // ==================== FENCING, POLICY AND CONTENT TESTS ====================

  @Test
  void givenFencedOutcome_whenLeaseLost_thenNotApplied() {
    // Given: while the request is in flight, its lease expires and another instance takes the row
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    AtomicBoolean first = new AtomicBoolean(true);
    Loop loop =
        loop(
            "worker-b",
            NO_BUDGET,
            new InterceptingSender(
                sender,
                email -> {
                  if (first.getAndSet(false)) {
                    clock.advance(Duration.ofSeconds(121));
                    repository.recoverExpiredLeases(clock.instant(), 10, 40);
                    repository.claim("worker-c", clock.instant(), Duration.ofSeconds(120), 1, 0, 0);
                  }
                }));

    // When
    loop.tick();

    // Then: the late outcome was dropped and counted; the new owner's lease stands
    Map<String, Object> row = fixtures.row(id);
    assertThat(row.get("state")).isEqualTo("SENDING");
    assertThat(row.get("locked_by")).isEqualTo("worker-c");
    assertThat(row.get("attempts")).isEqualTo(2);
    assertThat(row.get("provider_message_id")).isNull();
    assertThat(loop.fenced()).isOne();
    assertThat(loop.lifecycle("sent", "none")).isZero();
  }

  @Test
  void givenPolicyRefuses_whenClaimed_thenCancelledWithoutProviderCall() {
    // Given
    UUID id = enqueue(security(EmailKind.API_KEY_CREATED));
    Loop loop =
        loop(
            "worker-b",
            NO_BUDGET,
            sender,
            message -> new Decision.Refuse(CancelReason.ORGANIZATION_DEACTIVATED));

    // When
    loop.tick();

    // Then: cancelled with the policy's reason, no request, the attempt given back
    Map<String, Object> row = fixtures.row(id);
    assertThat(row.get("state")).isEqualTo("CANCELLED");
    assertThat(row.get("last_error_code")).isEqualTo("ORGANIZATION_DEACTIVATED");
    assertThat(row.get("attempts")).isEqualTo(0);
    assertThat(row.get("content_ciphertext")).isNull();
    assertThat(RESEND.requests()).isEmpty();
    assertThat(loop.lifecycle("cancelled", "organization_deactivated")).isOne();
  }

  @Test
  void givenDefaultPolicy_whenInvitationKindClaimed_thenCancelled() {
    // Given: no organization module policy in this context (fail closed, D-E13)
    UUID id =
        enqueue(
            EmailFixtures.invitation(
                organization, UUID.randomUUID(), "invitee@example.com", inSevenDays()));

    // When
    contextJob.tick();

    // Then
    Map<String, Object> row = fixtures.row(id);
    assertThat(row.get("state")).isEqualTo("CANCELLED");
    assertThat(row.get("last_error_code")).isEqualTo("INVITATION_CLOSED");
    assertThat(row.get("subject_fingerprint")).isNull();
    assertThat(row.get("content_ciphertext")).isNull();
    assertThat(RESEND.requests()).isEmpty();
  }

  @Test
  void givenTerminalTransition_whenCommitted_thenContentWiped() {
    // Given: one message the provider accepts and one it rejects
    List<UUID> sentOrRejected = enqueueSecurity(2);
    // and an invitation mail and a security mail cancelled by the business transaction
    UUID invitation = UUID.randomUUID();
    UUID invited =
        enqueue(
            EmailFixtures.invitation(
                organization, invitation, "invitee@example.com", inSevenDays()));
    QueuedEmail keyMail = security(EmailKind.API_KEY_REVOKED);
    UUID cancelledKeyMail = enqueue(keyMail);
    Integer cancelled =
        transactions.execute(status ->
            service.cancelForSubjects(
                    organization,
                    EmailSubjectType.INVITATION,
                    List.of(invitation),
                    CancelReason.TOKEN_REPLACED)
                + service.cancelForSubjects(
                    organization,
                    EmailSubjectType.API_KEY,
                    List.of(keyMail.subjectId()),
                    CancelReason.RECIPIENT_INELIGIBLE));
    RESEND.script(Answer.error(422, "validation_error"));

    // When
    contextJob.tick();

    // Then: every terminal row lost its content and token hash (R8)
    assertThat(cancelled).isEqualTo(2);
    assertThat(sentOrRejected.stream().map(fixtures::state))
        .containsExactlyInAnyOrder("SENT", "FAILED");
    assertThat(fixtures.row(invited).get("last_error_code")).isEqualTo("TOKEN_REPLACED");
    assertThat(fixtures.row(cancelledKeyMail).get("last_error_code"))
        .isEqualTo("RECIPIENT_INELIGIBLE");
    assertThat(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM email_messages
                WHERE terminal_at IS NULL OR content_ciphertext IS NOT NULL
                   OR content_nonce IS NOT NULL OR content_key_version IS NOT NULL
                   OR subject_fingerprint IS NOT NULL
                """,
                Integer.class))
        .isZero();
    assertThat(fixtures.count()).isEqualTo(4);
  }

  @Test
  void givenStatusQueryForOtherOrganization_whenRead_thenNoRows() {
    // Given
    UUID invitation = UUID.randomUUID();
    enqueue(
        EmailFixtures.invitation(organization, invitation, "invitee@example.com", inSevenDays()));
    UUID other = fixtures.organization("other organization");

    // When
    Map<UUID, DeliveryState> foreign = service.invitationDeliveryStates(other, List.of(invitation));
    Map<UUID, DeliveryState> own =
        service.invitationDeliveryStates(organization, List.of(invitation));

    // Then: scoped by the authorized organization (review M7)
    assertThat(foreign).isEmpty();
    assertThat(own).containsOnlyKeys(invitation);
    assertThat(own.get(invitation).state()).isEqualTo(EmailMessageState.PENDING);
    assertThat(own.get(invitation).updatedAt()).isEqualTo(START);
  }

  @Test
  void givenEmailLifecycle_whenLogsCaptured_thenNoAddressContentOrKey(@TempDir Path capture) {
    // Given: every application logger at DEBUG while mail is sent, retried, refused, failed,
    // cancelled, unreadable, quota-held, rate-limited, recovered after a crash and captured
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    Logger application = context.getLogger("com.hookrelay");
    Level previous = application.getLevel();
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.setContext(context);
    appender.start();
    Logger root = context.getLogger(Logger.ROOT_LOGGER_NAME);
    root.addAppender(appender);
    application.setLevel(Level.DEBUG);
    try {
      enqueueSecurity(3);
      QueuedEmail cancelled = security(EmailKind.API_KEY_REVOKED);
      enqueue(cancelled);
      transactions.executeWithoutResult(status ->
          service.cancelForSubjects(
              organization,
              EmailSubjectType.API_KEY,
              List.of(cancelled.subjectId()),
              CancelReason.RECIPIENT_INELIGIBLE));
      RESEND.script(
          Answer.error(503, "service_unavailable"), Answer.error(422, "validation_error"));
      Loop loop = loop("worker-b");

      // When
      loop.tick();
      clock.advance(Duration.ofHours(1));
      RESEND.script(Answer.error(401, "validation_error"));
      loop.tick();
      // content that cannot be decrypted
      UUID unreadable = enqueue(security(EmailKind.API_KEY_CREATED));
      jdbc.update(
          "UPDATE email_messages SET content_key_version = 'retired' WHERE id = ?", unreadable);
      loop("worker-c").tick();
      // a daily quota hold, then a rate limit
      enqueueSecurity(1);
      RESEND.script(Answer.error(429, "daily_quota_exceeded"));
      loop("worker-d").tick();
      RESEND.script(Answer.error(429, "rate_limit_exceeded").withHeader("retry-after", "1"));
      loop("worker-e").tick();
      // a crash after the provider accepted, and the recovery of its lease
      clock.advance(Duration.ofSeconds(2));
      assertThatThrownBy(loop("crashed-node", NO_BUDGET, new CrashingSender(sender))::tick)
          .isInstanceOf(SimulatedCrash.class);
      clock.advance(Duration.ofMinutes(3));
      loop("worker-f").tick();
      // the capture sender of local runs
      enqueueSecurity(1);
      loop("worker-g", NO_BUDGET, new CaptureEmailSender(capture, 10, false)).tick();
    } finally {
      application.setLevel(previous);
      root.detachAppender(appender);
    }

    // Then: neither the message, nor its key-value pairs, nor the context name the recipient, the
    // subject, the body or the API key (Section 13.2)
    assertThat(appender.list).isNotEmpty();
    List<String> forbidden =
        List.of(
            owner.address(),
            "a test notification",
            "A test notification",
            EmailTestProperties.SYNTHETIC_API_KEY);
    assertThat(appender.list)
        .allSatisfy(event -> {
          StringBuilder line = new StringBuilder(event.getFormattedMessage());
          if (event.getKeyValuePairs() != null) {
            event.getKeyValuePairs().forEach(pair -> line.append(' ').append(pair.value));
          }
          event.getMDCPropertyMap().values().forEach(value -> line.append(' ').append(value));
          if (event.getThrowableProxy() != null) {
            line.append(' ').append(event.getThrowableProxy().getMessage());
          }
          for (String value : forbidden) {
            assertThat(line.toString()).doesNotContain(value);
          }
        });
  }

  // ==================== HELPERS ====================

  private QueuedEmail security(EmailKind kind) {
    return EmailFixtures.security(kind, organization, owner);
  }

  private UUID enqueue(QueuedEmail email) {
    return transactions.execute(status -> service.enqueue(email));
  }

  private List<UUID> enqueueSecurity(int count) {
    List<UUID> ids = new ArrayList<>();
    for (int index = 0; index < count; index++) {
      ids.add(enqueue(security(EmailKind.API_KEY_CREATED)));
    }
    return ids;
  }

  private Instant expiresAt(UUID id) {
    return instant(fixtures.row(id), "expires_at");
  }

  private Instant inSevenDays() {
    return clock.instant().plus(Duration.ofDays(7));
  }

  private int organizationCount() {
    Integer count = jdbc.queryForObject("SELECT count(*) FROM organizations", Integer.class);
    return count == null ? 0 : count;
  }

  private void assertFailedExpired(UUID id, Instant expiresAt) {
    Map<String, Object> row = fixtures.row(id);
    assertThat(row.get("state")).isEqualTo("FAILED");
    assertThat(row.get("last_error_code")).isEqualTo("EXPIRED");
    assertThat(instant(row, "expires_at")).isEqualTo(expiresAt);
    assertThat(row.get("content_ciphertext")).isNull();
    assertThat(row.get("content_nonce")).isNull();
    assertThat(row.get("content_key_version")).isNull();
    assertThat(row.get("locked_by")).isNull();
    assertThat(row.get("terminal_at")).isNotNull();
  }

  /** Released unchanged: waiting again, due as before, no attempt or counted failure added. */
  private void assertReleasedUnchanged(UUID id, String code, Instant availableAt) {
    Map<String, Object> row = fixtures.row(id);
    assertThat(row.get("state")).isEqualTo("RETRY_SCHEDULED");
    assertThat(row.get("last_error_code")).isEqualTo(code);
    assertThat(row.get("attempts")).isEqualTo(0);
    assertThat(row.get("retry_step")).isEqualTo(0);
    assertThat(instant(row, "available_at")).isEqualTo(availableAt);
    assertThat(row.get("locked_by")).isNull();
    assertThat(row.get("content_ciphertext")).isNotNull();
  }

  private static Instant instant(Map<String, Object> row, String column) {
    return ((Timestamp) row.get(column)).toInstant();
  }

  private static NotificationEmailProperties disabledProperties() {
    return new NotificationEmailProperties(
        false, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
  }

  /** A sender to the fake with {@code apiKey}, trusting the test certificates. */
  private static ResendEmailSender sender(String apiKey) {
    return new ResendEmailSender(
        new ResendClient(
            new ResendProperties(RESEND.baseUrl(), apiKey, null, null, null, null, null),
            "HookRelay/test",
            TestCertificates.clientSslContext()));
  }

  /** A JDBC template on the context's data source that runs {@code hook} after every statement. */
  private NamedParameterJdbcTemplate hookedJdbc(Runnable hook) {
    return new NamedParameterJdbcTemplate(dataSource) {
      @Override
      public int update(String sql, SqlParameterSource parameters) {
        int changed = super.update(sql, parameters);
        hook.run();
        return changed;
      }

      @Override
      public <T> List<T> query(String sql, SqlParameterSource parameters, RowMapper<T> rows) {
        List<T> result = super.query(sql, parameters, rows);
        hook.run();
        return result;
      }
    };
  }

  /** Whether a session waits for a row lock of email_messages. */
  private boolean waitsForARowLock() {
    Integer waiting =
        jdbc.queryForObject(
            "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'"
                + " AND query LIKE '%email_messages%'",
            Integer.class);
    return waiting != null && waiting > 0;
  }

  /** Runs the owner's erasure (offboarding transaction 2) while the provider request is made. */
  private EmailSender erasingDuringTheRequest(EmailSender delegate) {
    return new EmailSender() {
      @Override
      public String provider() {
        return delegate.provider();
      }

      @Override
      public SendOutcome send(OutgoingEmail email) {
        transactions.executeWithoutResult(
            status -> service.eraseForDeletedUser(owner.id(), owner.address()));
        return delegate.send(email);
      }
    };
  }

  private Loop loop(String instanceId) {
    return loop(instanceId, NO_BUDGET);
  }

  private Loop loop(String instanceId, Budget budget) {
    return loop(instanceId, budget, sender);
  }

  private Loop loop(String instanceId, Budget budget, EmailSender through) {
    return loop(instanceId, budget, through, EmailSendPolicy.securityKindsOnly());
  }

  /**
   * A dispatch loop of its own (fresh holds and meters) on the context's repository, cipher and
   * clock: three rows per claim, unpaced, seeded jitter.
   */
  private Loop loop(String instanceId, Budget budget, EmailSender through, EmailSendPolicy policy) {
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    NotificationEmailProperties settings =
        EmailTestProperties.enabled(
            RESEND.baseUrl(), EmailTestProperties.worker(instanceId, 3), budget);
    EmailDispatchJob job =
        new EmailDispatchJob(
            repository,
            through,
            cipher,
            policy,
            settings,
            new EmailMeters(meters),
            meters,
            clock,
            new SplittableRandom(SEED),
            duration -> {},
            System::nanoTime);
    return new Loop(job, meters);
  }

  /** Ticks until a tick claims nothing (bounded), and returns the messages sent. */
  private static int drain(Loop loop) {
    int sent = 0;
    for (int tick = 0; tick < 100; tick++) {
      TickResult result = loop.tick();
      sent += result.sent();
      if (result.claimed() == 0) {
        return sent;
      }
    }
    throw new IllegalStateException("The queue did not drain within 100 ticks");
  }

  private static double lifecycle(MeterRegistry registry, String outcome, String reason) {
    return registry
        .find(HookRelayMeters.EMAIL_MESSAGES)
        .tags(HookRelayMeters.OUTCOME, outcome, HookRelayMeters.REASON, reason)
        .counters()
        .stream()
        .mapToDouble(Counter::count)
        .sum();
  }

  /** A loop and its own meters. */
  private record Loop(EmailDispatchJob job, SimpleMeterRegistry meters) {

    TickResult tick() {
      return job.tick();
    }

    double lifecycle(String outcome, String reason) {
      return EmailOutboxIntegrationTest.lifecycle(meters, outcome, reason);
    }

    double providerRequests(String outcome) {
      return meters
          .get(HookRelayMeters.EMAIL_PROVIDER_REQUESTS)
          .tag(HookRelayMeters.OUTCOME, outcome)
          .counter()
          .count();
    }

    double hold(String reason) {
      return meters
          .get(HookRelayMeters.EMAIL_HOLD)
          .tag(HookRelayMeters.REASON, reason)
          .gauge()
          .value();
    }

    double gauge(String name) {
      return meters.get(name).gauge().value();
    }

    double fenced() {
      return meters.get(HookRelayMeters.EMAIL_FENCED).counter().count();
    }

    double loopFailures() {
      return meters
          .get(HookRelayMeters.SCHEDULER_LOOP_FAILURES)
          .tag(HookRelayMeters.LOOP, HookRelayMeters.LOOP_EMAIL)
          .counter()
          .count();
    }
  }

  /**
   * Sends through {@code delegate} after {@code beforeSend}, which plays what happens meanwhile.
   */
  private record InterceptingSender(EmailSender delegate, Consumer<OutgoingEmail> beforeSend)
      implements EmailSender {

    @Override
    public String provider() {
      return delegate.provider();
    }

    @Override
    public SendOutcome send(OutgoingEmail email) {
      beforeSend.accept(email);
      return delegate.send(email);
    }
  }

  /** Sends through {@code delegate}, then fails: an instance that crashed before recording. */
  private record CrashingSender(EmailSender delegate) implements EmailSender {

    @Override
    public String provider() {
      return delegate.provider();
    }

    @Override
    public SendOutcome send(OutgoingEmail email) {
      delegate.send(email);
      throw new SimulatedCrash();
    }
  }

  /**
   * An {@link Error}, not a {@code RuntimeException}: the loop retries a message whose processing
   * throws a runtime exception (review L5), while a crash ends the tick as a dead process would.
   */
  private static final class SimulatedCrash extends Error {

    private static final long serialVersionUID = 1L;

    SimulatedCrash() {
      super("Simulated crash after the provider accepted");
    }
  }

  /**
   * Imported by this class only (deliberately not a {@code @TestConfiguration}, as {@code
   * DeliveryExecutionIsolationIntegrationTest} explains): the movable clock every email bean uses,
   * and a Resend sender that trusts the test certificates of the fake.
   */
  static class EmailOutboxConfiguration {

    @Bean
    MutableClock emailClock() {
      return new MutableClock(START);
    }

    /** Primary over the production sender, which trusts only the JVM's default trust store. */
    @Bean
    @Primary
    ResendEmailSender fakeTrustingEmailSender(NotificationEmailProperties properties) {
      return new ResendEmailSender(
          new ResendClient(
              properties.resend(), "HookRelay/test", TestCertificates.clientSslContext()));
    }
  }
}
