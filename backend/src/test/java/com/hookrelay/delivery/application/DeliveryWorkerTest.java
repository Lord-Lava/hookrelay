package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.AttemptStart;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryAttempt;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.domain.FanoutSnapshot;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.delivery.signing.WebhookSigner;
import com.hookrelay.delivery.transport.SsrfSafeWebhookTransport;
import com.hookrelay.delivery.transport.TransportException;
import com.hookrelay.delivery.transport.TransportResult;
import com.hookrelay.delivery.transport.WebhookTransport;
import com.hookrelay.delivery.transport.WebhookTransportProperties;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.security.SigningUnavailableException;
import com.hookrelay.security.ssrf.DefaultSsrfUrlValidator;
import com.hookrelay.security.ssrf.DnsResolver;
import com.hookrelay.security.ssrf.PublicInternetAddressPolicy;
import com.hookrelay.security.ssrf.SsrfValidationException;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.EOFException;
import java.io.IOException;
import java.io.Serial;
import java.net.UnknownHostException;
import java.security.cert.CertificateException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Pure unit tests for {@link DeliveryWorker}: what the worker hands to the store for each transport
 * outcome and preflight failure, and what {@code process} returns when the store fences it.
 *
 * <p>The store is a mock, so the delivery status it would compute is not observable here (audit
 * M-27): outcome tests assert the {@code finishAttempt} and {@code releasePreflightFailure}
 * arguments, and only the return-value tests assert the status, which {@code process} reads back
 * after its last write. The resulting states are proven against PostgreSQL by {@code
 * DeliveryWorkerIntegrationTest} and the execution suite ({@code delivery.execution}).
 */
