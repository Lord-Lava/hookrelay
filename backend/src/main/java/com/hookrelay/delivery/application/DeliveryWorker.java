package com.hookrelay.delivery.application;

import com.hookrelay.common.LogThrottle;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.AttemptStart;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryAttempt;
import com.hookrelay.delivery.domain.DeliveryErrorCodes;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.domain.FanoutSnapshot;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.delivery.signing.WebhookSigner;
import com.hookrelay.delivery.transport.TransportException;
import com.hookrelay.delivery.transport.TransportResult;
import com.hookrelay.delivery.transport.WebhookTransport;
import com.hookrelay.delivery.transport.WebhookTransportProperties;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.security.SigningUnavailableException;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Processes a single claimed delivery: preflight (load body and secret, sign), start attempt, send
 * via HTTPS transport, finalize attempt result. All work is performed within short database
 * transactions; no network I/O is held inside a transaction.
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "hookrelay.delivery.dispatcher.enabled", havingValue = "true")
public class DeliveryWorker {

  /** Bounded-tag counter of preflight failures; the {@code reason} tag is one of three codes. */
  static final String PREFLIGHT_FAILURES_METRIC = "hookrelay.delivery.preflight_failures";

  /** Signing secret undecryptable, signing unconfigured, or signing rejected the secret. */
  private static final String SIGNING_UNAVAILABLE = "SIGNING_UNAVAILABLE";

  /** The frozen fan-out body is missing; the delivery can never be sent. */
  private static final String FANOUT_BODY_MISSING = "FANOUT_BODY_MISSING";

  /** Any other preflight failure, such as an endpoint deleted after the claim. */
  private static final String PREFLIGHT_FAILED = "PREFLIGHT_FAILED";

  /** Delay before a claim released for a retryable preflight failure becomes due again. */
  private static final Duration PREFLIGHT_RETRY_DELAY = Duration.ofSeconds(60);

  /**
   * Counter of claims handed back with {@code LEASE_BUDGET_EXHAUSTED} (no tags): preparation left
   * less of the lease than the attempt budget. A rate above zero means preparation is slower than
   * the preparation margin of {@link DeliveryTimingInvariants}, usually a slow database or pool.
   */
  static final String LEASE_BUDGET_EXHAUSTED_METRIC = "hookrelay.delivery.lease_budget_exhausted";

  /** At most one WARN per interval for lease-budget hand-backs; the others are logged at DEBUG. */
  static final Duration HAND_BACK_WARN_INTERVAL = Duration.ofMinutes(1);

  private final DeliveryStore deliveryStore;
  private final FanoutStore fanoutStore;
  private final WebhookTransport transport;
  private final WebhookSigner signer;
  private final EndpointService endpointService;
  private final RetryScheduler retryScheduler;
  private final TransactionTemplate transactions;
  private final MeterRegistry metrics;

  /**
   * Lease an attempt needs left when it starts ({@link DeliveryTimingInvariants#attemptBudget}).
   */
  private final Duration attemptBudget;

  private final LogThrottle handBackWarnings =
      new LogThrottle(HAND_BACK_WARN_INTERVAL, System::nanoTime);

  public DeliveryWorker(
      DeliveryStore deliveryStore,
      FanoutStore fanoutStore,
      WebhookTransport transport,
      WebhookSigner signer,
      EndpointService endpointService,
      RetryScheduler retryScheduler,
      PlatformTransactionManager transactionManager,
      MeterRegistry metrics,
      WebhookTransportProperties transportProperties) {
    this.deliveryStore = deliveryStore;
    this.fanoutStore = fanoutStore;
    this.transport = transport;
    this.signer = signer;
    this.endpointService = endpointService;
    this.retryScheduler = retryScheduler;
    this.transactions = new TransactionTemplate(transactionManager);
    this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.transactions.setTimeout(10);
    this.metrics = metrics;
    this.attemptBudget = DeliveryTimingInvariants.attemptBudget(transportProperties);
  }

