package com.hookrelay.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.notification.application.EmailDispatchJob.TickResult;
import com.hookrelay.notification.application.EmailSendPolicy.Decision;
import com.hookrelay.notification.application.NotificationEmailProperties.Budget;
import com.hookrelay.notification.application.SendOutcome.Accepted;
import com.hookrelay.notification.application.SendOutcome.ProviderAuthFailure;
import com.hookrelay.notification.application.SendOutcome.QuotaExhausted;
import com.hookrelay.notification.application.SendOutcome.QuotaWindow;
import com.hookrelay.notification.application.SendOutcome.RateLimited;
import com.hookrelay.notification.application.SendOutcome.Retryable;
import com.hookrelay.notification.domain.EmailEnvelope;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.notification.domain.EmailMessageState;
import com.hookrelay.notification.domain.FailureReason;
import com.hookrelay.notification.repository.EmailMessageRepository;
import com.hookrelay.notification.repository.EmailMessageRepository.BudgetUse;
import com.hookrelay.notification.repository.EmailMessageRepository.Claim;
import com.hookrelay.notification.repository.EmailMessageRepository.ClaimedEmail;
import com.hookrelay.notification.repository.EmailMessageRepository.QueueSample;
import com.hookrelay.security.EmailContentCipher;
import com.hookrelay.security.SigningProperties;
import com.hookrelay.testsupport.time.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Pure unit tests of {@link EmailDispatchJob} ({@code docs/EMAIL_PLAN.md} Sections 7.2 and 7.5):
 * the repository and the provider are mocks, time is a {@link MutableClock} and the jitter draws
 * zero. The SQL itself is proven by {@code EmailOutboxIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class EmailDispatchJobTest {

  private static final Instant START = Instant.parse("2026-12-14T10:00:00Z");
  private static final String OWNER = "worker-a";
  private static final UUID ORGANIZATION = UUID.fromString("0b5a6a0e-0000-4000-8000-000000000001");
  private static final String SYNTHETIC_MASTER_KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=";

  @Mock private EmailMessageRepository repository;
  @Mock private EmailSender sender;

  private final MutableClock clock = new MutableClock(START);
  private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
  private final List<Duration> pauses = new ArrayList<>();
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final EmailContentCipher cipher =
      new EmailContentCipher(new SigningProperties(SYNTHETIC_MASTER_KEY, "v1", Map.of()));

  @BeforeEach
  void setUp() {
    lenient().when(sender.provider()).thenReturn("resend");
    lenient()
        .when(repository.recoverExpiredLeases(any(), anyInt(), anyInt()))
        .thenReturn(List.of());
    lenient().when(repository.expireOverdue(any(), anyInt())).thenReturn(List.of());
    lenient().when(repository.queueSample(any())).thenReturn(new QueueSample(0, 0, 0, null));
    lenient().when(repository.budgetUse(any())).thenReturn(new BudgetUse(0, 0, 0));
    lenient()
        .when(repository.releaseUnchanged(any(), anyString(), any()))
        .thenReturn(Optional.of(EmailMessageState.RETRY_SCHEDULED));
    lenient()
        .when(repository.scheduleRetry(any(), any(), anyBoolean(), anyString(), any()))
        .thenReturn(Optional.of(EmailMessageState.RETRY_SCHEDULED));
    lenient()
        .when(repository.scheduleRetryWithoutRequest(any(), any(), anyString(), any()))
        .thenReturn(Optional.of(EmailMessageState.RETRY_SCHEDULED));
    lenient()
        .when(repository.scheduleRetryOutcomeUnknown(any(), any(), anyString(), any()))
        .thenReturn(Optional.of(EmailMessageState.RETRY_SCHEDULED));
    lenient()
        .when(repository.releaseUnchangedAfterAnswer(any(), anyString(), any()))
        .thenReturn(Optional.of(EmailMessageState.RETRY_SCHEDULED));
    lenient().when(repository.markSent(any(), anyString(), any(), any())).thenReturn(true);
  }

  @AfterEach
  void clearTransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  // ==================== SEND TESTS ====================

  @Test
  void givenClaimedMessage_whenAccepted_thenMarkedSentOutsideATransactionAndCounted() {
    // Given
    ClaimedEmail message = claimed(START.plus(Duration.ofMinutes(2)));
    claims(message);
    when(sender.send(any()))
        .thenAnswer(invocation -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          return new Accepted("resend-id-1");
        });

    // When
    TickResult result = job(EmailTestProperties.enabled("https://api.resend.com", OWNER)).tick();

    // Then
    assertThat(result.sent()).isEqualTo(1);
    verify(repository).markSent(message.fence(OWNER), "resend", "resend-id-1", START);
    assertThat(counter(HookRelayMeters.EMAIL_PROVIDER_REQUESTS, "outcome", "accepted"))
        .isEqualTo(1.0);
    assertThat(
            registry
                .get(HookRelayMeters.EMAIL_MESSAGES)
                .tags("kind", "api_key_created", "outcome", "sent", "reason", "none")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void givenShortLease_whenTicked_thenReleasedUnchangedWithoutARequest() {
    // Given: 19 s of lease left, below the 15 s total deadline plus 5 s
    ClaimedEmail message = claimed(START.plusSeconds(19));
    claims(message);

    // When
    job(EmailTestProperties.enabled("https://api.resend.com", OWNER)).tick();

    // Then: no request was made, so the attempt is restored (releaseUnchanged)
    verify(repository).releaseUnchanged(message.fence(OWNER), EmailDispatchJob.LEASE_BUDGET, START);
    verify(sender, never()).send(any());
  }

  @Test
  void givenLeaseCoversTheSendButNotThePacing_whenTicked_thenReleasedBeforeThePolicyCheck() {
    // Given: 20.5 s of lease left; the send needs 15 s plus 5 s, the pacing up to 1 s more
    ClaimedEmail message = claimed(START.plusMillis(20_500));
    claims(message);
    NotificationEmailProperties.Worker worker =
        new NotificationEmailProperties.Worker(
            OWNER, null, 2, null, null, null, Duration.ofSeconds(1), false);
    AtomicInteger decisions = new AtomicInteger();

    // When
    job(
            EmailTestProperties.enabled("https://api.resend.com", worker, new Budget(0, 0)),
            context -> {
              decisions.incrementAndGet();
              return Decision.ALLOW;
            })
        .tick();

    // Then: released unchanged before the policy check, without a request
    assertThat(decisions).hasValue(0);
    verify(repository).releaseUnchanged(message.fence(OWNER), EmailDispatchJob.LEASE_BUDGET, START);
    verify(sender, never()).send(any());
  }

  @Test
  void givenSlowPolicyCheckUsesUpTheLease_whenTicked_thenReleasedRightBeforeTheRequest() {
    // Given: 21 s of lease left at the claim; the policy check takes 2 s, leaving 19 s
    ClaimedEmail message = claimed(START.plusSeconds(21));
    claims(message);
    EmailDispatchJob job =
        job(
            EmailTestProperties.enabled("https://api.resend.com", OWNER),
            context -> {
              clock.advance(Duration.ofSeconds(2));
              return Decision.ALLOW;
            });

    // When
    job.tick();

    // Then: the lease is checked again right before the request, which is not made
    verify(sender, never()).send(any());
    verify(repository)
        .releaseUnchanged(
            message.fence(OWNER), EmailDispatchJob.LEASE_BUDGET, START.plusSeconds(2));
  }

  @Test
  void givenCountedFailure_whenRetried_thenDueAfterTheJitteredStepAndCounted() {
    // Given: the second counted failure (step 60 s, the jitter draws its lower end, 30 s)
    ClaimedEmail message = claimed(START.plus(Duration.ofMinutes(2)), 3, 1);
    claims(message);
    when(sender.send(any())).thenReturn(new Retryable(EmailErrorCodes.HTTP_5XX));

    // When
    job(EmailTestProperties.enabled("https://api.resend.com", OWNER)).tick();

    // Then
    verify(repository)
        .scheduleRetry(
            message.fence(OWNER), START.plusSeconds(30), true, EmailErrorCodes.HTTP_5XX, START);
    assertThat(counter(HookRelayMeters.EMAIL_PROVIDER_REQUESTS, "outcome", "server_error"))
        .isEqualTo(1.0);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        EmailErrorCodes.TIMEOUT,
        EmailErrorCodes.TOTAL_DEADLINE_EXCEEDED,
        EmailErrorCodes.CONNECTION_LOST
      })
  void givenAnAnswerlessFailureAfterTheRequest_whenRetried_thenTheOutcomeIsMarkedUnknown(
      String code) {
    // Given: the provider may have accepted the request (core re-review N1)
    ClaimedEmail message = claimed(START.plus(Duration.ofMinutes(2)));
    claims(message);
    when(sender.send(any())).thenReturn(new Retryable(code));

    // When
    job(EmailTestProperties.enabled("https://api.resend.com", OWNER)).tick();

    // Then
    verify(repository)
        .scheduleRetryOutcomeUnknown(message.fence(OWNER), START.plusSeconds(15), code, START);
    verify(repository, never()).scheduleRetry(any(), any(), anyBoolean(), anyString(), any());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        EmailErrorCodes.HTTP_5XX,
        EmailErrorCodes.HTTP_408,
        EmailErrorCodes.CONNECTION_FAILED,
        EmailErrorCodes.CONNECT_TIMEOUT,
        EmailErrorCodes.TLS_FAILURE
      })
  void givenADefinitiveFailure_whenRetried_thenTheOutcomeIsKnownNotSent(String code) {
    // Given: an answer, or a failure before the request was written
    ClaimedEmail message = claimed(START.plus(Duration.ofMinutes(2)));
    claims(message);
    when(sender.send(any())).thenReturn(new Retryable(code));

    // When
    job(EmailTestProperties.enabled("https://api.resend.com", OWNER)).tick();

    // Then: an ordinary retry, which clears the flag
    verify(repository)
        .scheduleRetry(message.fence(OWNER), START.plusSeconds(15), true, code, START);
    verify(repository, never()).scheduleRetryOutcomeUnknown(any(), any(), anyString(), any());
  }

  @Test
  void givenRateLimited_whenRetried_thenUncountedWithTheProvidersDelay() {
    // Given
    ClaimedEmail message = claimed(START.plus(Duration.ofMinutes(2)));
    claims(message);
    when(sender.send(any())).thenReturn(new RateLimited(Duration.ofSeconds(7)));

    // When
    job(EmailTestProperties.enabled("https://api.resend.com", OWNER)).tick();

    // Then
    verify(repository)
        .scheduleRetry(
            message.fence(OWNER), START.plusSeconds(7), false, EmailErrorCodes.RATE_LIMITED, START);
  }

  @Test
  void givenRateLimitedFirstOfTwo_whenTicked_thenRestReleasedUnchangedAndInstancePausedUntilDue() {
    // Given: a claim of two messages and a rate limit answer with a 7 s Retry-After
    ClaimedEmail first = claimed(START.plus(Duration.ofMinutes(2)));
    ClaimedEmail second = claimed(START.plus(Duration.ofMinutes(2)));
    claims(first, second);
    when(sender.send(any())).thenReturn(new RateLimited(Duration.ofSeconds(7)));
    EmailDispatchJob job = job(EmailTestProperties.enabled("https://api.resend.com", OWNER));

    // When
    TickResult limited = job.tick();

    // Then: one request; the limited message is rescheduled, the other released unchanged; the
    // instance pauses until the limited message is due again, and the tick still succeeds
    assertThat(limited.held()).isTrue();
    verify(sender, times(1)).send(any());
    verify(repository)
        .scheduleRetry(
            first.fence(OWNER), START.plusSeconds(7), false, EmailErrorCodes.RATE_LIMITED, START);
    verify(repository).releaseUnchanged(second.fence(OWNER), EmailErrorCodes.RATE_LIMITED, START);
    assertThat(job.holds().rateLimitUntil()).isEqualTo(START.plusSeconds(7));
    assertThat(lastSuccess()).isPositive();

    // When: the tick before the pause ends, and the tick at its end
    clock.advance(Duration.ofSeconds(6));
    TickResult paused = job.tick();
    clock.advance(Duration.ofSeconds(1));
    TickResult resumed = job.tick();

    // Then: nothing is claimed while it lasts, and claiming resumes at the due time
    assertThat(paused.held()).isTrue();
    assertThat(paused.claimed()).isZero();
    assertThat(resumed.held()).isFalse();
    verify(repository, times(2)).claim(eq(OWNER), any(), any(), anyInt(), anyInt(), anyInt());
  }

  @Test
  void givenCountedFailuresAtTheSafetyStop_whenRetryable_thenFailedMaxAttempts() {
    // Given: the 40th counted failure (39 before it)
    ClaimedEmail message = claimed(START.plus(Duration.ofMinutes(2)), 45, 39);
    claims(message);
    when(sender.send(any())).thenReturn(new Retryable(EmailErrorCodes.TIMEOUT));
    when(repository.failClaimed(any(), any(), any(), anyBoolean(), any())).thenReturn(true);

    // When
    job(EmailTestProperties.enabled("https://api.resend.com", OWNER)).tick();

    // Then
    // a timeout's outcome is unknown, so the failed row keeps counting against the budget
    verify(repository)
        .failClaimed(message.fence(OWNER), FailureReason.MAX_ATTEMPTS, "resend", true, START);
    verify(repository, never()).scheduleRetry(any(), any(), anyBoolean(), anyString(), any());
    verify(repository, never()).scheduleRetryOutcomeUnknown(any(), any(), anyString(), any());
  }

  @Test
  void givenManyUncountedOutcomes_whenRateLimitedAgain_thenRetriedNotStopped() {
    // Given: the 60th provider request, after 59 rate limits and no counted failure (review L1)
    ClaimedEmail message = claimed(START.plus(Duration.ofMinutes(2)), 60, 0);
    claims(message);
    when(sender.send(any())).thenReturn(new RateLimited(Duration.ofSeconds(2)));

    // When
    job(EmailTestProperties.enabled("https://api.resend.com", OWNER)).tick();

    // Then: still waiting; only the deadline bounds uncounted outcomes
    verify(repository)
        .scheduleRetry(
            message.fence(OWNER), START.plusSeconds(2), false, EmailErrorCodes.RATE_LIMITED, START);
    verify(repository, never()).failClaimed(any(), any(), any(), any());
  }

  @Test
  void givenSenderThrowsForOneMessage_whenTicked_thenRetriedCountedAndTheBatchGoesOn() {
    // Given: two claimed messages; the sender fails unexpectedly for the first (review L5)
    ClaimedEmail first = claimed(START.plus(Duration.ofMinutes(2)));
    ClaimedEmail second = claimed(START.plus(Duration.ofMinutes(2)));
    claims(first, second);
    when(sender.send(any()))
        .thenThrow(new IllegalStateException("unexpected"))
        .thenReturn(new Accepted("resend-id-2"));

    // When
    TickResult result = job(EmailTestProperties.enabled("https://api.resend.com", OWNER)).tick();

    // Then: the first is retried as a counted failure whose outcome is unknown (the request had
    // started), the second is sent, the tick succeeds
    verify(repository)
        .scheduleRetryOutcomeUnknown(
            first.fence(OWNER), START.plusSeconds(15), EmailErrorCodes.UNEXPECTED_FAILURE, START);
    verify(repository).markSent(second.fence(OWNER), "resend", "resend-id-2", START);
    assertThat(result.sent()).isOne();
    assertThat(loopFailures()).isZero();
  }

  @Test
  void givenPolicyThrows_whenTicked_thenRetriedCountedWithoutARequest() {
    // Given: a send-time policy that fails unexpectedly
    ClaimedEmail message = claimed(START.plus(Duration.ofMinutes(2)));
    claims(message);
    EmailDispatchJob job =
        job(
            EmailTestProperties.enabled("https://api.resend.com", OWNER),
            context -> {
              throw new IllegalStateException("policy failed");
            });

    // When
    job.tick();

    // Then: a counted failure, but no request was made, so the claim's attempt is given back
    verify(sender, never()).send(any());
    verify(repository)
        .scheduleRetryWithoutRequest(
            message.fence(OWNER), START.plusSeconds(15), EmailErrorCodes.UNEXPECTED_FAILURE, START);
    verify(repository, never()).scheduleRetry(any(), any(), anyBoolean(), anyString(), any());
  }

  @Test
  void givenUnexpectedFailureAtTheSafetyStop_whenTicked_thenFailedMaxAttempts() {
    // Given: a message that failed unexpectedly 39 times before
    ClaimedEmail message = claimed(START.plus(Duration.ofMinutes(2)), 39, 39);
    claims(message);
    when(sender.send(any())).thenThrow(new IllegalStateException("unexpected"));
    when(repository.failClaimed(any(), any(), any(), anyBoolean(), any())).thenReturn(true);

    // When
    job(EmailTestProperties.enabled("https://api.resend.com", OWNER)).tick();

    // Then
    verify(repository)
        .failClaimed(message.fence(OWNER), FailureReason.MAX_ATTEMPTS, "resend", true, START);
  }

  @Test
  void givenDeadlinePassedSinceTheClaim_whenTicked_thenReleasedAsExpiredWithoutARequest() {
    // Given: a claimed message whose fixed deadline is now
    ClaimedEmail message = claimed(START.plus(Duration.ofMinutes(2)), 1, 0, START);
    claims(message);
    when(repository.releaseUnchanged(any(), anyString(), any()))
        .thenReturn(Optional.of(EmailMessageState.FAILED));

    // When
    job(EmailTestProperties.enabled("https://api.resend.com", OWNER)).tick();

    // Then: no request past the deadline (R4); the release fails the row EXPIRED, counted
    verify(sender, never()).send(any());
    verify(repository).releaseUnchanged(message.fence(OWNER), FailureReason.EXPIRED.name(), START);
    assertThat(
            registry
                .get(HookRelayMeters.EMAIL_MESSAGES)
                .tags("kind", "api_key_created", "outcome", "failed", "reason", "expired")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void givenUndecryptableContent_whenTicked_thenFailedContentUnavailableWithoutARequest() {
    // Given: a claimed message whose ciphertext belongs to another message
    ClaimedEmail stored = claimed(START.plus(Duration.ofMinutes(2)));
    ClaimedEmail message =
        new ClaimedEmail(
            UUID.randomUUID(),
            stored.kind(),
            stored.organizationId(),
            stored.recipientUserId(),
            stored.recipientAddress(),
            stored.subjectId(),
            null,
            stored.content(),
            stored.attempts(),
            stored.retryStep(),
            stored.availableAt(),
            stored.expiresAt(),
            stored.createdAt(),
            stored.lockedUntil(),
            null);
    claims(message);
    when(repository.failClaimed(any(), any(), any(), any())).thenReturn(true);

    // When
    job(EmailTestProperties.enabled("https://api.resend.com", OWNER)).tick();

    // Then: failed without a request; no provider is named, so the claim's attempt is given back
    verify(sender, never()).send(any());
    verify(repository)
        .failClaimed(message.fence(OWNER), FailureReason.CONTENT_UNAVAILABLE, null, START);
  }

  // ==================== HOLD TESTS ====================

  @Test
  void givenAuthFailures_whenTicked_thenBatchReleasedAndPauseEscalatesFiveTenTwentyThirty() {
    // Given: every request is refused with 401; each claim returns two rows
    when(sender.send(any())).thenReturn(new ProviderAuthFailure(401));
    when(repository.claim(eq(OWNER), any(), any(), anyInt(), anyInt(), anyInt()))
        .thenAnswer(invocation ->
            new Claim(
                List.of(
                    claimed(clock.instant().plus(Duration.ofMinutes(2))),
                    claimed(clock.instant().plus(Duration.ofMinutes(2)))),
                new BudgetUse(0, 0, 0)));
    EmailDispatchJob job = job(EmailTestProperties.enabled("https://api.resend.com", OWNER));
    List<Long> pauseMinutes = new ArrayList<>();

    // When: a tick right at each pause's end
    for (int round = 0; round < 5; round++) {
      TickResult result = job.tick();
      assertThat(result.held()).isTrue();
      Duration pause = Duration.between(clock.instant(), job.holds().authUntil());
      pauseMinutes.add(pause.toMinutes());
      // a tick during the pause claims nothing and still succeeds
      clock.advance(pause.minusSeconds(1));
      assertThat(job.tick().claimed()).isZero();
      clock.advance(Duration.ofSeconds(1));
    }

    // Then
    assertThat(pauseMinutes).containsExactly(5L, 10L, 20L, 30L, 30L);
    verify(sender, times(5)).send(any());
    // each refused message after the answer, each batch's other message without a request
    verify(repository, times(5))
        .releaseUnchangedAfterAnswer(any(), eq(EmailErrorCodes.PROVIDER_AUTH), any());
    verify(repository, times(5)).releaseUnchanged(any(), eq(EmailErrorCodes.PROVIDER_AUTH), any());
    assertThat(loopFailures()).isZero();
    assertThat(lastSuccess()).isPositive();
    assertThat(gauge(HookRelayMeters.EMAIL_HOLD, "reason", "auth")).isEqualTo(0.0);
  }

  @Test
  void givenAuthPauseThenAccepted_whenAuthFailsAgain_thenPauseStartsAtFiveMinutes() {
    // Given: one row per claim; a refusal, then (after the pause, in one tick) an accepted message
    // and a refusal again
    when(sender.send(any()))
        .thenReturn(new ProviderAuthFailure(403), new Accepted("id"), new ProviderAuthFailure(401));
    when(repository.claim(eq(OWNER), any(), any(), anyInt(), anyInt(), anyInt()))
        .thenAnswer(invocation ->
            new Claim(
                List.of(claimed(clock.instant().plus(Duration.ofMinutes(2)))),
                new BudgetUse(0, 0, 0)));
    EmailDispatchJob job =
        job(
            EmailTestProperties.enabled(
                "https://api.resend.com", EmailTestProperties.worker(OWNER, 1), new Budget(0, 0)));

    // When
    job.tick();
    assertThat(gauge(HookRelayMeters.EMAIL_HOLD, "reason", "auth")).isEqualTo(1.0);
    clock.advance(Duration.ofMinutes(5));
    job.tick();

    // Then: the accepted message reset the escalation, so the second pause is 5 min again
    verify(sender, times(3)).send(any());
    assertThat(Duration.between(clock.instant(), job.holds().authUntil()))
        .isEqualTo(Duration.ofMinutes(5));
  }

  @Test
  void givenDailyQuotaExhausted_whenTicked_thenHeldUntilUtcMidnightAndRestReleased() {
    // Given
    ClaimedEmail first = claimed(START.plus(Duration.ofMinutes(2)));
    ClaimedEmail second = claimed(START.plus(Duration.ofMinutes(2)));
    claims(first, second);
    when(sender.send(any())).thenReturn(new QuotaExhausted(QuotaWindow.DAY));
    EmailDispatchJob job = job(EmailTestProperties.enabled("https://api.resend.com", OWNER));

    // When
    TickResult result = job.tick();

    // Then: both released unchanged, one request made, held until 00:00 UTC
    assertThat(result.held()).isTrue();
    verify(sender, times(1)).send(any());
    verify(repository)
        .releaseUnchangedAfterAnswer(
            first.fence(OWNER), EmailErrorCodes.DAILY_QUOTA_EXCEEDED, START);
    verify(repository)
        .releaseUnchanged(second.fence(OWNER), EmailErrorCodes.DAILY_QUOTA_EXCEEDED, START);
    assertThat(job.holds().quotaUntil()).isEqualTo(Instant.parse("2026-12-15T00:00:00Z"));
    assertThat(gauge(HookRelayMeters.EMAIL_HOLD, "reason", "quota")).isEqualTo(1.0);
  }

  @Test
  void givenMonthlyQuotaExhausted_whenTicked_thenRecheckedAfterAnHour() {
    // Given
    claims(claimed(START.plus(Duration.ofMinutes(2))));
    when(sender.send(any())).thenReturn(new QuotaExhausted(QuotaWindow.MONTH));
    EmailDispatchJob job = job(EmailTestProperties.enabled("https://api.resend.com", OWNER));

    // When
    job.tick();

    // Then
    assertThat(job.holds().quotaUntil()).isEqualTo(START.plus(Duration.ofHours(1)));
  }

  // ==================== PACING AND GUARD TESTS ====================

  @Test
  void givenMinSendInterval_whenTwoMessagesSent_thenPausedBetweenThem() {
    // Given: 200 ms between two sends; the first send took 50 ms
    claims(claimed(START.plus(Duration.ofMinutes(2))), claimed(START.plus(Duration.ofMinutes(2))));
    when(sender.send(any()))
        .thenAnswer(invocation -> {
          nanos.addAndGet(Duration.ofMillis(50).toNanos());
          return new Accepted("id");
        });
    NotificationEmailProperties.Worker worker =
        new NotificationEmailProperties.Worker(
            OWNER, null, 2, null, null, null, Duration.ofMillis(200), false);

    // When
    job(EmailTestProperties.enabled("https://api.resend.com", worker, new Budget(0, 0))).tick();

    // Then: one pause, for the whole interval since the first send ended
    assertThat(pauses).containsExactly(Duration.ofMillis(200));
  }

  @Test
  void givenActiveTransaction_whenTicked_thenIllegalState() {
    // Given
    TransactionSynchronizationManager.setActualTransactionActive(true);
    EmailDispatchJob job = job(EmailTestProperties.enabled("https://api.resend.com", OWNER));

    // When / Then
    assertThatThrownBy(job::tick)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("The email dispatch loop must not run inside a transaction");
  }

  @Test
  void givenSchedulingDisabled_whenScheduledTickRuns_thenNothingHappens() {
    // Given
    EmailDispatchJob job = job(EmailTestProperties.enabled("https://api.resend.com", OWNER));

    // When
    job.scheduledTick();

    // Then
    verify(repository, never()).recoverExpiredLeases(any(), anyInt(), anyInt());
  }

  @Test
  void givenOutcomeWriteFailsMidBatch_whenTicked_thenTheTickFailsAndTheRestIsReleasedUncounted() {
    // Given: three claimed messages; recording the first one's retry fails (a lost database)
    ClaimedEmail first = claimed(START.plus(Duration.ofMinutes(2)));
    ClaimedEmail second = claimed(START.plus(Duration.ofMinutes(2)));
    ClaimedEmail third = claimed(START.plus(Duration.ofMinutes(2)));
    claims(first, second, third);
    when(sender.send(any())).thenReturn(new Retryable(EmailErrorCodes.HTTP_5XX));
    when(repository.scheduleRetry(eq(first.fence(OWNER)), any(), anyBoolean(), anyString(), any()))
        .thenThrow(new DataAccessResourceFailureException("database lost"));
    when(repository.scheduleRetryOutcomeUnknown(eq(first.fence(OWNER)), any(), anyString(), any()))
        .thenThrow(new DataAccessResourceFailureException("database lost"));
    EmailDispatchJob job = job(EmailTestProperties.enabled("https://api.resend.com", OWNER));

    // When / Then: the tick fails; the two messages it never reached go back unchanged, so lease
    // recovery does not count them as failures
    assertThatThrownBy(job::tick).isInstanceOf(DataAccessResourceFailureException.class);
    verify(sender, times(1)).send(any());
    verify(repository).releaseUnchanged(second.fence(OWNER), EmailDispatchJob.TICK_ABORTED, START);
    verify(repository).releaseUnchanged(third.fence(OWNER), EmailDispatchJob.TICK_ABORTED, START);
    assertThat(loopFailures()).isEqualTo(1.0);
  }

  @Test
  void givenReleaseAfterALeaseBudgetStopFails_whenTicked_thenTheCurrentRowIsHandedBackToo() {
    // Given: the first row's lease is too short, so the tick stops before any request; releasing
    // it fails once (a lost database), as the release of the batch would (core re-review N4)
    ClaimedEmail first = claimed(START.plusSeconds(19));
    ClaimedEmail second = claimed(START.plus(Duration.ofMinutes(2)));
    claims(first, second);
    when(repository.releaseUnchanged(first.fence(OWNER), EmailDispatchJob.LEASE_BUDGET, START))
        .thenThrow(new DataAccessResourceFailureException("database lost"));
    EmailDispatchJob job = job(EmailTestProperties.enabled("https://api.resend.com", OWNER));

    // When / Then: no request was made for either row, so both go back unchanged, uncounted
    assertThatThrownBy(job::tick).isInstanceOf(DataAccessResourceFailureException.class);
    verify(sender, never()).send(any());
    verify(repository).releaseUnchanged(first.fence(OWNER), EmailDispatchJob.TICK_ABORTED, START);
    verify(repository).releaseUnchanged(second.fence(OWNER), EmailDispatchJob.TICK_ABORTED, START);
  }

  @Test
  void givenDatabaseFailure_whenTicked_thenTheTickFailsAndIsCounted() {
    // Given
    when(repository.recoverExpiredLeases(any(), anyInt(), anyInt()))
        .thenThrow(new QueryTimeoutException("statement timeout"));
    EmailDispatchJob job = job(EmailTestProperties.enabled("https://api.resend.com", OWNER));

    // When / Then
    assertThatThrownBy(job::tick).isInstanceOf(QueryTimeoutException.class);
    assertThat(loopFailures()).isEqualTo(1.0);
  }

  // ==================== HELPERS ====================

  private EmailDispatchJob job(NotificationEmailProperties properties) {
    return job(properties, EmailSendPolicy.securityKindsOnly());
  }

  private EmailDispatchJob job(NotificationEmailProperties properties, EmailSendPolicy policy) {
    return new EmailDispatchJob(
        repository,
        sender,
        cipher,
        policy,
        properties,
        new EmailMeters(registry),
        registry,
        clock,
        zeroDraws(),
        pauses::add,
        nanos::get);
  }

  private void claims(ClaimedEmail... messages) {
    when(repository.claim(eq(OWNER), any(), any(), anyInt(), anyInt(), anyInt()))
        .thenReturn(new Claim(List.of(messages), new BudgetUse(0, 0, 0)))
        .thenReturn(new Claim(List.of(), new BudgetUse(0, 0, 0)));
  }

  private ClaimedEmail claimed(Instant lockedUntil) {
    return claimed(lockedUntil, 1, 0);
  }

  private ClaimedEmail claimed(Instant lockedUntil, int attempts, int retryStep) {
    return claimed(lockedUntil, attempts, retryStep, START.plus(Duration.ofHours(23)));
  }

  private ClaimedEmail claimed(
      Instant lockedUntil, int attempts, int retryStep, Instant expiresAt) {
    UUID id = UUID.randomUUID();
    EmailEnvelope envelope =
        new EmailEnvelope(
            "notifications@notify.example.com",
            "HookRelay",
            null,
            "owner@example.com",
            "HookRelay: New API key",
            "A new API key was created.",
            "<p>A new API key was created.</p>",
            List.of());
    return new ClaimedEmail(
        id,
        EmailKind.API_KEY_CREATED,
        ORGANIZATION,
        UUID.randomUUID(),
        "owner@example.com",
        UUID.randomUUID(),
        null,
        cipher.encrypt(id, EmailContentCodec.encode(envelope)),
        attempts,
        retryStep,
        START,
        expiresAt,
        START,
        lockedUntil,
        null);
  }

  private double counter(String name, String key, String value) {
    return registry.get(name).tag(key, value).counter().count();
  }

  private double gauge(String name, String key, String value) {
    return registry.get(name).tag(key, value).gauge().value();
  }

  private double loopFailures() {
    return registry
        .get(HookRelayMeters.SCHEDULER_LOOP_FAILURES)
        .tag(HookRelayMeters.LOOP, HookRelayMeters.LOOP_EMAIL)
        .counter()
        .count();
  }

  private double lastSuccess() {
    return registry
        .get(HookRelayMeters.SCHEDULER_LOOP_LAST_SUCCESS)
        .tag(HookRelayMeters.LOOP, HookRelayMeters.LOOP_EMAIL)
        .gauge()
        .value();
  }

  private static RandomGenerator zeroDraws() {
    return new RandomGenerator() {
      @Override
      public long nextLong() {
        return 0;
      }

      @Override
      public long nextLong(long bound) {
        return 0;
      }
    };
  }
}
