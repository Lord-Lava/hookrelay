package com.hookrelay.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.notification.application.EmailDispatchJob;
import com.hookrelay.notification.application.EmailDispatchJob.TickResult;
import com.hookrelay.notification.application.EmailMeters;
import com.hookrelay.notification.application.EmailNotificationService;
import com.hookrelay.notification.application.EmailNotificationService.QueuedEmail;
import com.hookrelay.notification.application.EmailSendPolicy;
import com.hookrelay.notification.application.EmailSender;
import com.hookrelay.notification.application.EmailTestProperties;
import com.hookrelay.notification.application.NotificationEmailProperties;
import com.hookrelay.notification.application.NotificationEmailProperties.Budget;
import com.hookrelay.notification.application.OutgoingEmail;
import com.hookrelay.notification.application.SendOutcome;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.notification.infrastructure.resend.ResendClient;
import com.hookrelay.notification.infrastructure.resend.ResendEmailSender;
import com.hookrelay.notification.infrastructure.resend.ResendProperties;
import com.hookrelay.notification.repository.EmailMessageRepository;
import com.hookrelay.notification.repository.EmailMessageRepository.Fence;
import com.hookrelay.retention.RetentionStore;
import com.hookrelay.retention.RetentionStore.BatchResult;
import com.hookrelay.security.EmailContentCipher;
import com.hookrelay.security.EmailContentCipher.EncryptedContent;
import com.hookrelay.security.SigningProperties;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.containers.ContainerPause;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.email.EmailFixtures;
import com.hookrelay.testsupport.email.EmailFixtures.Recipient;
import com.hookrelay.testsupport.email.FakeResendServer;
import com.hookrelay.testsupport.email.FakeResendServer.Answer;
import com.hookrelay.testsupport.email.FakeResendServer.RecordedRequest;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.MutableClock;
import com.hookrelay.testsupport.tls.TestCertificates;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Failure injection of the email outbox ({@code docs/EMAIL_PLAN.md} E6, Section 7.4, requirements
 * R3 to R5): an outcome write lost after the provider accepted, a worker that crashes between the
 * provider's answer and the outcome write, the database frozen with {@code docker pause} ({@link
 * ContainerPause}) right after the provider accepted (a smoke test), an outage before the claim, a
 * revoked provider key, retention running beside the enqueueing, a rotated master key, and
 * instances configured differently. In each, the retry carries the same idempotency key and the
 * same bytes, the provider delivers one email, and no non-terminal row is lost.
 *
 * <p>Loops are built per test on the context's repository, cipher (or a test cipher) and {@link
 * MutableClock}, with fresh holds and meters. pgjdbc's socket timeout is 3 s here, so a statement
 * on a frozen database fails within seconds. The fake provider is {@link FakeResendServer}; nothing
 * reaches the real one.
 */
