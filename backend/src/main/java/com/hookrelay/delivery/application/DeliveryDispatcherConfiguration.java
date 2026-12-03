package com.hookrelay.delivery.application;

import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.delivery.signing.HmacSha256WebhookSigner;
import com.hookrelay.delivery.signing.WebhookSigner;
import com.hookrelay.delivery.transport.WebhookTransportProperties;
import com.hookrelay.security.SigningSecretService;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.task.TaskSchedulingProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * Configuration for the delivery dispatcher, active only when {@code
 * hookrelay.delivery.dispatcher.enabled=true}.
 *
 * <p>{@code DeliveryStore}, {@code DeliveryDispatcher}, {@code DeliveryWorker} and {@code
 * DispatchControlService} are component-scanned (each has exactly one bean definition); this class
 * only adds the beans that have no stereotype: the {@link WebhookSigner} (kept framework-free so it
 * can be constructed directly), the {@link DeliveryDispatcherStartupValidator}, which aborts
 * startup when no signing encryption key is configured, the {@link DeliveryTimingInvariants}, which
 * abort startup when an attempt could outlive its lease, the bounded delivery worker pool and its
 * meter binder. Scheduling is enabled once on {@code HookRelayApplication}.
 */
@Configuration
@EnableConfigurationProperties(DeliveryDispatcherProperties.class)
@EnableTransactionManagement
@ConditionalOnProperty(name = "hookrelay.delivery.dispatcher.enabled", havingValue = "true")
public class DeliveryDispatcherConfiguration {

  /** Bean name of the delivery worker pool; the dispatcher injects it by this qualifier. */
  public static final String WORKER_EXECUTOR = "deliveryWorkerExecutor";

  /** Thread name prefix of the delivery workers; every webhook HTTP request runs on one. */
  public static final String WORKER_THREAD_PREFIX = "delivery-worker-";

  @Bean
  public WebhookSigner webhookSigner() {
    return new HmacSha256WebhookSigner();
  }

  @Bean
  public DeliveryDispatcherStartupValidator deliveryDispatcherStartupValidator(
      SigningSecretService signingSecretService) {
    return new DeliveryDispatcherStartupValidator(signingSecretService);
  }

  /**
   * The timing invariants, with the pool's {@code connection-timeout} read from the {@link
   * DataSource} (the preparation margin of rule 1).
   */
  @Bean
  public DeliveryTimingInvariants deliveryTimingInvariants(
      DeliveryDispatcherProperties dispatcher,
      WebhookTransportProperties transport,
      TaskSchedulingProperties scheduling,
      DataSource dataSource) {
    return new DeliveryTimingInvariants(
        dispatcher, transport, scheduling, DeliveryTimingInvariants.connectionTimeout(dataSource));
  }

  /**
   * Fixed pool of {@code maxConcurrentClaims} platform threads named {@value
   * #WORKER_THREAD_PREFIX}N that run delivery attempts (ADR-017).
   *
   * <p>The dispatcher submits only after claiming, and claims at most as many rows as it has free
   * workers, so at most {@code maxConcurrentClaims} tasks are ever outstanding. The hand-off queue
   * holds that many: a worker that has just finished a task is briefly neither running nor waiting
   * for work, and a zero-capacity hand-off would reject the next submission in that window. With a
   * queue of the pool size no submission is ever rejected, and a queued task waits only for that
   * window. {@code AbortPolicy} stays as the guard; the dispatcher hands a rejected claim back
   * ({@code WORKER_SATURATED}).
   *
   * <p>{@code defaultCandidate = false}: the pool is injected by its qualifier only, so it neither
   * replaces Spring Boot's {@code applicationTaskExecutor} (which backs off when an {@code
   * Executor} bean is a default candidate) nor becomes an {@code @Async} or MVC executor. {@code
   * shutdownNow} at bean destruction, which follows the dispatcher's lifecycle drain, interrupts
   * workers that outlived it; their leases are recovered.
   */
  @Bean(name = WORKER_EXECUTOR, destroyMethod = "shutdownNow", defaultCandidate = false)
  public ThreadPoolExecutor deliveryWorkerExecutor(DeliveryDispatcherProperties properties) {
    int workers = properties.maxConcurrentClaims();
    return new ThreadPoolExecutor(
        workers,
        workers,
        0L,
        TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(workers),
        Thread.ofPlatform().name(WORKER_THREAD_PREFIX, 0).factory(),
        new ThreadPoolExecutor.AbortPolicy());
  }

  /**
   * Binds the worker pool's {@code executor.*} gauges and counters (active, pool size and maximum,
   * queued, completed; tag {@code name=delivery-worker}, ADR-022): Spring Boot binds only its own
   * task executors and schedulers, not a plain {@link ThreadPoolExecutor}. Boot applies every
   * {@link MeterBinder} bean to the registry. The binder reads the pool without wrapping it, so the
   * dispatcher keeps submitting to the bean itself.
   */
  @Bean
  public MeterBinder deliveryWorkerExecutorMetrics(
      @Qualifier(WORKER_EXECUTOR) ThreadPoolExecutor deliveryWorkerExecutor) {
    return new ExecutorServiceMetrics(
        deliveryWorkerExecutor, HookRelayMeters.DELIVERY_WORKER_EXECUTOR, Tags.empty());
  }
}
