package com.hookrelay.delivery.application;

import com.hookrelay.delivery.transport.WebhookTransportProperties;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.task.TaskSchedulingProperties;

/**
 * Refuses to start the dispatcher with timing or sizing that breaks the execution model (ADR-017).
 *
 * <p>Registered by {@link DeliveryDispatcherConfiguration}, so it exists only when {@code
 * hookrelay.delivery.dispatcher.enabled=true}. Every rule is checked and all violations are
 * reported together in one {@link IllegalStateException}. Messages name configuration keys and
 * their values only.
 *
 * <ol>
 *   <li>An attempt ends before its lease: {@code connect-timeout + handshake-timeout +
 *       total-timeout + 5 s <= lease-duration}. Otherwise lease recovery could reschedule a
 *       delivery whose attempt is still running, and the late result would be discarded by the
 *       lease fence while the webhook is sent again. The same sum, {@link #attemptBudget}, is
 *       enforced per attempt at run time: the worker starts an attempt only while at least that
 *       much of its lease remains ({@code DeliveryStore.startAttempt}), so slow preparation after
 *       the claim cannot make an attempt outlive its lease.
 *   <li>{@code response-timeout <= total-timeout}: the per-read bound must not outlast the attempt
 *       bound.
 *   <li>{@code transport.max-connections >= dispatcher.max-concurrent-claims}: every worker can get
 *       a connection without waiting.
 *   <li>{@code spring.task.scheduling.pool.size >= 4}: the outbox publisher, the dispatcher poll,
 *       lease recovery and horizon expiry each have their own scheduler thread.
 * </ol>
 */
public class DeliveryTimingInvariants implements InitializingBean {

  /** Slack between the longest possible attempt and the lease expiry. */
  static final Duration LEASE_SAFETY_MARGIN = Duration.ofSeconds(5);

  /** Outbox publish, dispatch poll, lease recovery, horizon expiry. */
  static final int SCHEDULED_LOOPS = 4;

  private final DeliveryDispatcherProperties dispatcher;
  private final WebhookTransportProperties transport;
  private final TaskSchedulingProperties scheduling;

  public DeliveryTimingInvariants(
      DeliveryDispatcherProperties dispatcher,
      WebhookTransportProperties transport,
      TaskSchedulingProperties scheduling) {
    this.dispatcher = dispatcher;
    this.transport = transport;
    this.scheduling = scheduling;
  }

  @Override
  public void afterPropertiesSet() {
    List<String> violations = violations();
    if (!violations.isEmpty()) {
      throw new IllegalStateException(
          "Invalid delivery dispatcher configuration: " + String.join("; ", violations));
    }
  }

  /**
   * The longest an attempt can run, plus the margin for recording its result: {@code
   * connect-timeout + handshake-timeout + total-timeout + 5 s}. The lease must be at least this
   * long (rule 1), and an attempt starts only while at least this much of its lease remains.
   */
  public static Duration attemptBudget(WebhookTransportProperties transport) {
    return transport
        .connectTimeout()
        .plus(transport.handshakeTimeout())
        .plus(transport.totalTimeout())
        .plus(LEASE_SAFETY_MARGIN);
  }

  /** Every violated rule, in rule order; empty when the configuration is consistent. */
  List<String> violations() {
    List<String> violations = new ArrayList<>();
    Duration attemptBudget = attemptBudget(transport);
    if (attemptBudget.compareTo(dispatcher.leaseDuration()) > 0) {
      violations.add(
          ("hookrelay.delivery.transport.connect-timeout (%s) + handshake-timeout (%s)"
                  + " + total-timeout (%s) + %s margin = %s exceeds"
                  + " hookrelay.delivery.dispatcher.lease-duration (%s)")
              .formatted(
                  transport.connectTimeout(),
                  transport.handshakeTimeout(),
                  transport.totalTimeout(),
                  LEASE_SAFETY_MARGIN,
                  attemptBudget,
                  dispatcher.leaseDuration()));
    }
    if (transport.responseTimeout().compareTo(transport.totalTimeout()) > 0) {
      violations.add(
          ("hookrelay.delivery.transport.response-timeout (%s) exceeds"
                  + " hookrelay.delivery.transport.total-timeout (%s)")
              .formatted(transport.responseTimeout(), transport.totalTimeout()));
    }
    if (transport.maxConnections() < dispatcher.maxConcurrentClaims()) {
      violations.add(
          ("hookrelay.delivery.transport.max-connections (%d) is below"
                  + " hookrelay.delivery.dispatcher.max-concurrent-claims (%d)")
              .formatted(transport.maxConnections(), dispatcher.maxConcurrentClaims()));
    }
    int schedulerThreads = scheduling.getPool().getSize();
    if (schedulerThreads < SCHEDULED_LOOPS) {
      violations.add(
          "spring.task.scheduling.pool.size (%d) is below %d (one thread per scheduled loop)"
              .formatted(schedulerThreads, SCHEDULED_LOOPS));
    }
    return violations;
  }
}