@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class DeliveryWorkerTest {

  private static final String SECRET = "whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=";

  private final UUID projectId = UUID.randomUUID();
  private final UUID deliveryId = UUID.randomUUID();
  private final UUID eventId = UUID.randomUUID();
  private final UUID endpointId = UUID.randomUUID();
  private final UUID leaseToken = UUID.randomUUID();
  private final UUID attemptId = UUID.randomUUID();
  private final Instant cycleDeadline = Instant.now().plus(Duration.ofHours(24));

  /** The default transport bounds: 3 s connect + 3 s handshake + 10 s total + 5 s margin. */
  private static final WebhookTransportProperties TRANSPORT_PROPERTIES =
      new WebhookTransportProperties(null, null, null, 0, 0, 0, null, null);

  private static final Duration ATTEMPT_BUDGET = Duration.ofSeconds(21);

  /** When the receiver's response arrived in the Retry-After tests: 0.4 s past a whole second. */
  private static final Instant RESPONSE_RECEIVED_AT = Instant.parse("2026-12-11T10:00:00.400Z");

  /**
   * The policy of the Retry-After tests: a two-second step (the shortest), whose jitter ({@link
   * LowestJitter}: {@link #LOWEST_DELAY}) stays below the hints, the default 1 h {@code
   * max-retry-after} and the default 60 s deadline margin.
   */
  private static final RetryPolicyProperties RETRY_AFTER_POLICY =
      new RetryPolicyProperties(
          List.of(Duration.ofSeconds(2)),
          Duration.ofHours(24),
          Duration.ofHours(1),
          Duration.ofSeconds(60),
          "v2");

  /** The lowest delay of the two-second step's jitter range, which {@link LowestJitter} draws. */
  private static final Duration LOWEST_DELAY = Duration.ofSeconds(1);

  private final DeliveryStore deliveryStore = mock(DeliveryStore.class);
  private final FanoutStore fanoutStore = mock(FanoutStore.class);
  private final WebhookTransport transport = mock(WebhookTransport.class);
  private final WebhookSigner signer = mock(WebhookSigner.class);
  private final EndpointService endpointService = mock(EndpointService.class);
  private final RetryScheduler retryScheduler = mock(RetryScheduler.class);
  private final PlatformTransactionManager transactionManager =
      mock(PlatformTransactionManager.class);
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

  private final DeliveryWorker worker =
      new DeliveryWorker(
          deliveryStore,
          fanoutStore,
          transport,
          signer,
          endpointService,
          retryScheduler,
          transactionManager,
          meters,
          TRANSPORT_PROPERTIES);

  // ==================== TRANSPORT OUTCOME TESTS ====================

  @Test
  void givenHttp500_whenProcess_thenFinishAttemptCalledWithRetryableOutcomeAndComputedRetryAt()
      throws Exception {
    // Given: the receiver answers 500 with a Retry-After 60 s ahead
    stubAttempt();
    Instant retryAfter = Instant.now().plusSeconds(60);
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                500,
                "error",
                Instant.now(),
                AttemptOutcome.RETRYABLE_FAILURE,
                100L,
                "HTTP_5XX",
                retryAfter));
    Instant retryAt = retryAfter.plusSeconds(10);
    when(retryScheduler.nextAttemptAt(eq(1), notNull(), any(Instant.class), eq(cycleDeadline)))
        .thenReturn(retryAt);

    // When
    worker.process(projectId, deliveryId, leaseToken);

    // Then: the store receives the transport's classification and the scheduler's retry time
    var outcome = ArgumentCaptor.forClass(AttemptOutcome.class);
    var errorCode = ArgumentCaptor.forClass(String.class);
    var savedRetryAt = ArgumentCaptor.forClass(Instant.class);
    verify(deliveryStore)
        .finishAttempt(
            eq(projectId),
            eq(deliveryId),
            eq(leaseToken),
            eq(attemptId),
            outcome.capture(),
            eq(500),
            eq(100L),
            errorCode.capture(),
            savedRetryAt.capture());
    assertThat(outcome.getValue()).isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
    assertThat(errorCode.getValue()).isEqualTo("HTTP_5XX");
    assertThat(savedRetryAt.getValue()).isEqualTo(retryAt);
    // Then: the Retry-After hint passed to the scheduler is the remaining delay in whole seconds,
    // rounded up and measured from the instant the worker hands the scheduler (not from the
    // test's own clock), so that instant plus the hint never falls before the receiver's instant
    var retryAfterHint = ArgumentCaptor.forClass(Integer.class);
    var schedulerNow = ArgumentCaptor.forClass(Instant.class);
    verify(retryScheduler)
        .nextAttemptAt(eq(1), retryAfterHint.capture(), schedulerNow.capture(), eq(cycleDeadline));
    assertThat(schedulerNow.getValue()).isBefore(retryAfter);
    assertThat(retryAfterHint.getValue()).isBetween(1, 60);
    assertThat(schedulerNow.getValue().plusSeconds(retryAfterHint.getValue()))
        .isAfterOrEqualTo(retryAfter)
        .isBefore(retryAfter.plusSeconds(1));
  }

  @Test
  void givenHttp400_whenProcess_thenFinishAttemptCalledWithPermanentOutcomeAndNoRetryAt()
      throws Exception {
    // Given
    stubAttempt();
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                400,
                "bad",
                Instant.now(),
                AttemptOutcome.PERMANENT_FAILURE,
                50L,
                "HTTP_4XX",
                null));

    // When
    worker.process(projectId, deliveryId, leaseToken);

    // Then
    var outcome = ArgumentCaptor.forClass(AttemptOutcome.class);
    var errorCode = ArgumentCaptor.forClass(String.class);
    var retryAt = ArgumentCaptor.forClass(Instant.class);
    verify(deliveryStore)
        .finishAttempt(
            eq(projectId),
            eq(deliveryId),
            eq(leaseToken),
            eq(attemptId),
            outcome.capture(),
            eq(400),
            eq(50L),
            errorCode.capture(),
            retryAt.capture());
    assertThat(outcome.getValue()).isEqualTo(AttemptOutcome.PERMANENT_FAILURE);
    assertThat(errorCode.getValue()).isEqualTo("HTTP_4XX");
    assertThat(retryAt.getValue()).isNull();
    verifyNoInteractions(retryScheduler);
  }

  @Test
  void givenSsrfRejected_whenProcess_thenDeadLetteredNotRetried() throws Exception {
    stubAttempt();
    stubTransportFailure(new SsrfValidationException("prohibited address"));

    assertPermanentFailure("SSRF_REJECTED");
  }

  @Test
  void givenHostnameMismatch_whenProcess_thenDeadLetteredNotRetried() throws Exception {
    stubAttempt();
    stubTransportFailure(new SSLPeerUnverifiedException("hostname mismatch"));

    assertPermanentFailure("TLS_FAILURE");
  }

  @Test
  void givenUntrustedCertificate_whenProcess_thenDeadLetteredNotRetried() throws Exception {
    stubAttempt();
    var failure = new SSLHandshakeException("certificate failed");
    failure.initCause(new CertificateException("untrusted", new EOFException()));
    stubTransportFailure(failure);

    assertPermanentFailure("TLS_FAILURE");
  }

  @Test
  void givenUnresolvableHost_whenProcess_thenRetryScheduledWithDnsFailure() throws Exception {
    // Given: the JDK reports NXDOMAIN and SERVFAIL/EAI_AGAIN with the same exception.
    stubAttempt("https://customer.example/hook");
    var actualTransport = stubDnsFailure(new UnknownHostException("no such host"));
    try {
      // When / Then
      assertRetryableFailure("DNS_FAILURE");
    } finally {
      actualTransport.destroy();
    }
  }

  @Test
  void givenInterruptedDnsLookup_whenProcess_thenRetryScheduled() throws Exception {
    stubAttempt("https://customer.example/hook");
    var failure = new UnknownHostException("DNS lookup interrupted");
    failure.initCause(new InterruptedException());
    var actualTransport = stubDnsFailure(failure);
    try {
      assertRetryableFailure("DNS_INTERRUPTED");
    } finally {
      actualTransport.destroy();
    }
  }

  @Test
  void givenDnsLookupTimeout_whenProcess_thenRetryScheduled() throws Exception {
    stubAttempt("https://customer.example/hook");
    var failure = new UnknownHostException("DNS lookup timed out");
    failure.initCause(new TimeoutException());
    var actualTransport = stubDnsFailure(failure);
    try {
      assertRetryableFailure("DNS_TIMEOUT");
    } finally {
      actualTransport.destroy();
    }
  }

  @Test
  void givenDnsExecutorSaturation_whenProcess_thenRetryScheduled() throws Exception {
    stubAttempt("https://customer.example/hook");
    var failure = new UnknownHostException("DNS capacity unavailable");
    failure.initCause(new RejectedExecutionException());
    var actualTransport = stubDnsFailure(failure);
    try {
      assertRetryableFailure("DNS_CAPACITY_UNAVAILABLE");
    } finally {
      actualTransport.destroy();
    }
  }

  @Test
  void givenPeerEofDuringTlsHandshake_whenProcess_thenRetryScheduled() throws Exception {
    stubAttempt();
    var failure = new SSLHandshakeException("Remote host terminated the handshake");
    failure.initCause(new EOFException());
    stubTransportFailure(new IllegalStateException("TLS upgrade failed", failure));

    assertRetryableFailure("TRANSPORT_FAILURE");
  }

  @Test
  void givenIoFailure_whenProcess_thenRetryScheduledWithElapsedDuration() throws Exception {
    stubAttempt();
    stubTransportFailure(new IOException("connection reset"));

    assertRetryableFailure("TRANSPORT_FAILURE");
  }

  @Test
  void givenTransportDuration_whenSendSucceeds_thenExactDurationIsStored() throws Exception {
    // Given
    stubAttempt();
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                200, "ok", Instant.now(), AttemptOutcome.SUCCEEDED, 73L, null, null));

    // When
    worker.process(projectId, deliveryId, leaseToken);

    // Then
    verify(deliveryStore)
        .finishAttempt(
            eq(projectId),
            eq(deliveryId),
            eq(leaseToken),
            eq(attemptId),
            eq(AttemptOutcome.SUCCEEDED),
            eq(200),
            eq(73L),
            isNull(),
            isNull());
    verifyNoInteractions(retryScheduler);
  }

  // ==================== RETRY SCHEDULING TESTS ====================

  @Test
  void givenReplayedCycle_whenRetryableFailure_thenSchedulerGetsCycleAttemptNumberAndDeadline()
      throws Exception {
    // Given: cycle 1 of a replayed delivery, 10 attempts overall, 2 of them in this cycle
    when(deliveryStore.find(projectId, deliveryId))
        .thenReturn(Optional.of(pendingDelivery("https://8.8.8.8/hook", 10, 1, 2)));
    stubPreflightAndStart();
    when(deliveryStore.startAttempt(projectId, deliveryId, leaseToken, ATTEMPT_BUDGET))
        .thenReturn(new AttemptStart.Started(startedAttempt(11, 1)));
    when(deliveryStore.finishAttempt(
            any(), any(), any(), any(), any(), any(), anyLong(), any(), any()))
        .thenReturn(true);
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                503, null, Instant.now(), AttemptOutcome.RETRYABLE_FAILURE, 5L, "HTTP_5XX", null));
    Instant retryAt = Instant.now().plusSeconds(300);
    when(retryScheduler.nextAttemptAt(eq(3), isNull(), any(Instant.class), eq(cycleDeadline)))
        .thenReturn(retryAt);

    // When
    worker.process(projectId, deliveryId, leaseToken);

    // Then: attempt 3 of the cycle, not lifetime attempt 11, against the persisted deadline
    verify(retryScheduler).nextAttemptAt(eq(3), isNull(), any(Instant.class), eq(cycleDeadline));
    verify(deliveryStore)
        .finishAttempt(
            eq(projectId),
            eq(deliveryId),
            eq(leaseToken),
            eq(attemptId),
            eq(AttemptOutcome.RETRYABLE_FAILURE),
            eq(503),
            eq(5L),
            eq("HTTP_5XX"),
            eq(retryAt));
  }

  @Test
  void givenSchedulerFindsNoRoom_whenRetryableFailure_thenFinishAttemptGetsNoRetryTime()
      throws Exception {
    // Given: the scheduler returns null (no retry fits before the deadline)
    stubAttempt();
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                503, null, Instant.now(), AttemptOutcome.RETRYABLE_FAILURE, 5L, "HTTP_5XX", null));
    when(retryScheduler.nextAttemptAt(eq(1), isNull(), any(Instant.class), eq(cycleDeadline)))
        .thenReturn(null);

    // When
    worker.process(projectId, deliveryId, leaseToken);

    // Then: the store decides the reason (RETRY_HORIZON_EXPIRED) from the missing retry time
    verify(deliveryStore)
        .finishAttempt(
            eq(projectId),
            eq(deliveryId),
            eq(leaseToken),
            eq(attemptId),
            eq(AttemptOutcome.RETRYABLE_FAILURE),
            eq(503),
            eq(5L),
            eq("HTTP_5XX"),
            isNull());
  }

  // ==================== RETRY-AFTER ANCHORING TESTS ====================

  /**
   * Regression for R9.1-D2: the worker reads its clock after the response arrived, so the seconds
   * left until the receiver's instant (response receipt plus delta-seconds, or the HTTP date) have
   * a fraction. Rounding them down scheduled the retry up to one second before that instant; the
   * R9.1 failure-injection suite observed {@code 1M58.999733S} for {@code Retry-After: 120}.
   *
   * <p>The retry is due at the later of the requested instant and the worker's clock reading plus
   * the lowest jitter, and less than one second after it: a gap of 600000 us puts the clock on a
   * whole second, so the time left until the HTTP date is whole and must not gain a second; with
   * {@code Retry-After: 1} and a gap of 3.5 s the hint passed more than the lowest jitter ago, is
   * ignored, and the lowest jitter makes the retry due {@link #LOWEST_DELAY} after the clock
   * reading.
   */
  @ParameterizedTest(name = "Retry-After {0}, scheduled {1} us after the response")
  @CsvSource({
    "120, 267",
    "120, 999999",
    "120, 0",
    "'Fri, 11 Dec 2026 10:02:00 GMT', 267",
    "'Fri, 11 Dec 2026 10:02:00 GMT', 999999",
    "'Fri, 11 Dec 2026 10:02:00 GMT', 600000",
    "1, 3500000"
  })
  void
      givenRetryAfterAndLaterSchedulingClock_whenRetryableFailure_thenRetryNeverBeforeRequestedTime(
          String retryAfterHeader, long gapMicros) throws Exception {
    // Given: a 429 whose Retry-After names an instant, and a worker whose clock reads gapMicros
    // after the response arrived
    Instant requested = transportHint(retryAfterHeader);
    Instant schedulingTime = RESPONSE_RECEIVED_AT.plus(gapMicros, ChronoUnit.MICROS);
    stubRetryAfterResponse(RESPONSE_RECEIVED_AT.plus(Duration.ofHours(24)), requested);
    DeliveryWorker anchoredWorker = workerAt(schedulingTime);

    // When
    anchoredWorker.process(projectId, deliveryId, leaseToken);

    // Then: never before the requested instant (nor the clock reading plus the lowest jitter), less
    // than a second after
    Instant jitterFloor = schedulingTime.plus(LOWEST_DELAY);
    Instant earliest = requested.isAfter(jitterFloor) ? requested : jitterFloor;
    assertThat(finishedRetryAt()).isAfterOrEqualTo(earliest).isBefore(earliest.plusSeconds(1));
  }

  @Test
  void givenRetryAfterBeyondMaxRetryAfter_whenRetryableFailure_thenShortenedToMaxRetryAfter()
      throws Exception {
    // Given: Retry-After of two hours under a max-retry-after of one hour
    Instant schedulingTime = RESPONSE_RECEIVED_AT.plus(267, ChronoUnit.MICROS);
    stubRetryAfterResponse(RESPONSE_RECEIVED_AT.plus(Duration.ofHours(24)), transportHint("7200"));

    // When
    workerAt(schedulingTime).process(projectId, deliveryId, leaseToken);

    // Then: the hint is shortened to max-retry-after, counted from the scheduling time
    assertThat(finishedRetryAt())
        .isEqualTo(schedulingTime.plus(RETRY_AFTER_POLICY.maxRetryAfter()));
  }

  @Test
  void givenRetryAfterPastCycleDeadlineMargin_whenRetryableFailure_thenClampedToDeadlineMargin()
      throws Exception {
    // Given: Retry-After 120 s, but the cycle deadline is only 100 s after the response
    Instant cycleEnd = RESPONSE_RECEIVED_AT.plusSeconds(100);
    stubRetryAfterResponse(cycleEnd, transportHint("120"));

    // When
    workerAt(RESPONSE_RECEIVED_AT.plus(267, ChronoUnit.MICROS))
        .process(projectId, deliveryId, leaseToken);

    // Then: the deadline clamp wins over the hint, so the cycle keeps its attempt
    assertThat(finishedRetryAt()).isEqualTo(cycleEnd.minus(RETRY_AFTER_POLICY.deadlineMargin()));
  }

  // ==================== RETURN VALUE AND FENCING TESTS ====================

  @Test
  void givenFinishAttemptApplied_whenProcess_thenReturnsStatusReadAfterFinish() throws Exception {
    // Given: the row the store holds after the finish says DELIVERED
    when(deliveryStore.find(projectId, deliveryId))
        .thenReturn(Optional.of(pendingDelivery()))
        .thenReturn(Optional.of(Delivery.builder().status(DeliveryStatus.DELIVERED).build()));
    stubPreflightAndStart();
    when(deliveryStore.finishAttempt(
            any(), any(), any(), any(), any(), any(), anyLong(), any(), any()))
        .thenReturn(true);
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                200, "ok", Instant.now(), AttemptOutcome.SUCCEEDED, 12L, null, null));

    // When
    DeliveryStatus result = worker.process(projectId, deliveryId, leaseToken);

    // Then: the status comes from a read that follows the committed finish
    assertThat(result).isEqualTo(DeliveryStatus.DELIVERED);
    InOrder order = inOrder(deliveryStore);
    order.verify(deliveryStore).find(projectId, deliveryId);
    order.verify(deliveryStore).startAttempt(projectId, deliveryId, leaseToken, ATTEMPT_BUDGET);
    order
        .verify(deliveryStore)
        .finishAttempt(any(), any(), any(), any(), any(), any(), anyLong(), any(), any());
    order.verify(deliveryStore).find(projectId, deliveryId);
  }

  @Test
  void givenStartAttemptFenced_whenProcess_thenReturnsNullWithoutSendingOrFinishing()
      throws Exception {
    // Given: the lease was lost between the claim and the start
    when(deliveryStore.find(projectId, deliveryId)).thenReturn(Optional.of(pendingDelivery()));
    when(fanoutStore.find(projectId, eventId)).thenReturn(Optional.of(snapshot()));
    when(endpointService.getSigningSecret(endpointId, projectId)).thenReturn(SECRET);
    when(signer.sign(any(UUID.class), any(Long.class), any(byte[].class), any(String.class)))
        .thenReturn("v1,sig");
    when(deliveryStore.startAttempt(projectId, deliveryId, leaseToken, ATTEMPT_BUDGET))
        .thenReturn(AttemptStart.NOT_STARTED);

    // When
    DeliveryStatus result = worker.process(projectId, deliveryId, leaseToken);

    // Then
    assertThat(result).isNull();
    verifyNoInteractions(transport, retryScheduler);
    verify(deliveryStore, never())
        .finishAttempt(any(), any(), any(), any(), any(), any(), anyLong(), any(), any());
    verify(deliveryStore, never()).releasePreflightFailure(any(), any(), any(), any(), any());
  }

  // ==================== CLAIM-TO-START METER TESTS (R9.2-GD2-ISOLATION) ====================

  @Test
  void givenAttemptStarts_whenProcess_thenClaimToStartRecordedOnceWithoutTags() throws Exception {
    // Given: a claimed delivery whose attempt starts and succeeds
    stubAttempt();
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                200, "ok", Instant.now(), AttemptOutcome.SUCCEEDED, 12L, null, null));

    // When
    worker.process(projectId, deliveryId, leaseToken);

    // Then: one claim-to-start sample, with no tenant, endpoint or other tag
    Timer claimToStart = meters.get("hookrelay.delivery.claim_to_start").timer();
    assertThat(claimToStart.count()).isEqualTo(1);
    assertThat(claimToStart.getId().getTags()).isEmpty();
  }

  @Test
  void givenClaimCommittedEarlier_whenAttemptStarts_thenClaimToStartMeasuredFromTheClaim()
      throws Exception {
    // Given: a delivery whose claim committed 50 ms before the worker picked it up
    stubAttempt();
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                200, "ok", Instant.now(), AttemptOutcome.SUCCEEDED, 12L, null, null));
    long claimedAt = System.nanoTime() - Duration.ofMillis(50).toNanos();

    // When
    worker.process(projectId, deliveryId, leaseToken, claimedAt);

    // Then: the sample covers the 50 ms between the claim and the worker, too
    Timer claimToStart = meters.get("hookrelay.delivery.claim_to_start").timer();
    assertThat(claimToStart.count()).isEqualTo(1);
    assertThat(claimToStart.totalTime(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(50.0);
  }

  /** A claim whose attempt does not start, so no claim-to-start sample is recorded. */
  enum NotStarted {
    /** The lease was lost between the claim and the start. */
    FENCED_START,
    /** Preparation left too little of the lease; the claim is handed back. */
    LEASE_BUDGET_EXHAUSTED,
    /** Signing failed in preflight; the claim is released for a retry. */
    PREFLIGHT_RELEASE
  }

  @ParameterizedTest
  @EnumSource(NotStarted.class)
  void givenAttemptDoesNotStart_whenProcess_thenNoClaimToStartRecorded(NotStarted path) {
    // Given
    when(deliveryStore.find(projectId, deliveryId)).thenReturn(Optional.of(pendingDelivery()));
    switch (path) {
      case FENCED_START -> {
        stubPreflight();
        when(deliveryStore.startAttempt(projectId, deliveryId, leaseToken, ATTEMPT_BUDGET))
            .thenReturn(AttemptStart.NOT_STARTED);
      }
      case LEASE_BUDGET_EXHAUSTED -> {
        stubPreflight();
        when(deliveryStore.startAttempt(projectId, deliveryId, leaseToken, ATTEMPT_BUDGET))
            .thenReturn(handBack());
      }
      case PREFLIGHT_RELEASE -> {
        when(fanoutStore.find(projectId, eventId)).thenReturn(Optional.of(snapshot()));
        when(endpointService.getSigningSecret(endpointId, projectId))
            .thenThrow(new SigningUnavailableException());
        when(deliveryStore.releasePreflightFailure(any(), any(), any(), any(), any()))
            .thenReturn(true);
      }
    }

    // When
    worker.process(projectId, deliveryId, leaseToken);

    // Then: the meter exists with a zero count
    assertThat(meters.get("hookrelay.delivery.claim_to_start").timer().count()).isZero();
  }

  // ==================== LEASE BUDGET HAND-BACK TESTS ====================

  @Test
  void givenLeaseBudgetExhausted_whenProcess_thenCountedNothingSentAndRetryScheduledReturned()
      throws Exception {
    // Given: the store handed the claim back because 9 s of the lease were left
    when(deliveryStore.find(projectId, deliveryId)).thenReturn(Optional.of(pendingDelivery()));
    stubPreflight();
    when(deliveryStore.startAttempt(projectId, deliveryId, leaseToken, ATTEMPT_BUDGET))
        .thenReturn(handBack());

    // When
    DeliveryStatus result = worker.process(projectId, deliveryId, leaseToken);

    // Then
    assertThat(result).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(leaseBudgetHandBacks()).isEqualTo(1.0);
    verifyNoInteractions(transport, retryScheduler);
    verify(deliveryStore, never())
        .finishAttempt(any(), any(), any(), any(), any(), any(), anyLong(), any(), any());
    verify(deliveryStore, never()).releasePreflightFailure(any(), any(), any(), any(), any());
  }

  @Test
  void givenRepeatedLeaseBudgetHandBacks_whenProcess_thenEachCountedButOnlyTheFirstLoggedAtWarn(
      CapturedOutput output) throws Exception {
    // Given: three hand-backs within the one-minute WARN interval
    when(deliveryStore.find(projectId, deliveryId)).thenReturn(Optional.of(pendingDelivery()));
    stubPreflight();
    when(deliveryStore.startAttempt(projectId, deliveryId, leaseToken, ATTEMPT_BUDGET))
        .thenReturn(handBack());

    // When
    for (int round = 0; round < 3; round++) {
      worker.process(projectId, deliveryId, leaseToken);
    }

    // Then: the counter sees every hand-back, the log only one WARN line for them. The console
    // writes the pattern layout or, once a Spring test of this JVM configured logging, ECS JSON
    // (remediation step R6.2), so the level is matched in either format.
    assertThat(leaseBudgetHandBacks()).isEqualTo(3.0);
    assertThat(
            output
                .getAll()
                .lines()
                .filter(line -> line.contains(" WARN ") || line.contains("\"level\":\"WARN\""))
                .filter(line -> line.contains("LEASE_BUDGET_EXHAUSTED")))
        .singleElement()
        .asString()
        .contains("9000 ms of the lease left, the attempt needs 21000 ms")
        .contains("deliveryId=" + deliveryId)
        .contains("handBacksNotLoggedAtWarn=0");
  }

  @Test
  void givenFinishAttemptFenced_whenProcess_thenReturnsNullWithoutRereadingStatus()
      throws Exception {
    // Given: the lease expired during the request and recovery moved the row on
    when(deliveryStore.find(projectId, deliveryId)).thenReturn(Optional.of(pendingDelivery()));
    stubPreflightAndStart();
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                200, "ok", Instant.now(), AttemptOutcome.SUCCEEDED, 9L, null, null));
    when(deliveryStore.finishAttempt(
            any(), any(), any(), any(), any(), any(), anyLong(), any(), any()))
        .thenReturn(false);

    // When
    DeliveryStatus result = worker.process(projectId, deliveryId, leaseToken);

    // Then
    assertThat(result).isNull();
    verify(deliveryStore, times(1)).find(projectId, deliveryId);
  }

  @Test
  void givenPreflightReleaseApplied_whenProcess_thenReturnsStatusReadAfterRelease() {
    // Given: the frozen body is missing and the release commits
    when(deliveryStore.find(projectId, deliveryId))
        .thenReturn(Optional.of(pendingDelivery()))
        .thenReturn(Optional.of(Delivery.builder().status(DeliveryStatus.DEAD_LETTERED).build()));
    when(fanoutStore.find(projectId, eventId)).thenReturn(Optional.empty());
    when(deliveryStore.releasePreflightFailure(any(), any(), any(), any(), any())).thenReturn(true);

    // When
    DeliveryStatus result = worker.process(projectId, deliveryId, leaseToken);

    // Then
    assertThat(result).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    InOrder order = inOrder(deliveryStore);
    order.verify(deliveryStore).find(projectId, deliveryId);
    order.verify(deliveryStore).releasePreflightFailure(any(), any(), any(), any(), any());
    order.verify(deliveryStore).find(projectId, deliveryId);
  }

  @Test
  void givenPreflightReleaseApplied_whenProcess_thenReleasedRowReadBeforeTheReleaseCommits() {
    // Given: the frozen body is missing and the release commits
    when(deliveryStore.find(projectId, deliveryId))
        .thenReturn(Optional.of(pendingDelivery()))
        .thenReturn(Optional.of(Delivery.builder().status(DeliveryStatus.DEAD_LETTERED).build()));
    when(fanoutStore.find(projectId, eventId)).thenReturn(Optional.empty());
    when(deliveryStore.releasePreflightFailure(any(), any(), any(), any(), any())).thenReturn(true);

    // When
    worker.process(projectId, deliveryId, leaseToken);

    // Then: the row is read in the release transaction, so a later change by housekeeping is never
    // counted as this release's transition; the terminal row it left is counted once
    InOrder order = inOrder(deliveryStore, transactionManager);
    order.verify(deliveryStore).find(projectId, deliveryId);
    order.verify(transactionManager).getTransaction(any());
    order.verify(deliveryStore).releasePreflightFailure(any(), any(), any(), any(), any());
    order.verify(deliveryStore).find(projectId, deliveryId);
    order.verify(transactionManager).commit(any());
    order.verifyNoMoreInteractions();
    assertThat(
            meters
                .get(HookRelayMeters.DELIVERY_TERMINAL)
                .tags(HookRelayMeters.STATUS, "DEAD_LETTERED")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  // ==================== PREFLIGHT FAILURE TESTS ====================

  @Test
  void givenSigningUnavailable_whenProcess_thenNeitherStartAttemptNorTransportInvoked()
      throws Exception {
    // Given
    stubPreflightRelease();
    when(fanoutStore.find(projectId, eventId)).thenReturn(Optional.of(snapshot()));
    when(endpointService.getSigningSecret(endpointId, projectId))
        .thenThrow(new SigningUnavailableException());
    Instant before = Instant.now();

    // When
    worker.process(projectId, deliveryId, leaseToken);

    // Then
    Instant after = Instant.now();
    var retryAt = ArgumentCaptor.forClass(Instant.class);
    verify(deliveryStore)
        .releasePreflightFailure(
            eq(projectId),
            eq(deliveryId),
            eq(leaseToken),
            eq("SIGNING_UNAVAILABLE"),
            retryAt.capture());
    assertThat(retryAt.getValue()).isBetween(before.plusSeconds(60), after.plusSeconds(60));
    verify(deliveryStore, never()).startAttempt(any(), any(), any(), any());
    verifyNoInteractions(transport, signer, retryScheduler);
    assertThat(preflightFailures("SIGNING_UNAVAILABLE")).isEqualTo(1.0);
  }

  @Test
  void givenFanoutBodyMissing_whenProcess_thenReleasedPermanently() throws Exception {
    // Given
    stubPreflightRelease();
    when(fanoutStore.find(projectId, eventId)).thenReturn(Optional.empty());

    // When
    worker.process(projectId, deliveryId, leaseToken);

    // Then
    verify(deliveryStore)
        .releasePreflightFailure(
            eq(projectId), eq(deliveryId), eq(leaseToken), eq("FANOUT_BODY_MISSING"), isNull());
    verify(deliveryStore, never()).startAttempt(any(), any(), any(), any());
    verifyNoInteractions(endpointService, signer, transport);
    assertThat(preflightFailures("FANOUT_BODY_MISSING")).isEqualTo(1.0);
  }

  @ParameterizedTest
  @ValueSource(
      classes = {
        SigningUnavailableException.class,
        IllegalStateException.class,
        IllegalArgumentException.class
      })
  void givenSignerRejectsSecret_whenProcess_thenReleasedWithSigningUnavailable(
      Class<? extends RuntimeException> failureType) throws Exception {
    // Given
    stubPreflightRelease();
    when(fanoutStore.find(projectId, eventId)).thenReturn(Optional.of(snapshot()));
    when(endpointService.getSigningSecret(endpointId, projectId)).thenReturn(SECRET);
    when(signer.sign(any(UUID.class), any(Long.class), any(byte[].class), any(String.class)))
        .thenThrow(failureType.getDeclaredConstructor().newInstance());

    // When
    worker.process(projectId, deliveryId, leaseToken);

    // Then
    verify(deliveryStore)
        .releasePreflightFailure(
            eq(projectId), eq(deliveryId), eq(leaseToken), eq("SIGNING_UNAVAILABLE"), notNull());
    verify(deliveryStore, never()).startAttempt(any(), any(), any(), any());
    verifyNoInteractions(transport);
  }

  @Test
  void givenFanoutLookupThrows_whenProcess_thenReleasedWithPreflightFailed() throws Exception {
    // Given
    stubPreflightRelease();
    when(fanoutStore.find(projectId, eventId)).thenThrow(new IllegalStateException("db"));

    // When
    worker.process(projectId, deliveryId, leaseToken);

    // Then
    verify(deliveryStore)
        .releasePreflightFailure(
            eq(projectId), eq(deliveryId), eq(leaseToken), eq("PREFLIGHT_FAILED"), notNull());
    verifyNoInteractions(endpointService, signer, transport);
    assertThat(preflightFailures("PREFLIGHT_FAILED")).isEqualTo(1.0);
  }

  @Test
  void givenSecretInExceptionMessage_whenPreflightFails_thenLogHasIdsAndClassButNoSecret(
      CapturedOutput output) {
    // Given
    stubPreflightRelease();
    when(fanoutStore.find(projectId, eventId)).thenReturn(Optional.of(snapshot()));
    when(endpointService.getSigningSecret(endpointId, projectId)).thenReturn(SECRET);
    when(signer.sign(any(UUID.class), any(Long.class), any(byte[].class), any(String.class)))
        .thenThrow(new IllegalArgumentException("bad key " + SECRET));

    // When
    worker.process(projectId, deliveryId, leaseToken);

    // Then
    assertThat(output.getAll())
        .contains("reason=SIGNING_UNAVAILABLE")
        .contains("projectId=" + projectId)
        .contains("deliveryId=" + deliveryId)
        .contains("endpointId=" + endpointId)
        .contains("exception=java.lang.IllegalArgumentException")
        .doesNotContain(SECRET)
        .doesNotContain("bad key");
  }

  @Test
  void givenReleaseFenced_whenPreflightFails_thenReturnsNullWithoutStartingAttempt()
      throws Exception {
    // Given
    when(deliveryStore.find(projectId, deliveryId)).thenReturn(Optional.of(pendingDelivery()));
    when(fanoutStore.find(projectId, eventId)).thenReturn(Optional.empty());
    when(deliveryStore.releasePreflightFailure(any(), any(), any(), any(), any()))
        .thenReturn(false);

    // When
    DeliveryStatus result = worker.process(projectId, deliveryId, leaseToken);

    // Then
    assertThat(result).isNull();
    verify(deliveryStore, never()).startAttempt(any(), any(), any(), any());
    verifyNoInteractions(transport);
  }

  @Test
  void givenVanishedDelivery_whenProcess_thenReturnsNullWithoutRelease() {
    // Given
    when(deliveryStore.find(projectId, deliveryId)).thenReturn(Optional.empty());

    // When
    DeliveryStatus result = worker.process(projectId, deliveryId, leaseToken);

    // Then
    assertThat(result).isNull();
    verify(deliveryStore, never()).releasePreflightFailure(any(), any(), any(), any(), any());
    verifyNoInteractions(fanoutStore, endpointService, signer, transport);
    assertThat(meters.find(DeliveryWorker.PREFLIGHT_FAILURES_METRIC).counters()).isEmpty();
  }

  // ==================== HELPERS ====================

  /**
   * The transport's retry instant for a {@code Retry-After} value received at {@link
   * #RESPONSE_RECEIVED_AT}: delta-seconds count from the receipt, an HTTP date is absolute.
   */
  private static Instant transportHint(String retryAfterHeader) {
    return retryAfterHeader.chars().allMatch(Character::isDigit)
        ? RESPONSE_RECEIVED_AT.plusSeconds(Long.parseLong(retryAfterHeader))
        : Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(retryAfterHeader));
  }

  /** Always the lowest delay of the requested jitter range: 1 s for the two-second step. */
  private static final class LowestJitter extends Random {
    @Serial private static final long serialVersionUID = 1L;

    @Override
    public long nextLong(long origin, long bound) {
      return origin;
    }
  }

  /** A worker with a real scheduler under {@link #RETRY_AFTER_POLICY} and a fixed clock. */
  private DeliveryWorker workerAt(Instant schedulingTime) {
    return new DeliveryWorker(
        deliveryStore,
        fanoutStore,
        transport,
        signer,
        endpointService,
        new RetryScheduler(RETRY_AFTER_POLICY, new LowestJitter()),
        transactionManager,
        meters,
        TRANSPORT_PROPERTIES,
        Clock.fixed(schedulingTime, ZoneOffset.UTC));
  }

  /** The attempt starts and the receiver answers 429 with the transport's retry instant. */
  private void stubRetryAfterResponse(Instant deliveryCycleDeadline, Instant hint)
      throws TransportException {
    when(deliveryStore.find(projectId, deliveryId))
        .thenReturn(
            Optional.of(pendingDelivery("https://8.8.8.8/hook", 0, 0, 0, deliveryCycleDeadline)));
    stubPreflightAndStart();
    when(deliveryStore.finishAttempt(
            any(), any(), any(), any(), any(), any(), anyLong(), any(), any()))
        .thenReturn(true);
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                429,
                null,
                RESPONSE_RECEIVED_AT.minusMillis(150),
                AttemptOutcome.RETRYABLE_FAILURE,
                150L,
                "HTTP_429",
                hint));
  }

  /** The retry time the worker handed to {@code finishAttempt}. */
  private Instant finishedRetryAt() {
    var retryAt = ArgumentCaptor.forClass(Instant.class);
    verify(deliveryStore)
        .finishAttempt(
            eq(projectId),
            eq(deliveryId),
            eq(leaseToken),
            eq(attemptId),
            eq(AttemptOutcome.RETRYABLE_FAILURE),
            eq(429),
            eq(150L),
            eq("HTTP_429"),
            retryAt.capture());
    return retryAt.getValue();
  }

  /**
   * Preflight fails and the release commits. The status read afterwards is not asserted by the
   * release tests: it would only echo this stub.
   */
  private void stubPreflightRelease() {
    when(deliveryStore.find(projectId, deliveryId)).thenReturn(Optional.of(pendingDelivery()));
    when(deliveryStore.releasePreflightFailure(any(), any(), any(), any(), any())).thenReturn(true);
  }

  private double leaseBudgetHandBacks() {
    var counter = meters.find(DeliveryWorker.LEASE_BUDGET_EXHAUSTED_METRIC).counter();
    return counter == null ? 0.0 : counter.count();
  }

  private AttemptStart handBack() {
    return new AttemptStart.LeaseBudgetExhausted(
        Duration.ofSeconds(9), ATTEMPT_BUDGET, Instant.now().plusSeconds(5));
  }

  private double preflightFailures(String reason) {
    var counter =
        meters.find(DeliveryWorker.PREFLIGHT_FAILURES_METRIC).tag("reason", reason).counter();
    return counter == null ? 0.0 : counter.count();
  }

  private void stubAttempt() {
    stubAttempt("https://8.8.8.8/hook");
  }

  /**
   * A claimed delivery whose attempt starts and whose finish commits. The status read after the
   * finish is not asserted by the outcome tests: it would only echo this stub, so the outcome is
   * asserted on the {@code finishAttempt} arguments instead (audit M-27).
   */
  private void stubAttempt(String destinationUrl) {
    when(deliveryStore.find(projectId, deliveryId))
        .thenReturn(Optional.of(pendingDelivery(destinationUrl)));
    stubPreflightAndStart();
    when(deliveryStore.finishAttempt(
            any(), any(), any(), any(), any(), any(), anyLong(), any(), any()))
        .thenReturn(true);
  }

  /** Body, secret and signature are available and the attempt starts. */
  private void stubPreflightAndStart() {
    stubPreflight();
    when(deliveryStore.startAttempt(projectId, deliveryId, leaseToken, ATTEMPT_BUDGET))
        .thenReturn(new AttemptStart.Started(startedAttempt()));
  }

  /** The frozen body, the signing secret and the signature, everything before the start. */
  private void stubPreflight() {
    when(fanoutStore.find(projectId, eventId)).thenReturn(Optional.of(snapshot()));
    when(endpointService.getSigningSecret(endpointId, projectId)).thenReturn(SECRET);
    when(signer.sign(any(UUID.class), any(Long.class), any(byte[].class), any(String.class)))
        .thenReturn("v1,sig");
  }

  private void stubTransportFailure(Throwable cause) throws TransportException {
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenThrow(new TransportException("Send failed", cause));
  }

  private SsrfSafeWebhookTransport stubDnsFailure(UnknownHostException failure)
      throws TransportException {
    DnsResolver resolver =
        host -> {
          throw failure;
        };
    var actualTransport =
        new SsrfSafeWebhookTransport(
            new DefaultSsrfUrlValidator(resolver),
            resolver,
            new PublicInternetAddressPolicy(),
            new WebhookTransportProperties(null, null, null, 0, 0, 0),
            new DefaultSslBundleRegistry());
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenAnswer(call ->
            actualTransport.send(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
    return actualTransport;
  }

  private void assertPermanentFailure(String expectedErrorCode) {
    worker.process(projectId, deliveryId, leaseToken);

    var outcome = ArgumentCaptor.forClass(AttemptOutcome.class);
    var httpStatus = ArgumentCaptor.forClass(Integer.class);
    var errorCode = ArgumentCaptor.forClass(String.class);
    var retryAt = ArgumentCaptor.forClass(Instant.class);
    verify(deliveryStore)
        .finishAttempt(
            eq(projectId),
            eq(deliveryId),
            eq(leaseToken),
            eq(attemptId),
            outcome.capture(),
            httpStatus.capture(),
            anyLong(),
            errorCode.capture(),
            retryAt.capture());
    assertThat(outcome.getValue()).isEqualTo(AttemptOutcome.PERMANENT_FAILURE);
    assertThat(httpStatus.getValue()).isNull();
    assertThat(errorCode.getValue()).isEqualTo(expectedErrorCode);
    assertThat(retryAt.getValue()).isNull();
    verifyNoInteractions(retryScheduler);
  }

  private void assertRetryableFailure(String expectedErrorCode) {
    Instant retryAt = Instant.now().plusSeconds(10);
    when(retryScheduler.nextAttemptAt(eq(1), isNull(), any(Instant.class), eq(cycleDeadline)))
        .thenReturn(retryAt);

    long startedNanos = System.nanoTime();
    worker.process(projectId, deliveryId, leaseToken);
    long elapsedMs = Duration.ofNanos(System.nanoTime() - startedNanos).toMillis();

    var duration = ArgumentCaptor.forClass(Long.class);
    verify(deliveryStore)
        .finishAttempt(
            eq(projectId),
            eq(deliveryId),
            eq(leaseToken),
            eq(attemptId),
            eq(AttemptOutcome.RETRYABLE_FAILURE),
            isNull(),
            duration.capture(),
            eq(expectedErrorCode),
            eq(retryAt));
    assertThat(duration.getValue()).isBetween(0L, elapsedMs);
  }

  private Delivery pendingDelivery() {
    return pendingDelivery("https://8.8.8.8/hook");
  }

  private Delivery pendingDelivery(String destinationUrl) {
    return pendingDelivery(destinationUrl, 0, 0, 0);
  }

  /**
   * A claimed delivery with the given lifetime and cycle counters, due under {@code cycleDeadline}.
   */
  private Delivery pendingDelivery(
      String destinationUrl, int attemptCount, int cycleNumber, int cycleAttemptCount) {
    return pendingDelivery(
        destinationUrl, attemptCount, cycleNumber, cycleAttemptCount, cycleDeadline);
  }

  /** A claimed delivery with the given counters and cycle deadline. */
  private Delivery pendingDelivery(
      String destinationUrl,
      int attemptCount,
      int cycleNumber,
      int cycleAttemptCount,
      Instant deliveryCycleDeadline) {
    return Delivery.builder()
        .id(deliveryId)
        .projectId(projectId)
        .eventId(eventId)
        .endpointId(endpointId)
        .destinationUrl(destinationUrl)
        .status(DeliveryStatus.PENDING)
        .attemptCount(attemptCount)
        .cycleNumber(cycleNumber)
        .cycleAttemptCount(cycleAttemptCount)
        .nextAttemptAt(Instant.now())
        .leaseOwner("worker")
        .leaseToken(leaseToken)
        .leaseExpiresAt(Instant.now().plusSeconds(60))
        .cycleStartedAt(Instant.now())
        .cycleDeadline(deliveryCycleDeadline)
        .policyVersion("v1")
        .maxAttempts(8)
        .terminalAt(null)
        .lastErrorCode(null)
        .createdAt(Instant.now())
        .updatedAt(Instant.now())
        .build();
  }

  private DeliveryAttempt startedAttempt() {
    return startedAttempt(1, 0);
  }

  private DeliveryAttempt startedAttempt(int attemptNumber, int cycleNumber) {
    return DeliveryAttempt.builder()
        .id(attemptId)
        .projectId(projectId)
        .deliveryId(deliveryId)
        .attemptNumber(attemptNumber)
        .cycleNumber(cycleNumber)
        .leaseToken(leaseToken)
        .startedAt(Instant.now())
        .completedAt(null)
        .outcome(AttemptOutcome.STARTED)
        .httpStatus(null)
        .durationMs(null)
        .errorCode(null)
        .build();
  }

  private FanoutSnapshot snapshot() {
    return new FanoutSnapshot(projectId, eventId, Instant.now(), 1, "v1", new byte[] {1});
  }
}