@Tag(Tags.FAILURE_INJECTION)
@Import(EmailFailureInjectionIntegrationTest.FailureConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class EmailFailureInjectionIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final Instant START = Instant.parse("2026-12-14T10:00:00Z");
  private static final Duration PAST_LEASE = Duration.ofSeconds(121);
  private static final long SEED = 20261212L;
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
    registry.add(prefix + "worker.instance-id", () -> "context-worker");
    registry.add(prefix + "worker.scheduling-enabled", () -> "false");
    registry.add(prefix + "worker.min-send-interval", () -> "0s");
    registry.add(prefix + "budget.daily-limit", () -> "0");
    registry.add(prefix + "budget.monthly-limit", () -> "0");
    registry.add("DB_SOCKET_TIMEOUT_SECONDS", () -> "3");
  }

  @Autowired private EmailNotificationService service;
  @Autowired private EmailMessageRepository repository;
  @Autowired private EmailDispatchJob contextJob;
  @Autowired private EmailContentCipher contextCipher;
  @Autowired private EmailSender sender;
  @Autowired private MutableClock clock;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private NamedParameterJdbcTemplate namedJdbc;
  @Autowired private TransactionTemplate transactions;
  @Autowired private PlatformTransactionManager transactionManager;

  private EmailFixtures fixtures;
  private UUID organization;
  private Recipient owner;

  @BeforeEach
  void setUp() {
    clock.set(START);
    RESEND.reset();
    fixtures = new EmailFixtures(jdbc);
    fixtures.truncate();
    organization = fixtures.organization("failure injection");
    owner = fixtures.member(organization, "owner");
  }

  @AfterAll
  static void stopFake() {
    RESEND.close();
  }

  // ==================== DATABASE AND PROCESS FAILURES ====================

  /**
   * The outcome write is lost after the provider accepted, deterministically: the repository's
   * {@code markSent} fails once as a dropped database connection would, before its statement runs.
   * The message is retried with the same idempotency key and the same bytes, the provider answers
   * with the first send's ID, and one email is delivered (Section 7.4, R5).
   */
  @Test
  void givenOutcomeWriteLostAfterProviderAccepted_whenRetried_thenSameKeySameBytesAndOneEmail() {
    // Given: a repository whose first outcome write is lost
    UUID id = enqueue(security());
    AtomicInteger writes = new AtomicInteger();
    EmailMessageRepository losing =
        new EmailMessageRepository(namedJdbc, transactions) {
          @Override
          public boolean markSent(
              Fence fence, String provider, String providerMessageId, Instant now) {
            if (writes.getAndIncrement() == 0) {
              throw new DataAccessResourceFailureException("Simulated lost outcome write");
            }
            return super.markSent(fence, provider, providerMessageId, now);
          }
        };
    Loop loop = loop("losing-node", sender, contextCipher, EmailFixtures.FROM, losing);

    // When: the first tick loses the outcome; the retry runs once its backoff has passed
    loop.tick();
    String stateAfterLoss = fixtures.state(id);
    String firstProviderId = RESEND.mailbox().getFirst().id();
    clock.advance(Duration.ofHours(1));
    TickResult retried = loop.tick();

    // Then: two requests with the same key and the same bytes, one email, sent with the first ID
    assertThat(stateAfterLoss).isEqualTo("RETRY_SCHEDULED");
    assertThat(retried.sent()).isOne();
    assertThat(writes).hasValue(2);
    assertSameRequestTwice(id);
    assertThat(RESEND.mailbox()).hasSize(1);
    Map<String, Object> row = fixtures.row(id);
    assertThat(row.get("state")).isEqualTo("SENT");
    assertThat(row.get("provider_message_id")).isEqualTo(firstProviderId);
  }

  @Test
  void
      givenWorkerCrashAfterSendBeforeStatusWrite_whenAnotherInstanceRecovers_thenSameKeyAndOneEmail() {
    // Given: a worker that crashed after the provider accepted, before the outcome write
    UUID id = enqueue(security());
    assertThatThrownBy(loop("crashed-node", new CrashingSender(sender))::tick)
        .isInstanceOf(SimulatedCrash.class);
    String firstProviderId = RESEND.mailbox().getFirst().id();

    // When: the lease expires and another instance ticks
    clock.advance(PAST_LEASE);
    TickResult recovered = loop("recovering-node", sender).tick();

    // Then: recovered and sent again with the same key and bytes; one email, the first ID
    assertThat(recovered.recovered()).isOne();
    assertThat(recovered.sent()).isOne();
    assertSameRequestTwice(id);
    assertThat(RESEND.mailbox()).hasSize(1);
    Map<String, Object> row = fixtures.row(id);
    assertThat(row.get("state")).isEqualTo("SENT");
    assertThat(row.get("provider_message_id")).isEqualTo(firstProviderId);
  }

  /**
   * Smoke test only: the database freezes between the provider's answer and the outcome write. Its
   * outcome is not deterministic: the write's bytes may already sit in the server's socket buffer,
   * so when the database resumes it can still apply that write (the row is {@code SENT}), or the
   * write is lost with the connection (the row stays leased and the recovery resends it). The
   * deterministic proofs of the lost outcome are {@link
   * #givenOutcomeWriteLostAfterProviderAccepted_whenRetried_thenSameKeySameBytesAndOneEmail} and
   * {@link
   * #givenWorkerCrashAfterSendBeforeStatusWrite_whenAnotherInstanceRecovers_thenSameKeyAndOneEmail};
   * this one shows a real frozen database ends the same way: exactly one email, and every request
   * with the same idempotency key and the same bytes.
   */
  @Test
  void
      givenDatabasePausedAfterProviderAccepted_whenOutcomeWriteHangs_thenOneEmailAndAnyRetryWithSameKey() {
    // Given: a sender that freezes the database as soon as the provider accepted
    UUID id = enqueue(security());
    AtomicReference<ContainerPause> pause = new AtomicReference<>();
    EmailSender freezing =
        new EmailSender() {
          @Override
          public String provider() {
            return sender.provider();
          }

          @Override
          public SendOutcome send(OutgoingEmail email) {
            SendOutcome outcome = sender.send(email);
            pause.set(ContainerPause.pause(SharedContainers.postgres()));
            return outcome;
          }
        };

    // When: the outcome write cannot complete while the database is frozen (3 s socket timeout),
    // then the database resumes and, after the lease, another instance ticks
    try {
      catchThrowable(loop("frozen-node", freezing)::tick);
    } finally {
      if (pause.get() != null) {
        pause.get().close();
      }
    }
    assertThat(pause.get()).isNotNull();
    String firstProviderId = RESEND.mailbox().getFirst().id();
    String stateAfterOutage = fixtures.state(id);
    clock.advance(PAST_LEASE);
    TickResult recovered = contextJob.tick();

    // Then: sent with the provider's first ID; one email; any retry identical to the first request
    assertThat(stateAfterOutage).isIn("SENT", "SENDING");
    Map<String, Object> row = fixtures.row(id);
    assertThat(row.get("state")).isEqualTo("SENT");
    assertThat(row.get("provider_message_id")).isEqualTo(firstProviderId);
    List<RecordedRequest> requests = RESEND.requestsWithKey(id.toString());
    assertThat(requests).hasSize("SENDING".equals(stateAfterOutage) ? 2 : 1);
    assertThat(recovered.recovered()).isEqualTo("SENDING".equals(stateAfterOutage) ? 1 : 0);
    assertThat(requests)
        .allSatisfy(request -> assertThat(request.body()).isEqualTo(requests.getFirst().body()));
    assertThat(RESEND.mailbox()).hasSize(1);
  }

  @Test
  void givenCrashAfterSendThenExpiryPassed_whenRecovered_thenFailedExpiredAndNoResend() {
    // Given: a worker that crashed after the provider accepted
    UUID id = enqueue(security());
    assertThatThrownBy(loop("crashed-node", new CrashingSender(sender))::tick)
        .isInstanceOf(SimulatedCrash.class);

    // When: the message's fixed deadline (23 hours) passes before anyone recovers it
    clock.advance(Duration.ofHours(24));
    contextJob.tick();

    // Then: failed as expired, never sent again, its content wiped
    Map<String, Object> row = fixtures.row(id);
    assertThat(row.get("state")).isEqualTo("FAILED");
    assertThat(row.get("last_error_code")).isEqualTo("EXPIRED");
    assertThat(row.get("content_ciphertext")).isNull();
    assertThat(RESEND.requestsWithKey(id.toString())).hasSize(1);
  }

  @Test
  void givenDatabaseDownBeforeClaim_whenTick_thenLoopFailureCountedAndNoSend() {
    // Given
    UUID id = enqueue(security());
    Loop loop = loop("outage-node", sender);

    // When: the database does not answer for the whole tick
    Throwable failure;
    try (ContainerPause _ = ContainerPause.pause(SharedContainers.postgres())) {
      failure = catchThrowable(loop::tick);
    }

    // Then: the tick failed and was counted, nothing was sent; the next tick sends
    assertThat(failure).isNotNull();
    assertThat(loop.loopFailures()).isOne();
    assertThat(RESEND.requests()).isEmpty();
    assertThat(fixtures.state(id)).isEqualTo("PENDING");
    assertThat(loop.tick().sent()).isOne();
    assertThat(RESEND.mailbox()).hasSize(1);
  }

  // ==================== PROVIDER KEY ====================

  @Test
  void givenKeyRevokedMidQueue_whenAuthFailure_thenAllReleasedLoopPausedAndResumedAfterKeyFixed() {
    // Given: three queued messages; the provider refuses the key once (then it is fixed)
    List<UUID> ids = List.of(enqueue(security()), enqueue(security()), enqueue(security()));
    RESEND.script(Answer.error(401, "invalid_api_key"));
    Loop loop = loop("auth-node", sender);

    // When
    TickResult refused = loop.tick();
    TickResult paused = loop.tick();
    clock.advance(Duration.ofMinutes(5).plusSeconds(1));
    loop.tick();

    // Then: one request, everything released unchanged, the instance paused, then all sent
    assertThat(refused.sent()).isZero();
    assertThat(paused.held()).isTrue();
    assertThat(RESEND.requests()).hasSize(4);
    assertThat(ids).allSatisfy(id -> assertThat(fixtures.state(id)).isEqualTo("SENT"));
    assertThat(RESEND.mailbox()).hasSize(3);
  }

  // ==================== RETENTION ====================

  @Test
  void givenConcurrentEnqueueAndRetention_whenRun_thenNoNonTerminalRowDeleted() throws Exception {
    // Given: 40 terminal rows older than the retention age
    fixtures.sentRows(40, organization, owner, Instant.now().minus(Duration.ofDays(40)));
    RetentionStore retention = new RetentionStore(jdbc, transactionManager);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    List<UUID> fresh = new ArrayList<>();
    try {
      // When: 40 enqueues and the purge run side by side
      Future<List<UUID>> enqueued =
          executor.submit(() -> {
            List<UUID> ids = new ArrayList<>();
            for (int index = 0; index < 40; index++) {
              ids.add(enqueue(security()));
            }
            return ids;
          });
      Future<Integer> purged =
          executor.submit(() -> {
            int total = 0;
            for (int round = 0; round < 20; round++) {
              total += deleted(retention.purgeEmailMessages(Duration.ofDays(30), 5));
            }
            return total;
          });
      fresh.addAll(enqueued.get(60, TimeUnit.SECONDS));
      purged.get(60, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
      executor.awaitTermination(10, TimeUnit.SECONDS);
    }
    while (deleted(retention.purgeEmailMessages(Duration.ofDays(30), 50)) > 0) {
      // drain what the concurrent rounds left
    }

    // Then: only the old terminal rows are gone; every new row is still waiting
    assertThat(fixtures.count("SENT")).isZero();
    assertThat(fresh).allSatisfy(id -> assertThat(fixtures.state(id)).isEqualTo("PENDING"));
    assertThat(fixtures.count()).isEqualTo(40);
  }

  // ==================== MASTER KEY ROTATION ====================

  @Test
  void givenRestartWithRetiredKeyStillConfigured_whenSending_thenOldCiphertextsDecrypt() {
    // Given: a message encrypted under a key that a restart retired
    String retired = randomKey();
    UUID id = enqueue(security());
    reencrypt(id, cipher(retired, "e6old", Map.of()));

    // When: the instance runs with a new current key and the old one as a decryption key
    TickResult result =
        loop("rotated-node", sender, cipher(randomKey(), "e6new", Map.of("e6old", retired))).tick();

    // Then
    assertThat(result.sent()).isOne();
    assertThat(fixtures.state(id)).isEqualTo("SENT");
  }

  @Test
  void givenRetiredKeyRemoved_whenSending_thenFailedContentUnavailableAndNothingLogged(
      CapturedOutput output) {
    // Given: a message encrypted under a key the instance no longer has
    UUID id = enqueue(security());
    reencrypt(id, cipher(randomKey(), "e6gone", Map.of()));

    // When
    loop("forgetful-node", sender, cipher(randomKey(), "e6new", Map.of())).tick();

    // Then: failed without a provider request, content wiped, no address or subject in the log
    Map<String, Object> row = fixtures.row(id);
    assertThat(row.get("state")).isEqualTo("FAILED");
    assertThat(row.get("last_error_code")).isEqualTo("CONTENT_UNAVAILABLE");
    assertThat(row.get("content_ciphertext")).isNull();
    assertThat(RESEND.requests()).isEmpty();
    assertThat(output.getAll())
        .doesNotContain(owner.address())
        .doesNotContain("a test notification");
  }

  // ==================== FROZEN ENVELOPE (R5) ====================

  @Test
  void givenTwoInstancesWithDifferentFromConfig_whenRetried_thenBodyIdenticalToFirstAttempt() {
    // Given: the first attempt fails on one instance
    UUID id = enqueue(security());
    RESEND.script(Answer.error(500, "internal_server_error"));
    loop("instance-a", sender, contextCipher, "alerts@notify.example.com").tick();

    // When: an instance with another sender and name retries
    clock.advance(Duration.ofMinutes(2));
    loop("instance-b", sender, contextCipher, "other@notify.example.com").tick();

    // Then: the retry is byte for byte the first attempt, with the same key
    List<RecordedRequest> requests = RESEND.requestsWithKey(id.toString());
    assertThat(requests).hasSize(2);
    assertThat(requests.get(1).body()).isEqualTo(requests.get(0).body());
    assertThat(requests.get(1).bodyText()).contains(EmailFixtures.FROM).doesNotContain("other@");
    assertThat(fixtures.state(id)).isEqualTo("SENT");
  }

  // ==================== HELPERS ====================

  private static int deleted(BatchResult result) {
    return result.deleted().values().stream().mapToInt(Integer::intValue).sum();
  }

  private QueuedEmail security() {
    return EmailFixtures.security(EmailKind.API_KEY_CREATED, organization, owner);
  }

  private UUID enqueue(QueuedEmail email) {
    return transactions.execute(status -> service.enqueue(email));
  }

  /** Replaces the row's content with the same plaintext under {@code target}'s current key. */
  private void reencrypt(UUID id, EmailContentCipher target) {
    Map<String, Object> row = fixtures.row(id);
    byte[] plaintext =
        contextCipher.decrypt(
            id,
            new EncryptedContent(
                (byte[]) row.get("content_ciphertext"),
                (byte[]) row.get("content_nonce"),
                (String) row.get("content_key_version")));
    EncryptedContent content = target.encrypt(id, plaintext);
    jdbc.update(
        "UPDATE email_messages SET content_ciphertext = ?, content_nonce = ?, content_key_version = ?"
            + " WHERE id = ?",
        content.ciphertext(),
        content.nonce(),
        content.keyVersion(),
        id);
  }

  /** A synthetic master key (32 random bytes, base64); it protects nothing. */
  private static String randomKey() {
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    return Base64.getEncoder().encodeToString(key);
  }

  private static EmailContentCipher cipher(
      String key, String version, Map<String, String> retired) {
    return new EmailContentCipher(new SigningProperties(key, version, retired));
  }

  /**
   * Both requests of {@code id}: the same idempotency key, the same provider-relevant headers (the
   * authorization header is left out so no assertion message can quote it) and the same bytes.
   */
  private static void assertSameRequestTwice(UUID id) {
    List<RecordedRequest> requests = RESEND.requestsWithKey(id.toString());
    assertThat(requests).hasSize(2);
    assertThat(requests.get(1).body()).isEqualTo(requests.get(0).body());
    for (String header : List.of("idempotency-key", "content-type", "accept", "user-agent")) {
      assertThat(requests.get(1).header(header)).isEqualTo(requests.get(0).header(header));
    }
  }

  private Loop loop(String instanceId, EmailSender through) {
    return loop(instanceId, through, contextCipher);
  }

  private Loop loop(String instanceId, EmailSender through, EmailContentCipher cipher) {
    return loop(instanceId, through, cipher, EmailFixtures.FROM);
  }

  private Loop loop(
      String instanceId, EmailSender through, EmailContentCipher cipher, String fromAddress) {
    return loop(instanceId, through, cipher, fromAddress, repository);
  }

  /** A loop of its own (fresh holds and meters), three rows per claim, unpaced, seeded jitter. */
  private Loop loop(
      String instanceId,
      EmailSender through,
      EmailContentCipher cipher,
      String fromAddress,
      EmailMessageRepository store) {
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    NotificationEmailProperties settings =
        new NotificationEmailProperties(
            true,
            null,
            fromAddress,
            "Instance " + instanceId,
            null,
            null,
            "test",
            EmailTestProperties.worker(instanceId, 3),
            null,
            null,
            new Budget(0, 0),
            null,
            null,
            null,
            new ResendProperties(
                RESEND.baseUrl(),
                EmailTestProperties.SYNTHETIC_API_KEY,
                null,
                null,
                null,
                null,
                null));
    EmailDispatchJob job =
        new EmailDispatchJob(
            store,
            through,
            cipher,
            EmailSendPolicy.securityKindsOnly(),
            settings,
            new EmailMeters(meters),
            meters,
            clock,
            new SplittableRandom(SEED),
            duration -> {},
            System::nanoTime);
    return new Loop(job, meters);
  }

  private record Loop(EmailDispatchJob job, SimpleMeterRegistry meters) {

    TickResult tick() {
      return job.tick();
    }

    double loopFailures() {
      return meters
          .get(HookRelayMeters.SCHEDULER_LOOP_FAILURES)
          .tag(HookRelayMeters.LOOP, HookRelayMeters.LOOP_EMAIL)
          .counter()
          .count();
    }
  }

  /** Throws after the provider accepted, as a process that dies before the outcome write. */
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

  /** An {@link Error}, so the loop's per-message handling of runtime failures cannot absorb it. */
  private static final class SimulatedCrash extends Error {

    private static final long serialVersionUID = 1L;

    SimulatedCrash() {
      super("Simulated crash after the provider accepted");
    }
  }

  /** The movable clock every email bean uses, and a sender that trusts the fake's certificate. */
  static class FailureConfiguration {

    @Bean
    MutableClock emailClock() {
      return new MutableClock(START);
    }

    @Bean
    @Primary
    ResendEmailSender fakeTrustingEmailSender(NotificationEmailProperties properties) {
      return new ResendEmailSender(
          new ResendClient(
              properties.resend(), "HookRelay/test", TestCertificates.clientSslContext()));
    }
  }
}
