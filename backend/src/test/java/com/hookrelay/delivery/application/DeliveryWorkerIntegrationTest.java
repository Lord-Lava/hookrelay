package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.domain.FanoutSnapshot;
import com.hookrelay.delivery.repository.AbstractDeliveryIntegrationTest;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.delivery.signing.WebhookSigner;
import com.hookrelay.delivery.transport.TransportException;
import com.hookrelay.delivery.transport.TransportResult;
import com.hookrelay.delivery.transport.WebhookTransport;
import com.hookrelay.delivery.transport.WebhookTransportProperties;
import com.hookrelay.endpoint.application.EndpointNotFoundException;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.security.SigningUnavailableException;
import com.hookrelay.testsupport.time.Poll;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.event.KeyValuePair;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.boot.autoconfigure.task.TaskSchedulingProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class DeliveryWorkerIntegrationTest extends AbstractDeliveryIntegrationTest {

  private final FanoutStore fanoutStore = mock(FanoutStore.class);
  private final EndpointService endpointService = mock(EndpointService.class);
  private final WebhookSigner signer = mock(WebhookSigner.class);
  private final WebhookTransport transport = mock(WebhookTransport.class);
  private SimpleMeterRegistry meters;

  @BeforeEach
  protected void setUp() {
    reset(fanoutStore, endpointService, signer, transport);
    meters = new SimpleMeterRegistry();
    super.setUp();
    jdbc.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,signing_secret_key_version,enabled)
        VALUES (?,?,'https://8.8.8.8/hook','synthetic-ciphertext',?,'v1',true)
        """,
        endpoint,
        project,
        new byte[12]);
  }

  @Test
  void givenHttp500ThenHttp200_whenProcess_thenRetriesAndDelivers() throws Exception {
    Delivery d = createDeliveryAndClaim();
    whenFanout(d.eventId());
    whenSecret();
    whenSigner(d.id());

    DeliveryWorker worker = newWorker();
    Instant retryAt = Instant.now().plusSeconds(60);
    when(transport.send(any(String.class), any(byte[].class), any(Map.class)))
        .thenReturn(
            new TransportResult(
                500,
                null,
                Instant.now(),
                AttemptOutcome.RETRYABLE_FAILURE,
                50L,
                "HTTP_5XX",
                retryAt));
    DeliveryStatus first = worker.process(project, d.id(), d.leaseToken());
    assertThat(first).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);

    // Simulate time passing so the scheduled retry is due; then re-claim.
    jdbc.update(
        "UPDATE deliveries SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE project_id=? AND id=?",
        project,
        d.id());
    Delivery d2 =
        deliveries
            .claim(project, d.id(), "integration-worker", Duration.ofSeconds(60))
            .orElseThrow();
    when(transport.send(any(String.class), any(byte[].class), any(Map.class)))
        .thenReturn(
            new TransportResult(
                200, null, Instant.now(), AttemptOutcome.SUCCEEDED, 40L, null, null));
    DeliveryStatus second = worker.process(project, d2.id(), d2.leaseToken());
    assertThat(second).isEqualTo(DeliveryStatus.DELIVERED);

    assertThat(deliveries.find(project, d.id()).orElseThrow().status())
        .isEqualTo(DeliveryStatus.DELIVERED);
    assertThat(deliveries.attempts(project, d.id(), 100, 0)).hasSize(2);
    assertThat(deliveries.attempts(project, d.id(), 100, 0).get(0).outcome())
        .isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
    assertThat(deliveries.attempts(project, d.id(), 100, 0).get(1).outcome())
        .isEqualTo(AttemptOutcome.SUCCEEDED);
  }

  @Test
  void givenHttp429ThenHttp200_whenProcess_thenRetriesAndDelivers() throws Exception {
    Delivery d = createDeliveryAndClaim();
    whenFanout(d.eventId());
    whenSecret();
    whenSigner(d.id());

    DeliveryWorker worker = newWorker();
    Instant retryAfter = Instant.now().plusSeconds(60);
    when(transport.send(any(String.class), any(byte[].class), any(Map.class)))
        .thenReturn(
            new TransportResult(
                429,
                null,
                Instant.now(),
                AttemptOutcome.RETRYABLE_FAILURE,
                30L,
                "HTTP_429",
                retryAfter));
    DeliveryStatus first = worker.process(project, d.id(), d.leaseToken());
    assertThat(first).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);

    // Simulate time passing so the scheduled retry is due; then re-claim.
    jdbc.update(
        "UPDATE deliveries SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE project_id=? AND id=?",
        project,
        d.id());
    Delivery d2 =
        deliveries
            .claim(project, d.id(), "integration-worker", Duration.ofSeconds(60))
            .orElseThrow();
    when(transport.send(any(String.class), any(byte[].class), any(Map.class)))
        .thenReturn(
            new TransportResult(
                200, null, Instant.now(), AttemptOutcome.SUCCEEDED, 40L, null, null));
    DeliveryStatus second = worker.process(project, d2.id(), d2.leaseToken());
    assertThat(second).isEqualTo(DeliveryStatus.DELIVERED);

    assertThat(deliveries.find(project, d.id()).orElseThrow().status())
        .isEqualTo(DeliveryStatus.DELIVERED);
    assertThat(deliveries.attempts(project, d.id(), 100, 0)).hasSize(2);
  }

  @Test
  void givenHttp400_whenProcess_thenDeadLettered() throws Exception {
    Delivery d = createDeliveryAndClaim();
    whenFanout(d.eventId());
    whenSecret();
    whenSigner(d.id());

    DeliveryWorker worker = newWorker();
    when(transport.send(any(String.class), any(byte[].class), any(Map.class)))
        .thenReturn(
            new TransportResult(
                400, null, Instant.now(), AttemptOutcome.PERMANENT_FAILURE, 20L, "HTTP_4XX", null));
    DeliveryStatus result = worker.process(project, d.id(), d.leaseToken());
    assertThat(result).isEqualTo(DeliveryStatus.DEAD_LETTERED);

    var dead = deliveries.find(project, d.id()).orElseThrow();
    assertThat(dead.status()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(dead.lastErrorCode()).isEqualTo("HTTP_4XX");
    assertThat(dead.terminalAt()).isNotNull();
    assertThat(deliveries.attempts(project, d.id(), 100, 0)).hasSize(1);
    assertThat(deliveries.attempts(project, d.id(), 100, 0).getFirst().outcome())
        .isEqualTo(AttemptOutcome.PERMANENT_FAILURE);
    assertThat(deliveries.attempts(project, d.id(), 100, 0).getFirst().httpStatus()).isEqualTo(400);
  }

  @Test
  void givenNetworkTimeout_whenProcess_thenRetryScheduled() throws Exception {
    Delivery d = createDeliveryAndClaim();
    whenFanout(d.eventId());
    whenSecret();
    whenSigner(d.id());

    DeliveryWorker worker = newWorker();
    IOException cause = new IOException("connect timed out");
    when(transport.send(any(String.class), any(byte[].class), any(Map.class)))
        .thenThrow(new TransportException("IO", cause));
    DeliveryStatus result = worker.process(project, d.id(), d.leaseToken());
    assertThat(result).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);

    var scheduled = deliveries.find(project, d.id()).orElseThrow();
    assertThat(scheduled.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(scheduled.nextAttemptAt()).isNotNull();
    assertThat(deliveries.attempts(project, d.id(), 100, 0).getFirst().outcome())
        .isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
    verify(transport).send(any(), any(), any());
  }

  @Test
  void givenTransientDnsFailure_whenProcess_thenRetryScheduledNotDeadLettered() throws Exception {
    // Given: an uncategorized failure, so the worker classifies it; the JDK reports SERVFAIL
    // with the same UnknownHostException it uses for NXDOMAIN.
    Delivery claimed = createDeliveryAndClaim();
    whenFanout(claimed.eventId());
    whenSecret();
    whenSigner(claimed.id());
    DeliveryWorker worker = newWorker();
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenThrow(new TransportException("Send failed", new UnknownHostException("servfail")));
    Instant before = Instant.now();

    // When
    DeliveryStatus result = worker.process(project, claimed.id(), claimed.leaseToken());

    // Then
    assertThat(result).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    Delivery scheduled = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(scheduled.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(scheduled.nextAttemptAt()).isNotNull().isAfter(before);
    assertThat(scheduled.terminalAt()).isNull();
    assertThat(scheduled.lastErrorCode()).isEqualTo("DNS_FAILURE");
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0))
        .singleElement()
        .satisfies(attempt -> {
          assertThat(attempt.outcome()).isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
          assertThat(attempt.errorCode()).isEqualTo("DNS_FAILURE");
          assertThat(attempt.httpStatus()).isNull();
        });
    assertThat(
            jdbc.queryForObject(
                "SELECT last_error_code FROM deliveries WHERE project_id=? AND id=?",
                String.class,
                project,
                claimed.id()))
        .isEqualTo("DNS_FAILURE");
  }

  // ==================== METRICS TESTS (R6.1) ====================

  @Test
  void givenHttp500_whenProcess_thenAttemptCounterAndDurationRecorded() throws Exception {
    // Given: the receiver answers 500 after 50 ms
    Delivery claimed = createDeliveryAndClaim();
    whenFanout(claimed.eventId());
    whenSecret();
    whenSigner(claimed.id());
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                500, null, Instant.now(), AttemptOutcome.RETRYABLE_FAILURE, 50L, "HTTP_5XX", null));

    // When
    DeliveryStatus status = newWorker().process(project, claimed.id(), claimed.leaseToken());

    // Then: one attempt with bounded tags, its duration, and one retry; nothing terminal
    assertThat(status).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(attempts("RETRYABLE_FAILURE", "5xx", "HTTP_5XX")).isEqualTo(1.0);
    Timer duration =
        meters
            .find("hookrelay.delivery.attempt.duration")
            .tag("outcome", "RETRYABLE_FAILURE")
            .timer();
    assertThat(duration).isNotNull();
    assertThat(duration.count()).isEqualTo(1);
    assertThat(duration.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(50.0);
    assertThat(counter("hookrelay.delivery.retries", "error_code", "HTTP_5XX")).isEqualTo(1.0);
    assertThat(meters.find("hookrelay.delivery.terminal").counters()).isEmpty();
  }

  @Test
  void givenHttp400_whenProcess_thenTerminalDeadLetteredCounted() throws Exception {
    // Given: the receiver answers 400, a permanent failure
    Delivery claimed = createDeliveryAndClaim();
    whenFanout(claimed.eventId());
    whenSecret();
    whenSigner(claimed.id());
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                400, null, Instant.now(), AttemptOutcome.PERMANENT_FAILURE, 20L, "HTTP_4XX", null));

    // When
    DeliveryStatus status = newWorker().process(project, claimed.id(), claimed.leaseToken());

    // Then: the dead letter is counted with the attempt's code as its reason, and no retry
    assertThat(status).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(terminal("DEAD_LETTERED", "HTTP_4XX")).isEqualTo(1.0);
    assertThat(attempts("PERMANENT_FAILURE", "4xx", "HTTP_4XX")).isEqualTo(1.0);
    assertThat(meters.find("hookrelay.delivery.retries").counters()).isEmpty();
  }

  @ParameterizedTest(name = "HTTP {0} {1} {2} -> status_class {3}, error_code {4}")
  @CsvSource({
    "200, SUCCEEDED, , 2xx, none",
    "302, PERMANENT_FAILURE, HTTP_3XX, 3xx, HTTP_3XX",
    "429, RETRYABLE_FAILURE, HTTP_429, 4xx, HTTP_429",
    "503, RETRYABLE_FAILURE, HTTP_5XX, 5xx, HTTP_5XX"
  })
  void givenTransportResult_whenProcess_thenAttemptTaggedWithBoundedStatusClassAndErrorCode(
      int httpStatus,
      AttemptOutcome outcome,
      String errorCode,
      String expectedStatusClass,
      String expectedErrorCode)
      throws Exception {
    // Given
    Delivery claimed = createDeliveryAndClaim();
    whenFanout(claimed.eventId());
    whenSecret();
    whenSigner(claimed.id());
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(httpStatus, null, Instant.now(), outcome, 10L, errorCode, null));

    // When
    newWorker().process(project, claimed.id(), claimed.leaseToken());

    // Then
    assertThat(attempts(outcome.name(), expectedStatusClass, expectedErrorCode)).isEqualTo(1.0);
  }

  @Test
  void givenHttp200_whenProcess_thenDeliveredTerminalCountedWithReasonNone() throws Exception {
    // Given
    Delivery claimed = createDeliveryAndClaim();
    whenFanout(claimed.eventId());
    whenSecret();
    whenSigner(claimed.id());
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                200, null, Instant.now(), AttemptOutcome.SUCCEEDED, 5L, null, null));

    // When
    DeliveryStatus status = newWorker().process(project, claimed.id(), claimed.leaseToken());

    // Then
    assertThat(status).isEqualTo(DeliveryStatus.DELIVERED);
    assertThat(terminal("DELIVERED", "none")).isEqualTo(1.0);
  }

  @Test
  void givenTransportFailureWithoutResponse_whenProcess_thenStatusClassNoneAndCategoryCode()
      throws Exception {
    // Given: DNS fails before any response
    Delivery claimed = createDeliveryAndClaim();
    whenFanout(claimed.eventId());
    whenSecret();
    whenSigner(claimed.id());
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenThrow(new TransportException("Send failed", new UnknownHostException("nxdomain")));

    // When
    newWorker().process(project, claimed.id(), claimed.leaseToken());

    // Then
    assertThat(attempts("RETRYABLE_FAILURE", "none", "DNS_FAILURE")).isEqualTo(1.0);
    assertThat(counter("hookrelay.delivery.retries", "error_code", "DNS_FAILURE")).isEqualTo(1.0);
  }

  @Test
  void givenLeaseTakenOverDuringAttempt_whenProcess_thenFinishFencedCountedAndNothingTerminal()
      throws Exception {
    // Given: while the request is in flight, the claim's lease token changes (lease recovery and
    // another worker's claim), so the finish is fenced
    Delivery claimed = createDeliveryAndClaim();
    whenFanout(claimed.eventId());
    whenSecret();
    whenSigner(claimed.id());
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenAnswer(invocation -> {
          jdbc.update(
              "UPDATE deliveries SET lease_token=gen_random_uuid() WHERE project_id=? AND id=?",
              project,
              claimed.id());
          return new TransportResult(
              200, null, Instant.now(), AttemptOutcome.SUCCEEDED, 5L, null, null);
        });

    // When
    DeliveryStatus status = newWorker().process(project, claimed.id(), claimed.leaseToken());

    // Then: the attempt happened and is counted; the stale finish is counted as fenced
    assertThat(status).isNull();
    assertThat(attempts("SUCCEEDED", "2xx", "none")).isEqualTo(1.0);
    assertThat(counter("hookrelay.delivery.fenced", "operation", "finish_attempt")).isEqualTo(1.0);
    assertThat(meters.find("hookrelay.delivery.terminal").counters()).isEmpty();
  }

  // ==================== LOGGING TESTS ====================

  @Test
  void
      givenClaimedDelivery_whenProcessedThroughDispatcherTask_thenLogEventsCarryDeliveryIdProjectIdAndAttempt()
          throws Exception {
    // Given: a due delivery, claimed by the dispatcher and run on its single worker thread
    UUID deliveryId = seedDueDelivery();
    whenFanout(event);
    whenSecret();
    whenSigner(deliveryId);
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                200, null, Instant.now(), AttemptOutcome.SUCCEEDED, 12L, null, null));
    ListAppender<ILoggingEvent> logs = captureWorkerLogs();
    try (ThreadPoolExecutor workers = singleWorkerThread()) {
      // When
      runThroughDispatcher(workers, deliveryId);

      // Then: the attempt's lines carry the task's identifiers and the started attempt's number
      ILoggingEvent finished = only(logs, "Delivery attempt finished");
      Map<String, String> mdc = finished.getMDCPropertyMap();
      assertThat(mdc)
          .containsEntry("deliveryId", deliveryId.toString())
          .containsEntry("projectId", project.toString())
          .containsEntry("eventId", event.toString())
          .containsEntry("endpointId", endpoint.toString())
          .containsEntry("attempt", "1")
          .containsEntry("cycle", "0");
      assertThat(finished.getThreadName()).startsWith("logging-test-worker");
      assertThat(keyValues(finished))
          .containsEntry("outcome", "SUCCEEDED")
          .containsEntry("httpStatus", 200)
          .containsEntry("durationMs", 12L)
          .containsEntry("status", "DELIVERED");
      assertThat(finished.getFormattedMessage() + keyValues(finished) + mdc)
          .doesNotContain("8.8.8.8")
          .doesNotContain("whsec_");
    } finally {
      releaseWorkerLogs(logs);
    }
  }

  @Test
  void givenCompletedTask_whenProbeRunsOnSameThread_thenMdcIsEmpty() throws Exception {
    // Given: a task whose transport leaves a stray MDC entry behind, as a careless library might
    UUID deliveryId = seedDueDelivery();
    whenFanout(event);
    whenSecret();
    whenSigner(deliveryId);
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenAnswer(invocation -> {
          MDC.put("stray", "left-by-transport");
          return new TransportResult(
              200, null, Instant.now(), AttemptOutcome.SUCCEEDED, 5L, null, null);
        });
    try (ThreadPoolExecutor workers = singleWorkerThread()) {
      runThroughDispatcher(workers, deliveryId);

      // When: the next task on the same pooled thread reads its MDC
      Map<String, String> next = workers.submit(MDC::getCopyOfContextMap).get(10, TimeUnit.SECONDS);

      // Then: nothing of the previous task is left
      assertThat(next).isNullOrEmpty();
      // The probe's future completes inside the task; the pool counts the task only after it.
      Poll.until(
          Duration.ofSeconds(10),
          "both tasks counted as completed",
          () -> workers.getCompletedTaskCount() == 2);
    }
  }

  @Test
  void givenStaleLease_whenFinishAttemptRejected_thenWarningLogged() throws Exception {
    // Given: the claim's lease token changes while the request is in flight
    Delivery claimed = createDeliveryAndClaim();
    whenFanout(claimed.eventId());
    whenSecret();
    whenSigner(claimed.id());
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenAnswer(invocation -> {
          jdbc.update(
              "UPDATE deliveries SET lease_token=gen_random_uuid() WHERE project_id=? AND id=?",
              project,
              claimed.id());
          return new TransportResult(
              200, null, Instant.now(), AttemptOutcome.SUCCEEDED, 5L, null, null);
        });
    ListAppender<ILoggingEvent> logs = captureWorkerLogs();
    try {
      // When
      DeliveryStatus status = newWorker().process(project, claimed.id(), claimed.leaseToken());

      // Then: one WARN names the fenced result; no "finished" line claims it was stored
      assertThat(status).isNull();
      ILoggingEvent warning =
          only(logs, "Attempt result rejected by fencing; remote call may have succeeded");
      assertThat(warning.getLevel()).isEqualTo(Level.WARN);
      assertThat(keyValues(warning))
          .containsEntry("outcome", "SUCCEEDED")
          .containsEntry("httpStatus", 200);
      assertThat(warning.getMDCPropertyMap()).containsEntry("attempt", "1");
      assertThat(messages(logs)).doesNotContain("Delivery attempt finished");
    } finally {
      releaseWorkerLogs(logs);
    }
    assertThat(MDC.get("attempt")).as("attempt scope closed").isNull();
  }

  // ==================== RETRY POLICY TESTS ====================

  @Test
  void
      givenReplayedCycleWithLifetimeAttempts_whenRetryableFailure_thenBackoffUsesCycleAttemptNumber()
          throws Exception {
    // Given: a replayed delivery, 10 attempts overall, none yet in its cycle 1 (audit M-08)
    Delivery claimed = createReplayedDeliveryAndClaim(Duration.ofHours(24));
    whenFanout(claimed.eventId());
    whenSecret();
    whenSigner(claimed.id());
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                503, null, Instant.now(), AttemptOutcome.RETRYABLE_FAILURE, 25L, "HTTP_5XX", null));
    DeliveryWorker worker = newWorker();
    Instant before = Instant.now().truncatedTo(ChronoUnit.MICROS);

    // When
    DeliveryStatus result = worker.process(project, claimed.id(), claimed.leaseToken());

    // Then: attempt 1 of the cycle waits step 1 (10 s +/- 50 %), not step 11 of the lifetime
    Instant after = Instant.now();
    assertThat(result).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    Delivery scheduled = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(scheduled.nextAttemptAt()).isBetween(before.plusSeconds(5), after.plusSeconds(15));
    assertThat(scheduled.lastErrorCode()).isEqualTo("HTTP_5XX");
    assertThat(scheduled.attemptCount()).isEqualTo(11);
    assertThat(scheduled.cycleAttemptCount()).isEqualTo(1);
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0))
        .singleElement()
        .satisfies(attempt -> {
          assertThat(attempt.attemptNumber()).isEqualTo(11);
          assertThat(attempt.cycleNumber()).isEqualTo(1);
          assertThat(attempt.errorCode()).isEqualTo("HTTP_5XX");
        });
  }

  @Test
  void
      givenCycleDeadlineThirtySecondsAway_whenRetryableFailure_thenDeadLetteredWithRetryHorizonExpired()
          throws Exception {
    // Given: less time left in the cycle than the 60 s deadline margin
    Delivery claimed = createDeliveryAndClaim();
    moveCycleDeadline(claimed.id(), "30 seconds");
    whenFanout(claimed.eventId());
    whenSecret();
    whenSigner(claimed.id());
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                503, null, Instant.now(), AttemptOutcome.RETRYABLE_FAILURE, 25L, "HTTP_5XX", null));
    DeliveryWorker worker = newWorker();

    // When
    DeliveryStatus result = worker.process(project, claimed.id(), claimed.leaseToken());

    // Then: no retry fits before the deadline, so the horizon is the reason, not the attempt code
    assertThat(result).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    Delivery dead = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(dead.lastErrorCode()).isEqualTo("RETRY_HORIZON_EXPIRED");
    assertThat(dead.nextAttemptAt()).isNull();
    assertThat(dead.terminalAt()).isNotNull();
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0))
        .singleElement()
        .satisfies(attempt -> {
          assertThat(attempt.outcome()).isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
          assertThat(attempt.errorCode()).isEqualTo("HTTP_5XX");
          assertThat(attempt.httpStatus()).isEqualTo(503);
        });
    assertThat(deliveries.cycles(project, claimed.id(), 100, 0).getFirst().terminalStatus())
        .isEqualTo(DeliveryStatus.DEAD_LETTERED);
  }

  @Test
  void givenRetryAfter1800OnStep1_whenWorkerFinishes_thenDueWithinOneSecondAfterIt()
      throws Exception {
    // Given: the receiver asks for 30 minutes, far above step 1's jitter range and below the
    // one-hour max-retry-after, so neither the jitter nor the cap decides the due time
    Delivery claimed = createDeliveryAndClaim();
    whenFanout(claimed.eventId());
    whenSecret();
    whenSigner(claimed.id());
    Instant retryAfter = Instant.now().plusSeconds(1800);
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                429,
                null,
                Instant.now(),
                AttemptOutcome.RETRYABLE_FAILURE,
                25L,
                "HTTP_429",
                retryAfter));
    DeliveryWorker worker = newWorker();

    // When
    DeliveryStatus result = worker.process(project, claimed.id(), claimed.leaseToken());

    // Then: the worker reads its clock after retryAfter was fixed and rounds the time left up to
    // whole seconds, so the retry is due never before the receiver's instant (R9.1-D2) and less
    // than one second after it, however long the worker took to read its clock
    assertThat(result).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    Delivery scheduled = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(scheduled.nextAttemptAt())
        .isAfterOrEqualTo(retryAfter)
        .isBefore(retryAfter.plusSeconds(1));
    assertThat(scheduled.lastErrorCode()).isEqualTo("HTTP_429");
  }

  // ==================== LEASE BUDGET TESTS ====================

  @ParameterizedTest(name = "{0} s of the lease left")
  @ValueSource(ints = {10, 20})
  void givenLessLeaseLeftThanTheAttemptBudget_whenProcess_thenNothingSentAndClaimHandedBackUnspent(
      int secondsLeft) throws Exception {
    // Given: preparation was slow, so the claim has less of its lease left than the longest
    // attempt needs (connect 3 s + handshake 3 s + total 10 s + 5 s margin = 21 s by default)
    Delivery d = createDeliveryAndClaim();
    whenFanout(d.eventId());
    whenSecret();
    whenSigner(d.id());
    jdbc.update(
        "UPDATE deliveries SET lease_expires_at=clock_timestamp()+?*interval '1 second' WHERE project_id=? AND id=?",
        secondsLeft,
        project,
        d.id());
    Instant before = databaseNow();

    // When
    DeliveryStatus status = newWorker().process(project, d.id(), d.leaseToken());

    // Then: no request was sent, so it cannot outlive the lease and be sent again by recovery; the
    // claim is due again after the 5 s hand-back delay with LEASE_BUDGET_EXHAUSTED, no attempt was
    // consumed, and the hand-back was counted
    Instant after = databaseNow();
    verify(transport, never()).send(any(String.class), any(byte[].class), anyMap());
    assertThat(status).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    Delivery row = deliveries.find(project, d.id()).orElseThrow();
    assertThat(row.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(row.lastErrorCode()).isEqualTo("LEASE_BUDGET_EXHAUSTED");
    assertThat(row.attemptCount()).isZero();
    assertThat(row.cycleAttemptCount()).isZero();
    assertThat(row.leaseToken()).isNull();
    assertThat(row.leaseExpiresAt()).isNull();
    assertThat(row.nextAttemptAt())
        .isBetween(
            before.plus(DeliveryStore.LEASE_BUDGET_HAND_BACK_DELAY),
            after.plus(DeliveryStore.LEASE_BUDGET_HAND_BACK_DELAY));
    assertThat(deliveries.attempts(project, d.id(), 100, 0)).isEmpty();
    assertThat(leaseBudgetHandBacks()).isEqualTo(1.0);
    assertThat(deliveries.claim(project, d.id(), "integration-worker", Duration.ofSeconds(60)))
        .as("not claimable again before the hand-back delay")
        .isEmpty();
  }

  @Test
  void givenCycleDeadlineSoonerThanTheHandBackDelay_whenLeaseBudgetExhausted_thenDueAtTheDeadline()
      throws Exception {
    // Given: 10 s of the lease left (less than the 21 s budget) and the cycle deadline 2 s away
    Delivery d = createDeliveryAndClaim();
    whenFanout(d.eventId());
    whenSecret();
    whenSigner(d.id());
    moveCycleDeadline(d.id(), "2 seconds");
    jdbc.update(
        "UPDATE deliveries SET lease_expires_at=clock_timestamp()+interval '10 seconds' WHERE project_id=? AND id=?",
        project,
        d.id());

    // When
    newWorker().process(project, d.id(), d.leaseToken());

    // Then: the hand-back never schedules past the cycle deadline
    Delivery row = deliveries.find(project, d.id()).orElseThrow();
    assertThat(row.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(row.lastErrorCode()).isEqualTo("LEASE_BUDGET_EXHAUSTED");
    assertThat(row.nextAttemptAt()).isEqualTo(row.cycleDeadline());
    verify(transport, never()).send(any(String.class), any(byte[].class), anyMap());
  }

  @Test
  void givenMoreLeaseLeftThanTheAttemptBudget_whenProcess_thenAttemptSentAndRecorded()
      throws Exception {
    // Given: 25 s of the lease are left, more than the 21 s the longest attempt needs
    Delivery d = createDeliveryAndClaim();
    whenFanout(d.eventId());
    whenSecret();
    whenSigner(d.id());
    jdbc.update(
        "UPDATE deliveries SET lease_expires_at=clock_timestamp()+interval '25 seconds' WHERE project_id=? AND id=?",
        project,
        d.id());
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                200, null, Instant.now(), AttemptOutcome.SUCCEEDED, 40L, null, null));

    // When
    DeliveryStatus status = newWorker().process(project, d.id(), d.leaseToken());

    // Then
    assertThat(status).isEqualTo(DeliveryStatus.DELIVERED);
    assertThat(deliveries.attempts(project, d.id(), 100, 0))
        .singleElement()
        .satisfies(attempt -> assertThat(attempt.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED));
  }

  @Test
  void
      givenSmallestLeaseTheStartupInvariantsAccept_whenThreeClaimsProcessed_thenEveryWebhookIsSent()
          throws Exception {
    // Given: the default transport and pool settings with the smallest whole-second lease that
    // DeliveryTimingInvariants lets the dispatcher start with (CodeRabbit PR #26 review, issue 1:
    // at lease == attempt budget every claim was handed back and no webhook was ever sent)
    Duration lease = smallestAcceptedLease();
    assertThat(lease).as("21 s attempt budget + 8 s preparation margin").hasSeconds(29);
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                200, null, Instant.now(), AttemptOutcome.SUCCEEDED, 40L, null, null));
    whenSecret();
    DeliveryWorker worker = newWorker();

    // When: three consecutive deliveries are claimed with that lease and processed
    List<DeliveryStatus> statuses = new ArrayList<>();
    List<Integer> attempts = new ArrayList<>();
    for (int claim = 0; claim < 3; claim++) {
      if (claim > 0) {
        event = UUID.randomUUID();
        seedEvent(event, project);
      }
      Delivery d = createDeliveryAndClaim(lease);
      whenFanout(d.eventId());
      whenSigner(d.id());
      statuses.add(worker.process(project, d.id(), d.leaseToken()));
      attempts.add(deliveries.attempts(project, d.id(), 100, 0).size());
    }

    // Then: every attempt started and its webhook was sent
    assertThat(statuses)
        .as("statuses of three claims with a %s lease", lease)
        .containsExactly(
            DeliveryStatus.DELIVERED, DeliveryStatus.DELIVERED, DeliveryStatus.DELIVERED);
    assertThat(attempts).containsExactly(1, 1, 1);
    verify(transport, times(3)).send(any(String.class), any(byte[].class), anyMap());
  }

  /**
   * The smallest whole-second {@code lease-duration} {@link DeliveryTimingInvariants} accepts with
   * the default transport settings, the application.yml pool wait of 2 s, 16 workers and four
   * scheduler threads.
   */
  private static Duration smallestAcceptedLease() {
    TaskSchedulingProperties scheduling = new TaskSchedulingProperties();
    scheduling.getPool().setSize(4);
    for (int seconds = 1; seconds <= 300; seconds++) {
      Duration lease = Duration.ofSeconds(seconds);
      DeliveryTimingInvariants invariants =
          new DeliveryTimingInvariants(
              new DeliveryDispatcherProperties(
                  true, null, 16, lease, null, 0, 0, "node-1", 0, 0, null),
              new WebhookTransportProperties(null, null, null, 0, 0, 0, null, null),
              scheduling,
              Duration.ofSeconds(2));
      if (invariants.violations().isEmpty()) return lease;
    }
    throw new AssertionError("no lease up to 300 s is accepted");
  }

  // ==================== PREFLIGHT FAILURE TESTS ====================

  @Test
  void
      givenUndecryptableSigningSecret_whenProcess_thenClaimReleasedWithSigningUnavailableAndNoAttemptRow()
          throws Exception {
    // Given
    Delivery claimed = createDeliveryAndClaim();
    whenFanout(claimed.eventId());
    when(endpointService.getSigningSecret(endpoint, project))
        .thenThrow(new IllegalStateException("Unsupported key version: v9"));
    DeliveryWorker worker = newWorker();
    Instant before = Instant.now();

    // When
    DeliveryStatus result = worker.process(project, claimed.id(), claimed.leaseToken());

    // Then
    Instant after = Instant.now();
    assertThat(result).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    Delivery released = deliveries.find(project, claimed.id()).orElseThrow();
    assertReleasedWithoutAttempt(
        released, claimed, DeliveryStatus.RETRY_SCHEDULED, "SIGNING_UNAVAILABLE");
    assertThat(released.nextAttemptAt()).isBetween(before.plusSeconds(55), after.plusSeconds(65));
    assertThat(released.terminalAt()).isNull();
    verify(transport, never()).send(any(), any(), any());
    assertThat(preflightFailures("SIGNING_UNAVAILABLE")).isEqualTo(1.0);
  }

  @Test
  void givenSigningServiceUnavailable_whenProcess_thenClaimReleasedWithSigningUnavailable()
      throws Exception {
    // Given
    Delivery claimed = createDeliveryAndClaim();
    whenFanout(claimed.eventId());
    when(endpointService.getSigningSecret(endpoint, project))
        .thenThrow(new SigningUnavailableException());
    DeliveryWorker worker = newWorker();

    // When
    DeliveryStatus result = worker.process(project, claimed.id(), claimed.leaseToken());

    // Then
    assertThat(result).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertReleasedWithoutAttempt(
        deliveries.find(project, claimed.id()).orElseThrow(),
        claimed,
        DeliveryStatus.RETRY_SCHEDULED,
        "SIGNING_UNAVAILABLE");
    verify(transport, never()).send(any(), any(), any());
    assertThat(preflightFailures("SIGNING_UNAVAILABLE")).isEqualTo(1.0);
  }

  @Test
  void givenMissingFanoutBody_whenProcess_thenDeadLetteredWithFanoutBodyMissingWithoutAttempt()
      throws Exception {
    // Given
    Delivery claimed = createDeliveryAndClaim();
    when(fanoutStore.find(project, claimed.eventId())).thenReturn(Optional.empty());
    DeliveryWorker worker = newWorker();

    // When
    DeliveryStatus result = worker.process(project, claimed.id(), claimed.leaseToken());

    // Then
    assertThat(result).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    Delivery dead = deliveries.find(project, claimed.id()).orElseThrow();
    assertReleasedWithoutAttempt(
        dead, claimed, DeliveryStatus.DEAD_LETTERED, "FANOUT_BODY_MISSING");
    assertThat(dead.nextAttemptAt()).isNull();
    assertThat(dead.terminalAt()).isNotNull();
    var cycle = deliveries.cycles(project, claimed.id(), 100, 0).getFirst();
    assertThat(cycle.terminalStatus()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(cycle.terminalAt()).isNotNull();
    verify(transport, never()).send(any(), any(), any());
    assertThat(preflightFailures("FANOUT_BODY_MISSING")).isEqualTo(1.0);
    assertThat(terminal("DEAD_LETTERED", "FANOUT_BODY_MISSING")).isEqualTo(1.0);
  }

  @Test
  void
      givenPreflightFailureWithinSixtySecondsOfDeadline_whenProcess_thenDeadLetteredWithSigningUnavailable() {
    // Given
    Delivery claimed = createDeliveryAndClaim();
    jdbc.update(
        "UPDATE deliveries SET cycle_deadline=clock_timestamp()+interval '10 seconds' WHERE project_id=? AND id=?",
        project,
        claimed.id());
    jdbc.update(
        """
        UPDATE delivery_cycles SET deadline=clock_timestamp()+interval '10 seconds'
        WHERE project_id=? AND delivery_id=? AND cycle_number=0
        """,
        project,
        claimed.id());
    whenFanout(claimed.eventId());
    when(endpointService.getSigningSecret(endpoint, project))
        .thenThrow(new IllegalStateException("Failed to decrypt signing secret"));
    DeliveryWorker worker = newWorker();

    // When
    DeliveryStatus result = worker.process(project, claimed.id(), claimed.leaseToken());

    // Then
    assertThat(result).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    Delivery dead = deliveries.find(project, claimed.id()).orElseThrow();
    assertReleasedWithoutAttempt(
        dead, claimed, DeliveryStatus.DEAD_LETTERED, "SIGNING_UNAVAILABLE");
    assertThat(dead.nextAttemptAt()).isNull();
    assertThat(dead.terminalAt()).isNotNull();
    assertThat(deliveries.cycles(project, claimed.id(), 100, 0).getFirst().terminalStatus())
        .isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(preflightFailures("SIGNING_UNAVAILABLE")).isEqualTo(1.0);
  }

  @Test
  void givenUnexpectedPreflightException_whenProcess_thenClaimReleasedWithPreflightFailed()
      throws Exception {
    // Given
    Delivery claimed = createDeliveryAndClaim();
    whenFanout(claimed.eventId());
    when(endpointService.getSigningSecret(endpoint, project))
        .thenThrow(new EndpointNotFoundException("Endpoint not found: " + endpoint));
    DeliveryWorker worker = newWorker();

    // When
    DeliveryStatus result = worker.process(project, claimed.id(), claimed.leaseToken());

    // Then
    assertThat(result).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertReleasedWithoutAttempt(
        deliveries.find(project, claimed.id()).orElseThrow(),
        claimed,
        DeliveryStatus.RETRY_SCHEDULED,
        "PREFLIGHT_FAILED");
    verify(transport, never()).send(any(), any(), any());
    assertThat(preflightFailures("PREFLIGHT_FAILED")).isEqualTo(1.0);
  }

  @Test
  void
      givenDeletedEndpointSweepCommitsRightAfterPreflightRelease_whenProcess_thenWorkerCountsNoTerminal()
          throws Exception {
    // Given: the endpoint is deleted after the claim, so preflight fails and the claim is released
    // to RETRY_SCHEDULED; the deleted-endpoint sweep commits right after the release transaction,
    // before anything else the worker does
    Delivery claimed = createDeliveryAndClaim();
    whenFanout(claimed.eventId());
    when(endpointService.getSigningSecret(endpoint, project))
        .thenThrow(new EndpointNotFoundException("Endpoint not found: " + endpoint));
    jdbc.update(
        "UPDATE endpoints SET deleted_at=clock_timestamp() WHERE project_id=? AND id=?",
        project,
        endpoint);
    AtomicInteger swept = new AtomicInteger();
    DeliveryStore store = spy(deliveries);
    doAnswer(
            invocation -> {
              Object released = invocation.callRealMethod();
              TransactionSynchronizationManager.registerSynchronization(
                  new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                      swept.set(sweepDeletedEndpointsOnAnotherConnection());
                    }
                  });
              return released;
            })
        .when(store)
        .releasePreflightFailure(any(), any(), any(), any(), any());

    // When
    DeliveryStatus result = newWorker(store).process(project, claimed.id(), claimed.leaseToken());

    // Then: the sweep cancelled the row and is the only one to count that; the worker reports and
    // counts the row its own release left, which is not terminal
    assertThat(swept.get()).isEqualTo(1);
    Delivery cancelled = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(cancelled.status()).isEqualTo(DeliveryStatus.CANCELLED);
    assertThat(cancelled.lastErrorCode()).isEqualTo("ENDPOINT_DELETED");
    assertThat(meters.find("hookrelay.delivery.terminal").counters()).isEmpty();
    assertThat(result).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(preflightFailures("PREFLIGHT_FAILED")).isEqualTo(1.0);
  }

  @Test
  void givenReleasedPreflightFailure_whenDueAgainAndSecretFixed_thenDeliveredOnNextClaim()
      throws Exception {
    // Given
    Delivery claimed = createDeliveryAndClaim();
    whenFanout(claimed.eventId());
    when(endpointService.getSigningSecret(endpoint, project))
        .thenThrow(new IllegalStateException("Unsupported key version: v9"));
    DeliveryWorker worker = newWorker();
    assertThat(worker.process(project, claimed.id(), claimed.leaseToken()))
        .isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    jdbc.update(
        "UPDATE deliveries SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE project_id=? AND id=?",
        project,
        claimed.id());
    reset(endpointService);
    whenSecret();
    whenSigner(claimed.id());
    when(transport.send(any(String.class), any(byte[].class), anyMap()))
        .thenReturn(
            new TransportResult(
                200, null, Instant.now(), AttemptOutcome.SUCCEEDED, 40L, null, null));
    Delivery reclaimed =
        deliveries
            .claim(project, claimed.id(), "integration-worker", Duration.ofSeconds(60))
            .orElseThrow();

    // When
    DeliveryStatus result = worker.process(project, reclaimed.id(), reclaimed.leaseToken());

    // Then
    assertThat(result).isEqualTo(DeliveryStatus.DELIVERED);
    Delivery delivered = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(delivered.status()).isEqualTo(DeliveryStatus.DELIVERED);
    assertThat(delivered.lastErrorCode()).isNull();
    assertThat(delivered.attemptCount()).isEqualTo(1);
    var attempts = deliveries.attempts(project, claimed.id(), 100, 0);
    assertThat(attempts).hasSize(1);
    assertThat(attempts.getFirst().attemptNumber()).isEqualTo(1);
    assertThat(attempts.getFirst().outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
    assertThat(preflightFailures("SIGNING_UNAVAILABLE")).isEqualTo(1.0);
  }

  /**
   * Asserts the claim was released at once: the row left IN_PROGRESS with its lease columns
   * cleared, carries the preflight code, consumed no attempt, and can never be recovered as an
   * expired lease.
   */
  private void assertReleasedWithoutAttempt(
      Delivery released, Delivery claimed, DeliveryStatus expectedStatus, String expectedCode) {
    assertThat(released.status()).isEqualTo(expectedStatus);
    assertThat(released.lastErrorCode()).isEqualTo(expectedCode);
    assertThat(released.leaseOwner()).isNull();
    assertThat(released.leaseToken()).isNull();
    assertThat(released.leaseExpiresAt()).isNull();
    assertThat(released.attemptCount()).isEqualTo(claimed.attemptCount()).isZero();
    assertThat(released.cycleAttemptCount()).isEqualTo(claimed.cycleAttemptCount()).isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM delivery_attempts WHERE project_id=? AND delivery_id=?",
                Integer.class,
                project,
                claimed.id()))
        .isZero();
    assertThat(deliveries.recoverExpiredLeases(500).rows()).isZero();
    assertThat(deliveries.find(project, claimed.id()).orElseThrow().status())
        .isEqualTo(expectedStatus);
    assertThat(deliveries.recoverExpired(project, claimed.id(), claimed.leaseToken())).isFalse();
  }

  private double leaseBudgetHandBacks() {
    Counter counter = meters.find("hookrelay.delivery.lease_budget_exhausted").counter();
    return counter == null ? 0.0 : counter.count();
  }

  private double preflightFailures(String reason) {
    Counter counter =
        meters.find("hookrelay.delivery.preflight_failures").tag("reason", reason).counter();
    return counter == null ? 0.0 : counter.count();
  }

  private double attempts(String outcome, String statusClass, String errorCode) {
    Counter counter =
        meters
            .find("hookrelay.delivery.attempts")
            .tags("outcome", outcome, "status_class", statusClass, "error_code", errorCode)
            .counter();
    return counter == null ? 0.0 : counter.count();
  }

  private double terminal(String status, String reason) {
    Counter counter =
        meters
            .find("hookrelay.delivery.terminal")
            .tags("status", status, "reason", reason)
            .counter();
    return counter == null ? 0.0 : counter.count();
  }

  private double counter(String name, String tagKey, String tagValue) {
    Counter counter = meters.find(name).tag(tagKey, tagValue).counter();
    return counter == null ? 0.0 : counter.count();
  }

  /**
   * Seeds and claims a fresh cycle-0 delivery. It is due at the database clock, which the claim
   * compares against: a due time from the JVM clock made the claim miss when PostgreSQL's clock
   * lagged the JVM's by more than the few milliseconds the seed takes.
   */
  private Delivery createDeliveryAndClaim() {
    return createDeliveryAndClaim(Duration.ofSeconds(60));
  }

  /** {@link #createDeliveryAndClaim()} with a claim lease of {@code lease}. */
  private Delivery createDeliveryAndClaim(Duration lease) {
    UUID deliveryId = seedDueDelivery();
    var claimed = deliveries.claim(project, deliveryId, "integration-worker", lease);
    assertThat(claimed).isPresent();
    return claimed.orElseThrow();
  }

  /** Seeds a fresh cycle-0 delivery, due at the database clock and not claimed. */
  private UUID seedDueDelivery() {
    UUID deliveryId = UUID.randomUUID();
    Instant now = Instant.now();
    tx.executeWithoutResult(status -> {
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,
            cycle_deadline,policy_version,max_attempts)
          VALUES (?,?,?,?,'https://8.8.8.8/hook','PENDING',0,clock_timestamp(),0,0,?,?,'v1',8)
          """,
          deliveryId,
          project,
          event,
          endpoint,
          Timestamp.from(now),
          Timestamp.from(now.plus(Duration.ofHours(24))));
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,policy_version,max_attempts)
          VALUES (?,?,0,?,?,'v1',8)
          """,
          project,
          deliveryId,
          Timestamp.from(now),
          Timestamp.from(now.plus(Duration.ofHours(24))));
      // The claim locks the endpoint's dispatch control row; FanoutStore creates it with the
      // deliveries, so this raw seed creates it too.
      jdbc.update(
          """
          INSERT INTO endpoint_dispatch_controls(project_id,endpoint_id) VALUES (?,?)
          ON CONFLICT DO NOTHING
          """,
          project,
          endpoint);
    });
    return deliveryId;
  }

  /**
   * Seeds and claims a replayed delivery: cycle 0 dead-lettered after exhausting its budget of 10
   * attempts, cycle 1 just started by a replay with a budget of 8 and no attempt yet ({@code
   * attempt_count=10, cycle_number=1, cycle_attempt_count=0}) and its deadline {@code horizon}
   * ahead.
   */
  private Delivery createReplayedDeliveryAndClaim(Duration horizon) {
    UUID deliveryId = UUID.randomUUID();
    UUID apiKey = UUID.randomUUID();
    long horizonSeconds = horizon.toSeconds();
    tx.executeWithoutResult(status -> {
      jdbc.update(
          "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'replay',?,?)",
          apiKey,
          project,
          "r41" + apiKey.toString().substring(0, 8),
          "b".repeat(64));
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,
            cycle_deadline,policy_version,max_attempts)
          VALUES (?,?,?,?,'https://8.8.8.8/hook','PENDING',10,clock_timestamp(),1,0,
            clock_timestamp(),clock_timestamp() + ? * interval '1 second','v1',8)
          """,
          deliveryId,
          project,
          event,
          endpoint,
          horizonSeconds);
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts,terminal_status,terminal_at)
          VALUES (?,?,0,clock_timestamp()-interval '30 hours',clock_timestamp()-interval '6 hours',
            'v1',10,'DEAD_LETTERED',clock_timestamp()-interval '6 hours')
          """,
          project,
          deliveryId);
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts,replay_key,replay_fingerprint,actor_api_key_id,reason)
          VALUES (?,?,1,clock_timestamp(),clock_timestamp() + ? * interval '1 second','v1',8,?,?,?,
            'manual-replay')
          """,
          project,
          deliveryId,
          horizonSeconds,
          "replay-" + deliveryId,
          "c".repeat(64),
          apiKey);
      jdbc.update(
          """
          INSERT INTO endpoint_dispatch_controls(project_id,endpoint_id) VALUES (?,?)
          ON CONFLICT DO NOTHING
          """,
          project,
          endpoint);
    });
    return deliveries
        .claim(project, deliveryId, "integration-worker", Duration.ofSeconds(60))
        .orElseThrow();
  }

  /** Moves the cycle deadline of claimed cycle-0 delivery {@code id} to now plus {@code offset}. */
  private void moveCycleDeadline(UUID id, String offset) {
    tx.executeWithoutResult(status -> {
      jdbc.update(
          "UPDATE deliveries SET cycle_deadline=clock_timestamp()+?::interval WHERE project_id=? AND id=?",
          offset,
          project,
          id);
      jdbc.update(
          """
          UPDATE delivery_cycles SET deadline=clock_timestamp()+?::interval
          WHERE project_id=? AND delivery_id=? AND cycle_number=0
          """,
          offset,
          project,
          id);
    });
  }

  private void whenFanout(UUID eventId) {
    when(fanoutStore.find(project, eventId))
        .thenReturn(
            Optional.of(
                new FanoutSnapshot(
                    project,
                    eventId,
                    Instant.now(),
                    1,
                    "v1",
                    "{}".getBytes(StandardCharsets.UTF_8))));
  }

  private void whenSecret() {
    when(endpointService.getSigningSecret(endpoint, project))
        .thenReturn("whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=");
  }

  private void whenSigner(UUID deliveryId) {
    when(signer.sign(eq(deliveryId), any(Long.class), any(byte[].class), any(String.class)))
        .thenReturn("v1,sig");
  }

  /**
   * Runs the deleted-endpoint sweep on another thread, so on a connection of its own and outside
   * any transaction this thread has bound, and returns the number of deliveries it cancelled.
   */
  private int sweepDeletedEndpointsOnAnotherConnection() {
    return CompletableFuture.supplyAsync(
            () -> deliveries.cancelQueuedDeliveriesOfDeletedEndpoints(10))
        .orTimeout(10, TimeUnit.SECONDS)
        .join();
  }

  private Instant databaseNow() {
    return jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
  }

  /**
   * Claims {@code deliveryId} with a dispatcher whose worker pool is {@code workers} and waits
   * until the attempt has been stored and the worker returned.
   */
  private void runThroughDispatcher(ThreadPoolExecutor workers, UUID deliveryId) {
    DeliveryDispatcher dispatcher =
        new DeliveryDispatcher(
            deliveries,
            newWorker(),
            new DispatchControlService(),
            new Binder(
                    new MapConfigurationPropertySource(
                        Map.of("hookrelay.delivery.dispatcher.instance-id", "logging-node")))
                .bindOrCreate("hookrelay.delivery.dispatcher", DeliveryDispatcherProperties.class),
            workers,
            new LifecycleProperties(),
            meters);
    dispatcher.start();
    try {
      dispatcher.pollAndDispatch();
      Poll.until(
          Duration.ofSeconds(10),
          "attempt stored and worker returned",
          () ->
              dispatcher.inFlight() == 0
                  && deliveries.find(project, deliveryId).orElseThrow().status()
                      == DeliveryStatus.DELIVERED);
    } finally {
      dispatcher.stop();
    }
  }

  /** One named worker thread, so a probe can run on the very thread the attempt ran on. */
  private static ThreadPoolExecutor singleWorkerThread() {
    return new ThreadPoolExecutor(
        1,
        1,
        0,
        TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(1),
        Thread.ofPlatform().name("logging-test-worker-", 0).factory());
  }

  /**
   * Captures the {@link DeliveryWorker} logger's events, each prepared for deferred processing on
   * the logging thread, so its MDC and thread name are those of the worker, not of the reader.
   */
  private static ListAppender<ILoggingEvent> captureWorkerLogs() {
    ListAppender<ILoggingEvent> appender =
        new ListAppender<>() {
          @Override
          protected void append(ILoggingEvent loggingEvent) {
            loggingEvent.prepareForDeferredProcessing();
            super.append(loggingEvent);
          }
        };
    appender.start();
    ((Logger) LoggerFactory.getLogger(DeliveryWorker.class)).addAppender(appender);
    return appender;
  }

  private static void releaseWorkerLogs(ListAppender<ILoggingEvent> appender) {
    ((Logger) LoggerFactory.getLogger(DeliveryWorker.class)).detachAppender(appender);
    appender.stop();
  }

  private static ILoggingEvent only(ListAppender<ILoggingEvent> logs, String message) {
    List<ILoggingEvent> matching =
        logs.list.stream().filter(line -> message.equals(line.getMessage())).toList();
    assertThat(matching).as("lines \"%s\" in %s", message, messages(logs)).hasSize(1);
    return matching.getFirst();
  }

  private static List<String> messages(ListAppender<ILoggingEvent> logs) {
    return logs.list.stream().map(ILoggingEvent::getMessage).toList();
  }

  private static Map<String, Object> keyValues(ILoggingEvent loggingEvent) {
    Map<String, Object> pairs = new HashMap<>();
    if (loggingEvent.getKeyValuePairs() != null) {
      for (KeyValuePair pair : loggingEvent.getKeyValuePairs()) {
        pairs.put(pair.key, pair.value);
      }
    }
    return pairs;
  }

  private DeliveryWorker newWorker() {
    return newWorker(deliveries);
  }

  private DeliveryWorker newWorker(DeliveryStore store) {
    return new DeliveryWorker(
        store,
        fanoutStore,
        transport,
        signer,
        endpointService,
        retryScheduler,
        new DataSourceTransactionManager(source),
        meters,
        new WebhookTransportProperties(null, null, null, 0, 0, 0, null, null));
  }
}
