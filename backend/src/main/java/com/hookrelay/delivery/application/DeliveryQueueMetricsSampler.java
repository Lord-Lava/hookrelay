package com.hookrelay.delivery.application;

import com.hookrelay.common.logging.LogContext;
import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.common.metrics.MetricsSamplerProperties;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.DeliveryStore.QueueStatistics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.ToDoubleFunction;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/**
 * Samples the delivery queue into gauges (remediation step R6.1, ADR-022): {@code
 * hookrelay.delivery.queued}, {@code .due}, {@code .in_progress}, {@code .dead_lettered} and the
 * ages {@code hookrelay.delivery.due.oldest.age.seconds} and {@code
 * hookrelay.delivery.dead_lettered.oldest.age.seconds}, read with one statement ({@link
 * DeliveryStore#queueStatistics()}) every {@code hookrelay.metrics.sampler.interval} (30 s).
 *
 * <p>Gauges never run SQL when scraped: the database load is one bounded statement per interval and
 * instance whatever the scrape rate, and a scrape never waits for the database. The sampler owns
 * one daemon thread ({@code metrics-sampler}), so the scheduler pool of the five loops is
 * untouched. A failed sample (database unavailable, the two-second statement timeout, a pool
 * timeout) increments {@code hookrelay.metrics.sampler.failures}, is logged at WARN with the
 * exception class only, keeps the gauges at their last values and never propagates: {@code
 * hookrelay.metrics.sampler.last_success} (the database time of the last good sample) shows how
 * stale they are. The gauges are NaN before the first sample.
 *
 * <p>A bean only with the dispatcher enabled and {@code hookrelay.metrics.sampler.enabled} true.
 * The statistics are fleet-wide, so every dispatching instance reports the same values; dashboards
 * aggregate them with {@code max}. Its connection is not part of the connection budget's
 * reservations: it holds one for at most two seconds per interval, like the workers beyond the
 * reserve, and a pool timeout only fails that sample.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "hookrelay.delivery.dispatcher.enabled", havingValue = "true")
@ConditionalOnProperty(
    name = "hookrelay.metrics.sampler.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class DeliveryQueueMetricsSampler implements SmartLifecycle {

  /** Name of the sampler's single daemon thread. */
  static final String THREAD_NAME = "metrics-sampler";

  /** {@code loop} in the MDC of the sampler's log lines (ADR-022). */
  static final String LOOP_NAME = "metrics_sampler";

  private final DeliveryStore deliveryStore;
  private final Duration interval;
  private final Counter failures;
  private final AtomicReference<QueueStatistics> last = new AtomicReference<>();
  private final AtomicReference<ScheduledExecutorService> executor = new AtomicReference<>();

  public DeliveryQueueMetricsSampler(
      DeliveryStore deliveryStore,
      MetricsSamplerProperties properties,
      MeterRegistry meterRegistry) {
    this.deliveryStore = deliveryStore;
    this.interval = properties.interval();
    String saturating = " (saturating above " + DeliveryStore.QUEUE_COUNT_CAP + ")";
    register(
        meterRegistry,
        HookRelayMeters.DELIVERY_QUEUED,
        "PENDING and RETRY_SCHEDULED deliveries" + saturating,
        QueueStatistics::queued);
    register(
        meterRegistry,
        HookRelayMeters.DELIVERY_DUE,
        "Queued deliveries of active endpoints whose next attempt is due" + saturating,
        QueueStatistics::due);
    register(
        meterRegistry,
        HookRelayMeters.DELIVERY_IN_PROGRESS,
        "IN_PROGRESS deliveries" + saturating,
        QueueStatistics::inProgress);
    register(
        meterRegistry,
        HookRelayMeters.DELIVERY_DEAD_LETTERED,
        "DEAD_LETTERED deliveries" + saturating,
        QueueStatistics::deadLettered);
    register(
        meterRegistry,
        HookRelayMeters.DELIVERY_DUE_OLDEST_AGE,
        "Seconds the oldest due delivery of an active endpoint has been due",
        QueueStatistics::oldestDueAgeSeconds);
    register(
        meterRegistry,
        HookRelayMeters.DELIVERY_DEAD_LETTERED_OLDEST_AGE,
        "Seconds since the oldest dead letter became terminal",
        QueueStatistics::oldestDeadLetteredAgeSeconds);
    failures =
        Counter.builder(HookRelayMeters.METRICS_SAMPLER_FAILURES)
            .description("Delivery queue samples that failed; the gauges keep their last values")
            .register(meterRegistry);
    Gauge.builder(
            HookRelayMeters.METRICS_SAMPLER_LAST_SUCCESS,
            last,
            sample -> value(sample, QueueStatistics::sampledAtEpochSeconds))
        .description("Database time of the last successful queue sample, epoch seconds")
        .baseUnit("seconds")
        .register(meterRegistry);
  }

  /**
   * Takes one sample now, on the caller's thread. Never throws for a database failure: it is
   * counted and logged, and the gauges keep their last values.
   *
   * @return whether the sample succeeded
   */
  public boolean sample() {
    try {
      last.set(deliveryStore.queueStatistics());
      return true;
    } catch (DataAccessException | TransactionException failure) {
      failures.increment();
      Throwable cause = failure.getCause();
      log.warn(
          "Delivery queue sample failed: {} (cause {}); gauges keep their last values",
          failure.getClass().getSimpleName(),
          cause == null ? "none" : cause.getClass().getSimpleName());
      return false;
    }
  }

  @Override
  public void start() {
    ScheduledExecutorService started =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name(THREAD_NAME).daemon(true).factory());
    if (!executor.compareAndSet(null, started)) {
      started.shutdownNow();
      return;
    }
    started.scheduleWithFixedDelay(
        this::scheduledSample, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
  }

  @Override
  public void stop() {
    ScheduledExecutorService running = executor.getAndSet(null);
    if (running != null) {
      running.shutdownNow();
    }
  }

  @Override
  public boolean isRunning() {
    return executor.get() != null;
  }

  /**
   * The scheduled sample. An exception escaping a {@code scheduleWithFixedDelay} task would cancel
   * every later run, so anything {@link #sample()} does not classify is counted and logged here
   * too; this thread is the process boundary of the sampler.
   */
  private void scheduledSample() {
    try (LogContext _ = LogContext.of(LogContext.LOOP, LOOP_NAME)) {
      sample();
    } catch (RuntimeException unexpected) {
      failures.increment();
      log.warn(
          "Delivery queue sample failed unexpectedly: {}", unexpected.getClass().getSimpleName());
    }
  }

  private void register(
      MeterRegistry meterRegistry,
      String name,
      String description,
      ToDoubleFunction<QueueStatistics> metric) {
    Gauge.builder(name, last, sample -> value(sample, metric))
        .description(description + " (NaN before a sample)")
        .register(meterRegistry);
  }

  private static double value(
      AtomicReference<QueueStatistics> sample, ToDoubleFunction<QueueStatistics> metric) {
    QueueStatistics current = sample.get();
    return current == null ? Double.NaN : metric.applyAsDouble(current);
  }
}