  /**
   * Processes one claimed delivery. Returns the delivery's current status after processing, or
   * {@code null} when the claim is no longer owned (or the row vanished).
   *
   * <p>Steps: (1) preflight: load the frozen body and signing secret and sign, (2) start attempt,
   * (3) send via HTTPS transport, (4) finalize attempt result. Each step commits independently;
   * network I/O is never inside a database transaction.
   *
   * <p>A preflight failure releases the claim at once through {@link
   * DeliveryStore#releasePreflightFailure} instead of holding the lease until recovery: a missing
   * frozen body dead-letters with {@code FANOUT_BODY_MISSING}; a signing failure reschedules after
   * 60 s with {@code SIGNING_UNAVAILABLE}; any other preflight exception reschedules with {@code
   * PREFLIGHT_FAILED}. The reschedule is clamped to the cycle deadline (dead-letter with the same
   * code). No attempt is consumed. Exceptions after {@code startAttempt} still propagate, because
   * an HTTP attempt may have been sent and lease recovery is the correct semantics there.
   *
   * <p>The attempt starts only while at least the attempt budget ({@code connect-timeout +
   * handshake-timeout + total-timeout + 5 s}) of the lease remains, judged by the database clock in
   * {@code startAttempt}. When slow preparation left less, the store hands the claim back with
   * {@code LEASE_BUDGET_EXHAUSTED}, due again {@code DeliveryStore.LEASE_BUDGET_HAND_BACK_DELAY} (5
   * s) later; no request is sent and no attempt is consumed, so an attempt can never outlive its
   * lease and be sent again by lease recovery. The startup rule {@code attempt budget + preparation
   * margin <= lease-duration} makes this rare; each hand-back increments {@value
   * #LEASE_BUDGET_EXHAUSTED_METRIC} and is logged at WARN at most once per minute (DEBUG
   * otherwise), and {@code process} returns {@code RETRY_SCHEDULED}.
   *
   * <p>A retryable result is rescheduled by {@link RetryScheduler} for the attempt's number within
   * the delivery's current cycle ({@code cycle_attempt_count + 1} of the preflight read), never its
   * lifetime attempt number, and against the cycle's persisted deadline (ADR-018, audit M-08). The
   * preflight read is stable while the lease is held: only the lease owner's {@code startAttempt}
   * changes the cycle counters, replay never touches an {@code IN_PROGRESS} row, and recovery would
   * fence this lease token.
   */
  public DeliveryStatus process(UUID projectId, UUID deliveryId, UUID leaseToken) {
    Optional<Delivery> found = deliveryStore.find(projectId, deliveryId);
    if (found.isEmpty()) {
      log.warn(
          "Delivery preflight skipped: delivery vanished; projectId={} deliveryId={}",
          projectId,
          deliveryId);
      return null;
    }
    Delivery delivery = found.get();
    int cycleAttemptNumber = delivery.cycleAttemptCount() + 1;

    // Preflight: load the frozen body and signing secret and sign before starting an attempt, so
    // unavailable preparation never consumes an attempt.
    Optional<FanoutSnapshot> snapshot;
    try {
      snapshot = fanoutStore.find(delivery.projectId(), delivery.eventId());
    } catch (RuntimeException e) {
      return releaseRetryable(delivery, leaseToken, PREFLIGHT_FAILED, e);
    }
    if (snapshot.isEmpty()) {
      // The body is frozen in the same transaction as the delivery row, so absence is data loss.
      log.error(
          "Delivery preflight failed: reason={} projectId={} deliveryId={} eventId={}",
          FANOUT_BODY_MISSING,
          delivery.projectId(),
          delivery.id(),
          delivery.eventId());
      return release(delivery, leaseToken, FANOUT_BODY_MISSING, null);
    }
    byte[] bodyBytes = snapshot.get().body();

    long timestampSeconds;
    String signature;
    try {
      String secretPlaintext =
          endpointService.getSigningSecret(delivery.endpointId(), delivery.projectId());
      timestampSeconds = Instant.now().getEpochSecond();
      signature = signer.sign(delivery.id(), timestampSeconds, bodyBytes, secretPlaintext);
    } catch (SigningUnavailableException | IllegalStateException | IllegalArgumentException e) {
      return releaseRetryable(delivery, leaseToken, SIGNING_UNAVAILABLE, e);
    } catch (RuntimeException e) {
      return releaseRetryable(delivery, leaseToken, PREFLIGHT_FAILED, e);
    }

    Map<String, String> headers =
        Map.of(
            "webhook-id", delivery.id().toString(),
            "webhook-timestamp", Long.toString(timestampSeconds),
            "webhook-signature", signature);

    AttemptStart start =
        transactions.execute(
            tx -> deliveryStore.startAttempt(projectId, deliveryId, leaseToken, attemptBudget));
    if (start instanceof AttemptStart.LeaseBudgetExhausted handedBack) {
      recordHandBack(delivery, handedBack);
      return DeliveryStatus.RETRY_SCHEDULED;
    }
    if (!(start instanceof AttemptStart.Started(DeliveryAttempt attempt))) {
      return null;
    }

    TransportResult result;
    final Instant transportStartedAt = Instant.now();
    final long transportStartNanos = System.nanoTime();
    try {
      result = transport.send(delivery.destinationUrl(), bodyBytes, headers);
    } catch (Exception e) {
      long durationMs = Duration.ofNanos(System.nanoTime() - transportStartNanos).toMillis();
      result = classifyTransportFailure(e, transportStartedAt, durationMs);
    }

    Instant retryAt = result.retryAt();
    if (result.outcome() == AttemptOutcome.RETRYABLE_FAILURE) {
      Instant now2 = Instant.now();
      retryAt =
          retryScheduler.nextAttemptAt(
              cycleAttemptNumber, retryAfterSeconds(retryAt, now2), now2, delivery.cycleDeadline());
    }
    final TransportResult finalResult = result;
    final Instant finalRetryAt = retryAt;

    return transactions.execute(tx -> {
      boolean finalized =
          deliveryStore.finishAttempt(
              projectId,
              deliveryId,
              leaseToken,
              attempt.id(),
              finalResult.outcome(),
              finalResult.statusCode() == 0 ? null : finalResult.statusCode(),
              finalResult.durationMs() == null ? 0L : finalResult.durationMs(),
              finalResult.errorCode(),
              finalRetryAt);
      return finalized ? deliveryStore.find(projectId, deliveryId).orElse(null).status() : null;
    });
  }

