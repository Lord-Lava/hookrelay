package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.common.metrics.MetricsSamplerProperties;
import com.hookrelay.delivery.repository.AbstractDeliveryIntegrationTest;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.DeliveryStore.QueueStatistics;
import com.hookrelay.delivery.repository.QueueFixture;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link DeliveryQueueMetricsSampler} on the shared PostgreSQL (remediation step R6.1, ADR-022):
 * the gauges report the sampled counts and ages, a failed sample is counted and leaves the gauges
 * at their last values, and the lifecycle runs the samples on the sampler's own daemon thread.
 */
class DeliveryQueueMetricsSamplerIntegrationTest extends AbstractDeliveryIntegrationTest {

  private MeterRegistry registry;

  @BeforeEach
  void createRegistry() {
    registry = new SimpleMeterRegistry();
  }

  // ==================== GAUGE TESTS ====================

  @Test
  void givenQueuedDueAndDeadLetteredRows_whenSampled_thenGaugesMatchCountsAndAges() {
    // Given
    UUID active = QueueFixture.endpoint(jdbc, project, true, false);
    UUID disabled = QueueFixture.endpoint(jdbc, project, false, false);
    QueueFixture.deliveries(jdbc, project, active, "PENDING", 3, "-10 minutes");
    QueueFixture.deliveries(jdbc, project, active, "RETRY_SCHEDULED", 2, "1 hour");
    QueueFixture.deliveries(jdbc, project, disabled, "PENDING", 1, "-1 hour");
    QueueFixture.deliveries(jdbc, project, active, "IN_PROGRESS", 1, "0 seconds");
    QueueFixture.deliveries(jdbc, project, active, "DEAD_LETTERED", 2, "-2 hours");
    DeliveryQueueMetricsSampler sampler = sampler(deliveries);
    double beforeFirstSample = gauge(HookRelayMeters.DELIVERY_QUEUED);

    // When
    boolean sampled = sampler.sample();

    // Then
    assertThat(beforeFirstSample).isNaN();
    assertThat(sampled).isTrue();
    assertThat(gauge(HookRelayMeters.DELIVERY_QUEUED)).isEqualTo(6.0);
    assertThat(gauge(HookRelayMeters.DELIVERY_DUE)).isEqualTo(3.0);
    assertThat(gauge(HookRelayMeters.DELIVERY_IN_PROGRESS)).isEqualTo(1.0);
    assertThat(gauge(HookRelayMeters.DELIVERY_DEAD_LETTERED)).isEqualTo(2.0);
    assertThat(gauge(HookRelayMeters.DELIVERY_DUE_OLDEST_AGE)).isBetween(600.0, 660.0);
    assertThat(gauge(HookRelayMeters.DELIVERY_DEAD_LETTERED_OLDEST_AGE))
        .isBetween(7_200.0, 7_260.0);
    assertThat(gauge(HookRelayMeters.METRICS_SAMPLER_LAST_SUCCESS))
        .isBetween(Instant.now().getEpochSecond() - 60.0, Instant.now().getEpochSecond() + 60.0);
    assertThat(registry.get(HookRelayMeters.METRICS_SAMPLER_FAILURES).counter().count()).isZero();
  }

  @Test
  void givenDatabaseUnavailable_whenSampled_thenFailureCounterIncrementsAndGaugesRetainLastValue() {
    // Given: a store on its own pool, one good sample, then the pool is closed
    UUID active = QueueFixture.endpoint(jdbc, project, true, false);
    QueueFixture.deliveries(jdbc, project, active, "DEAD_LETTERED", 4, "-1 hour");
    HikariDataSource pool = pool();
    try {
      DeliveryStore store =
          new DeliveryStore(
              new JdbcTemplate(pool),
              new TransactionTemplate(new DataSourceTransactionManager(pool)),
              retryScheduler,
              new NoOpDeliveryMutationListener());
      DeliveryQueueMetricsSampler sampler = sampler(store);
      assertThat(sampler.sample()).isTrue();
      double lastSuccess = gauge(HookRelayMeters.METRICS_SAMPLER_LAST_SUCCESS);
      pool.close();

      // When
      boolean sampled = sampler.sample();

      // Then: no exception escapes; the failure is counted and the gauges keep the last sample
      assertThat(sampled).isFalse();
      assertThat(registry.get(HookRelayMeters.METRICS_SAMPLER_FAILURES).counter().count())
          .isEqualTo(1.0);
      assertThat(gauge(HookRelayMeters.DELIVERY_DEAD_LETTERED)).isEqualTo(4.0);
      assertThat(gauge(HookRelayMeters.DELIVERY_QUEUED)).isZero();
      assertThat(gauge(HookRelayMeters.METRICS_SAMPLER_LAST_SUCCESS)).isEqualTo(lastSuccess);
    } finally {
      pool.close();
    }
  }

  // ==================== LIFECYCLE TESTS ====================

  @Test
  void givenStartedSampler_whenRunning_thenSamplesOnItsOwnDaemonThreadUntilStopped() {
    // Given: a store that records the thread each sample runs on
    UUID active = QueueFixture.endpoint(jdbc, project, true, false);
    QueueFixture.deliveries(jdbc, project, active, "PENDING", 2, "-1 minute");
    AtomicReference<Thread> samplingThread = new AtomicReference<>();
    DeliveryStore recordingStore =
        new DeliveryStore(jdbc, tx, retryScheduler, new NoOpDeliveryMutationListener()) {
          @Override
          public QueueStatistics queueStatistics() {
            samplingThread.set(Thread.currentThread());
            return super.queueStatistics();
          }
        };
    DeliveryQueueMetricsSampler sampler = sampler(recordingStore);

    // When
    sampler.start();

    // Then: the first sample runs at once, on the sampler's daemon thread "metrics-sampler"
    try {
      assertThat(sampler.isRunning()).isTrue();
      await()
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(() -> assertThat(gauge(HookRelayMeters.DELIVERY_QUEUED)).isEqualTo(2.0));
      assertThat(samplingThread.get()).isNotSameAs(Thread.currentThread());
      assertThat(samplingThread.get().getName()).isEqualTo(DeliveryQueueMetricsSampler.THREAD_NAME);
      assertThat(samplingThread.get().isDaemon()).isTrue();
    } finally {
      sampler.stop();
    }
    assertThat(sampler.isRunning()).isFalse();
    await().atMost(Duration.ofSeconds(10)).until(() -> !samplingThread.get().isAlive());
  }

  // ==================== HELPERS ====================

  private DeliveryQueueMetricsSampler sampler(DeliveryStore store) {
    return new DeliveryQueueMetricsSampler(
        store, new MetricsSamplerProperties(true, Duration.ofSeconds(1)), registry);
  }

  private double gauge(String name) {
    return registry.get(name).gauge().value();
  }

  private HikariDataSource pool() {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(source.getUrl());
    config.setUsername(postgres.getUsername());
    config.setPassword(postgres.getPassword());
    config.setMaximumPoolSize(1);
    config.setPoolName("sampler-test");
    return new HikariDataSource(config);
  }
}