  /**
   * Counts a lease-budget hand-back and logs it: at WARN for the first one in each {@link
   * #HAND_BACK_WARN_INTERVAL}, with the number held back since the previous WARN, and at DEBUG
   * otherwise, so a slow database cannot flood the log with one line per delivery.
   */
  private void recordHandBack(Delivery delivery, AttemptStart.LeaseBudgetExhausted handedBack) {
    metrics.counter(LEASE_BUDGET_EXHAUSTED_METRIC).increment();
    long heldBack = handBackWarnings.tryPass();
    String message =
        "Delivery attempt not started: {} ms of the lease left, the attempt needs {} ms; claim"
            + " handed back, due again at {}. reason={} projectId={} deliveryId={}"
            + " handBacksNotLoggedAtWarn={}";
    Object[] arguments = {
      handedBack.leaseLeft().toMillis(),
      handedBack.leaseBudget().toMillis(),
      handedBack.dueAt(),
      DeliveryErrorCodes.LEASE_BUDGET_EXHAUSTED,
      delivery.projectId(),
      delivery.id(),
      Math.max(heldBack, 0)
    };
    if (heldBack == LogThrottle.HELD_BACK) {
      log.debug(message, arguments);
    } else {
      log.warn(message, arguments);
    }
  }

  /**
   * Logs a retryable preflight failure and releases the claim with a bounded reschedule. Only the
   * exception class is logged: messages of decoding or decryption failures are not guaranteed to be
   * free of secret material.
   */
  private DeliveryStatus releaseRetryable(
      Delivery delivery, UUID leaseToken, String reason, RuntimeException failure) {
    log.warn(
        "Delivery preflight failed: reason={} projectId={} deliveryId={} endpointId={}"
            + " exception={}",
        reason,
        delivery.projectId(),
        delivery.id(),
        delivery.endpointId(),
        failure.getClass().getName());
    return release(delivery, leaseToken, reason, Instant.now().plus(PREFLIGHT_RETRY_DELAY));
  }

  /** Counts the preflight failure and releases the claim; returns the post-release status. */
  private DeliveryStatus release(
      Delivery delivery, UUID leaseToken, String reason, Instant retryAt) {
    metrics.counter(PREFLIGHT_FAILURES_METRIC, "reason", reason).increment();
    boolean released =
        Boolean.TRUE.equals(
            transactions.execute(tx ->
                deliveryStore.releasePreflightFailure(
                    delivery.projectId(), delivery.id(), leaseToken, reason, retryAt)));
    if (!released) {
      log.warn(
          "Delivery preflight release fenced: claim no longer owned; reason={} projectId={}"
              + " deliveryId={}",
          reason,
          delivery.projectId(),
          delivery.id());
      return null;
    }
    return deliveryStore
        .find(delivery.projectId(), delivery.id())
        .map(Delivery::status)
        .orElse(null);
  }

  /**
   * The receiver's Retry-After as whole seconds from {@code now} (0 when it lies in the past), or
   * null when the response carried none.
   */
  private static Integer retryAfterSeconds(Instant retryAfter, Instant now) {
    if (retryAfter == null) return null;
    long delaySeconds = Math.max(0L, Duration.between(now, retryAfter).getSeconds());
    return (int) Math.min(delaySeconds, Integer.MAX_VALUE);
  }

  /** Uses the transport's classification, with a fallback for uncategorized exceptions. */
  private static TransportResult classifyTransportFailure(
      Exception e, Instant startedAt, long durationMs) {
    TransportException failure =
        e instanceof TransportException transportFailure
                && transportFailure.failureCategory() != null
            ? transportFailure
            : TransportException.classify("Transport failure", e);
    return new TransportResult(
        0,
        null,
        startedAt,
        failure.isPermanent() ? AttemptOutcome.PERMANENT_FAILURE : AttemptOutcome.RETRYABLE_FAILURE,
        durationMs,
        failure.failureCategory(),
        null);
  }
}
