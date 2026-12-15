package com.hookrelay.delivery.execution;

import com.hookrelay.delivery.application.DeliveryDispatcher;
import com.hookrelay.delivery.application.DeliveryDispatcherConfiguration;
import com.hookrelay.delivery.application.DeliveryDispatcherProperties;
import com.hookrelay.delivery.application.DeliveryStoreEndpointDeliveryHooks;
import com.hookrelay.delivery.application.DeliveryWorker;
import com.hookrelay.delivery.application.DispatchControlService;
import com.hookrelay.delivery.application.NoOpDeliveryMutationListener;
import com.hookrelay.delivery.application.RetryScheduler;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.delivery.signing.WebhookSigner;
import com.hookrelay.delivery.transport.SsrfSafeWebhookTransport;
import com.hookrelay.delivery.transport.TransportException;
import com.hookrelay.delivery.transport.TransportResult;
import com.hookrelay.delivery.transport.WebhookTransportProperties;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.endpoint.application.NoOpEndpointMutationListener;
import com.hookrelay.endpoint.repository.WebhookEndpointRepository;
import com.hookrelay.security.AesGcmSigningSecretService;
import com.hookrelay.security.ssrf.DefaultSsrfUrlValidator;
import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * One in-process delivery engine instance for the execution-layer suite (remediation step R3.5).
 *
 * <p>Everything an application instance owns is built here from the production classes: its own
 * connection pool, {@link DeliveryStore}, {@link FanoutStore}, {@link EndpointService} (decrypting
 * the seeded secrets), {@link DeliveryWorker} with the real {@link SsrfSafeWebhookTransport} and
 * HMAC signer, {@link DispatchControlService}, the production worker pool ({@link
 * DeliveryDispatcherConfiguration#deliveryWorkerExecutor}, threads {@code delivery-worker-N}) and a
 * {@link DeliveryDispatcher} with its own {@code instance-id}. Two instances share nothing but
 * PostgreSQL and the receiver, which is all two real instances share: every cross-instance
 * guarantee (claim exclusion, lease fencing, recovery) lives in the database. Two JVMs are
 * exercised by the Compose smoke test (R7.3) and the game day (R9.2), not here.
 *
 * <p>There is no {@code @Scheduled}: the test drives the dispatcher's loops explicitly ({@link
 * #pollOnce()}, {@link #recoverOnce()}, {@link #expireOnce()}, a {@link #startPolling} fixed-delay
 * loop of single claims, or {@link #startDispatching()}, the production loop of
 * completion-triggered rounds), always on this instance's own scheduler thread {@code
 * hookrelay-sched-<instanceId>}, as the application runs them on {@code hookrelay-sched-N}. The
 * interleaving of two instances is therefore decided by the test.
 *
 * <p>Evidence is recorded without changing behaviour: the transport is wrapped in a {@link
 * ThreadRecordingTransport} (INV-7), the store and worker are subclasses that call the production
 * implementation unchanged and record each claim ({@link Claim}), each finished attempt ({@link
 * Completion}), every hand-back and every exception the engine raised.
 */
final class EngineInstance implements AutoCloseable {

  /** Scheduler thread name prefix of the application ({@code spring.task.scheduling}). */
  static final String SCHEDULER_THREAD_PREFIX = "hookrelay-sched-";

  private static final Duration CALL_BOUND = Duration.ofSeconds(30);

  private final String instanceId;
  private final Settings settings;
  private final HikariDataSource dataSource;
  private final RecordingStore store;
  private final FanoutStore fanoutStore;
  private final EndpointService endpointService;
  private final WebhookSigner signer;
  private final SsrfSafeWebhookTransport http;
  private final ThreadRecordingTransport transport;
  private final DeliveryWorker worker;
  private final ThreadPoolExecutor workerPool;
  private final DeliveryDispatcherProperties dispatcherProperties;
  private final DeliveryDispatcher dispatcher;
  private final ExecutorService scheduler;
  private final List<Claim> claims = new CopyOnWriteArrayList<>();
  private final List<Completion> completions = new CopyOnWriteArrayList<>();
  private final List<RuntimeException> failures = new CopyOnWriteArrayList<>();
  private final AtomicInteger handBacks = new AtomicInteger();
  private final AtomicInteger recoveredLeases = new AtomicInteger();
  private volatile CountDownLatch pollingStop;
  private volatile Future<?> polling;

  private EngineInstance(String instanceId, Settings settings, EngineInfrastructure shared) {
    this.instanceId = instanceId;
    this.settings = settings;
    this.dataSource = pool(shared, "engine-" + instanceId, settings.workers() + 2);
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
    TransactionTemplate transactions = new TransactionTemplate(transactionManager);
    RetryScheduler retryScheduler = shared.retryScheduler();
    this.store = new RecordingStore(jdbc, transactions, retryScheduler);
    this.fanoutStore = new FanoutStore(jdbc, transactions);
    DefaultSsrfUrlValidator urlValidator =
        new DefaultSsrfUrlValidator(shared.dnsResolver(), shared.addressPolicy());
    this.endpointService =
        new EndpointService(
            new WebhookEndpointRepository(jdbc),
            signingSecrets(shared),
            jdbc,
            JsonMapper.builder().build(),
            urlValidator,
            transactions,
            new DeliveryStoreEndpointDeliveryHooks(store),
            new NoOpEndpointMutationListener());
    DeliveryDispatcherConfiguration production = new DeliveryDispatcherConfiguration();
    this.signer = production.webhookSigner();
    WebhookTransportProperties transportProperties = settings.transport(shared.sslBundle());
    this.http =
        new SsrfSafeWebhookTransport(
            urlValidator,
            shared.dnsResolver(),
            shared.addressPolicy(),
            transportProperties,
            shared.sslBundles());
    this.transport = new ThreadRecordingTransport(http);
    this.worker =
        new RecordingWorker(
            store,
            fanoutStore,
            transport,
            signer,
            endpointService,
            retryScheduler,
            transactionManager,
            transportProperties);
    DeliveryDispatcherProperties properties = settings.dispatcher(instanceId);
    this.dispatcherProperties = properties;
    this.workerPool = production.deliveryWorkerExecutor(properties);
    LifecycleProperties lifecycle = new LifecycleProperties();
    lifecycle.setTimeoutPerShutdownPhase(settings.drainTimeout().plusSeconds(1));
    this.dispatcher =
        new DeliveryDispatcher(
            store,
            worker,
            new DispatchControlService(),
            properties,
            workerPool,
            lifecycle,
            new SimpleMeterRegistry());
    this.scheduler =
        Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name(SCHEDULER_THREAD_PREFIX + instanceId).factory());
    dispatcher.start();
  }

  /** Builds and starts an instance; the caller closes it. */
  static EngineInstance start(String instanceId, Settings settings, EngineInfrastructure shared) {
    return new EngineInstance(instanceId, settings, shared);
  }

  // ==================== DRIVING THE DISPATCHER ====================

  /** One {@code pollAndDispatch} on the scheduler thread; returns once the claim was handed off. */
  void pollOnce() {
    onScheduler(dispatcher::pollAndDispatch);
  }

  /** One lease-recovery tick ({@code ensureControlRows}, then batched recovery). */
  void recoverOnce() {
    onScheduler(dispatcher::recoverExpiredLeases);
  }

  /** One horizon-expiry tick. */
  void expireOnce() {
    onScheduler(dispatcher::expireHorizon);
  }

  /**
   * Runs {@code pollAndDispatch} on the scheduler thread with a fixed delay between two polls, as
   * {@code @Scheduled(fixedDelay)} does, until {@link #stopPolling()}. The delay is a wait on the
   * stop latch, so stopping takes effect at once.
   */
  void startPolling(Duration fixedDelay) {
    CountDownLatch stop = new CountDownLatch(1);
    pollingStop = stop;
    polling =
        scheduler.submit(() -> {
          do {
            dispatcher.pollAndDispatch();
          } while (!stop.await(fixedDelay.toNanos(), TimeUnit.NANOSECONDS));
          return null;
        });
  }

  /**
   * Runs the production dispatch loop until {@link #stopPolling()}: {@code dispatchRound} (a wait
   * of at most {@code polling-interval - min-claim-interval} for an attempt finished since the
   * previous claim, then a claim) on the scheduler thread with the fixed delay of {@code
   * min-claim-interval}, exactly as the fixed-delay task of {@code
   * DeliveryDispatcher.configureTasks} runs it in the application (remediation step R5.4b, finding
   * F2).
   */
  void startDispatching() {
    CountDownLatch stop = new CountDownLatch(1);
    pollingStop = stop;
    Duration fixedDelay = dispatcherProperties.minClaimInterval();
    polling =
        scheduler.submit(() -> {
          do {
            dispatcher.dispatchRound();
          } while (!stop.await(fixedDelay.toNanos(), TimeUnit.NANOSECONDS));
          return null;
        });
  }

  /** Ends the polling or dispatching loop and waits until its last round has returned. */
  void stopPolling() {
    CountDownLatch stop = pollingStop;
    Future<?> loop = polling;
    if (stop == null || loop == null) {
      return;
    }
    stop.countDown();
    await(loop, "polling loop of " + instanceId);
    pollingStop = null;
    polling = null;
  }

  // ==================== SIMULATED CRASHED WORKER ====================

  /**
   * Does what a delivery worker does between {@code startAttempt} and {@code finishAttempt},
   * through this instance's transport and on one of its {@code delivery-worker-N} threads: loads
   * the frozen body and the endpoint secret, signs, and sends with the production header set. The
   * caller decides what happens next (nothing, for a crash; a stale {@code finishAttempt}, for a
   * fencing test). Mirrors {@code DeliveryWorker.process}, which keeps these steps inline.
   */
  CompletableFuture<TransportResult> sendAsWorker(Delivery claimed) {
    return CompletableFuture.supplyAsync(() -> sendSigned(claimed), workerPool);
  }

  private TransportResult sendSigned(Delivery claimed) {
    byte[] body =
        fanoutStore
            .find(claimed.projectId(), claimed.eventId())
            .orElseThrow(() -> new IllegalStateException("No frozen body for " + claimed.id()))
            .body();
    String secret = endpointService.getSigningSecret(claimed.endpointId(), claimed.projectId());
    long timestamp = Instant.now().getEpochSecond();
    Map<String, String> headers =
        Map.of(
            "webhook-id", claimed.id().toString(),
            "webhook-timestamp", Long.toString(timestamp),
            "webhook-signature", signer.sign(claimed.id(), timestamp, body, secret));
    try {
      return transport.send(claimed.destinationUrl(), body, headers);
    } catch (TransportException failure) {
      throw new CompletionException(failure);
    }
  }

  /**
   * Runs the production {@code DeliveryWorker.process} for a claim this test obtained, on one of
   * this instance's {@code delivery-worker-N} threads, as the dispatcher would after the claim
   * committed; returns what {@code process} returned.
   */
  DeliveryStatus processAsWorker(UUID projectId, UUID deliveryId, UUID leaseToken) {
    Future<DeliveryStatus> processed =
        workerPool.submit(() -> worker.process(projectId, deliveryId, leaseToken));
    try {
      return processed.get(CALL_BOUND.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while the worker processed " + deliveryId, interrupted);
    } catch (ExecutionException failure) {
      throw new AssertionError("The worker failed on " + deliveryId, failure.getCause());
    } catch (TimeoutException timeout) {
      throw new AssertionError("The worker did not finish " + deliveryId, timeout);
    }
  }

  // ==================== RECORDED EVIDENCE ====================

  String instanceId() {
    return instanceId;
  }

  /** Size of the worker pool, which is also the most attempts this instance runs at once. */
  int workers() {
    return settings.workers();
  }

  /** This instance's store, for store-level steps of a scenario. */
  DeliveryStore store() {
    return store;
  }

  /** Worker threads currently running a task. */
  int activeWorkers() {
    return workerPool.getActiveCount();
  }

  /** Client-side names of the threads that called {@code send} (INV-7). */
  List<String> recordedSendThreads() {
    return transport.threadNames();
  }

  /** Every {@code claimBatch} of this instance, in order. */
  List<Claim> claims() {
    return List.copyOf(claims);
  }

  /** Every {@code DeliveryWorker.process} that returned, in order. */
  List<Completion> completions() {
    return List.copyOf(completions);
  }

  /** Exceptions raised by the engine's claim, worker, housekeeping and hand-back paths. */
  List<RuntimeException> failures() {
    return List.copyOf(failures);
  }

  /** Claims handed back with {@code releaseClaim} ({@code WORKER_SATURATED}). */
  int handBacks() {
    return handBacks.get();
  }

  /** Leases recovered by this instance's {@code recoverExpiredLeases} batches. */
  int recoveredLeases() {
    return recoveredLeases.get();
  }

  /**
   * Stops like the application does: the polling loop ends, the dispatcher drains for at most the
   * configured drain timeout, then the worker pool, scheduler, transport and pool close.
   */
  @Override
  public void close() {
    stopPolling();
    dispatcher.stop();
    scheduler.shutdownNow();
    BoundedShutdown.stopOrFail(workerPool, CALL_BOUND);
    BoundedShutdown.stopOrFail(scheduler, CALL_BOUND);
    http.destroy();
    dataSource.close();
  }

  // ==================== HELPERS ====================

  private void onScheduler(Runnable job) {
    await(scheduler.submit(job), job + " on " + SCHEDULER_THREAD_PREFIX + instanceId);
  }

  private static void await(Future<?> future, String what) {
    try {
      future.get(CALL_BOUND.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while waiting for " + what, interrupted);
    } catch (ExecutionException failure) {
      throw new AssertionError(what + " failed", failure.getCause());
    } catch (TimeoutException timeout) {
      throw new AssertionError(what + " did not finish within " + CALL_BOUND, timeout);
    }
  }

  private static HikariDataSource pool(EngineInfrastructure shared, String name, int size) {
    HikariConfig config = new HikariConfig();
    config.setPoolName(name);
    config.setJdbcUrl(shared.jdbcUrl());
    config.setUsername(shared.username());
    config.setPassword(shared.password());
    config.setMaximumPoolSize(size);
    config.setMinimumIdle(1);
    return new HikariDataSource(config);
  }

  private static AesGcmSigningSecretService signingSecrets(EngineInfrastructure shared) {
    AesGcmSigningSecretService secrets =
        new AesGcmSigningSecretService(shared.signingKey(), shared.keyVersion());
    secrets.afterPropertiesSet();
    return secrets;
  }

  /** Runs a store or worker call and records its exception, if any, before it propagates. */
  private <T> T recorded(Supplier<T> call) {
    try {
      return call.get();
    } catch (RuntimeException failure) {
      failures.add(failure);
      throw failure;
    }
  }

  // ==================== RECORDS ====================

  /**
   * One {@code claimBatch} call.
   *
   * @param instanceId the claiming instance
   * @param startNanos {@link System#nanoTime()} before the claim transaction began
   * @param endNanos {@link System#nanoTime()} after it committed
   * @param free rows the caller asked for
   * @param perProjectBatch most rows of one project
   * @param saturatedProjects projects the caller excluded (its admission view)
   * @param claimed the claimed rows, oldest first
   */
  record Claim(
      String instanceId,
      long startNanos,
      long endNanos,
      int free,
      int perProjectBatch,
      Set<UUID> saturatedProjects,
      List<ClaimedRow> claimed) {}

  /** One claimed delivery and the lease it was claimed under. */
  record ClaimedRow(UUID projectId, UUID endpointId, UUID deliveryId, UUID leaseToken) {}

  /**
   * One {@code DeliveryWorker.process} that returned, after its last transaction committed.
   *
   * @param status what {@code process} returned (null when fenced)
   * @param returnedNanos {@link System#nanoTime()} after {@code process} returned
   * @param threadName the worker thread
   */
  record Completion(
      UUID projectId,
      UUID deliveryId,
      DeliveryStatus status,
      long returnedNanos,
      String threadName) {}

  /**
   * Instance configuration. {@link #defaults()} are the production record defaults except the drain
   * timeout, which is short so that a failing scenario does not hold its teardown.
   *
   * @param workers worker pool size ({@code max-concurrent-claims})
   * @param maxConcurrentPerProject per-project in-flight limit and per-claim project batch
   * @param ratePerProjectPerSecond per-project start rate of this instance
   * @param claimLease lease the dispatcher's claims take
   * @param responseTimeout transport per-read response timeout
   * @param totalTimeout transport total deadline per attempt
   * @param drainTimeout longest drain on {@link #close()}
   * @param pollingInterval the dispatcher's {@code polling-interval}; null for the production
   *     default (250 ms)
   * @param minClaimInterval the dispatcher's {@code min-claim-interval}; null for the production
   *     default (25 ms, or {@code pollingInterval} when that is shorter)
   */
  record Settings(
      int workers,
      int maxConcurrentPerProject,
      int ratePerProjectPerSecond,
      Duration claimLease,
      Duration responseTimeout,
      Duration totalTimeout,
      Duration drainTimeout,
      Duration pollingInterval,
      Duration minClaimInterval) {

    static Settings defaults() {
      return new Settings(
          16,
          4,
          20,
          Duration.ofSeconds(60),
          Duration.ofSeconds(5),
          Duration.ofSeconds(10),
          Duration.ofSeconds(5),
          null,
          null);
    }

    Settings withPollingInterval(Duration newPollingInterval) {
      return new Settings(
          workers,
          maxConcurrentPerProject,
          ratePerProjectPerSecond,
          claimLease,
          responseTimeout,
          totalTimeout,
          drainTimeout,
          newPollingInterval,
          minClaimInterval);
    }

    Settings withWorkers(int newWorkers) {
      return new Settings(
          newWorkers,
          maxConcurrentPerProject,
          ratePerProjectPerSecond,
          claimLease,
          responseTimeout,
          totalTimeout,
          drainTimeout,
          pollingInterval,
          minClaimInterval);
    }

    Settings withRatePerProjectPerSecond(int newRate) {
      return new Settings(
          workers,
          maxConcurrentPerProject,
          newRate,
          claimLease,
          responseTimeout,
          totalTimeout,
          drainTimeout,
          pollingInterval,
          minClaimInterval);
    }

    Settings withTimeouts(Duration newResponseTimeout, Duration newTotalTimeout) {
      return new Settings(
          workers,
          maxConcurrentPerProject,
          ratePerProjectPerSecond,
          claimLease,
          newResponseTimeout,
          newTotalTimeout,
          drainTimeout,
          pollingInterval,
          minClaimInterval);
    }

    Settings withMinClaimInterval(Duration newMinClaimInterval) {
      return new Settings(
          workers,
          maxConcurrentPerProject,
          ratePerProjectPerSecond,
          claimLease,
          responseTimeout,
          totalTimeout,
          drainTimeout,
          pollingInterval,
          newMinClaimInterval);
    }

    DeliveryDispatcherProperties dispatcher(String instanceId) {
      return new DeliveryDispatcherProperties(
          true,
          pollingInterval,
          workers,
          claimLease,
          null,
          maxConcurrentPerProject,
          ratePerProjectPerSecond,
          instanceId,
          0,
          0,
          minClaimInterval);
    }

    /** Production transport defaults with these timeouts and a connection per worker. */
    WebhookTransportProperties transport(String sslBundle) {
      return new WebhookTransportProperties(
          null, responseTimeout, totalTimeout, 0, Math.max(16, workers), 0, sslBundle, null);
    }
  }

  // ==================== RECORDING SUBCLASSES ====================

  /** The production store; records claims, recoveries, hand-backs and failures. */
  private final class RecordingStore extends DeliveryStore {

    RecordingStore(JdbcTemplate jdbc, TransactionTemplate transactions, RetryScheduler retry) {
      super(jdbc, transactions, retry, new NoOpDeliveryMutationListener());
    }

    /** Records every claim: the dispatcher's, and the five-argument form, which delegates here. */
    @Override
    public List<Delivery> claimBatch(
        String owner,
        Duration lease,
        int free,
        int perProjectBatch,
        Collection<UUID> saturatedProjects,
        int widestClaim) {
      long start = System.nanoTime();
      List<Delivery> claimed =
          recorded(() ->
              super.claimBatch(
                  owner, lease, free, perProjectBatch, saturatedProjects, widestClaim));
      claims.add(
          new Claim(
              owner,
              start,
              System.nanoTime(),
              free,
              perProjectBatch,
              Set.copyOf(saturatedProjects),
              claimed.stream()
                  .map(d -> new ClaimedRow(d.projectId(), d.endpointId(), d.id(), d.leaseToken()))
                  .toList()));
      return claimed;
    }

    @Override
    public HousekeepingBatch recoverExpiredLeases(int batch) {
      HousekeepingBatch recovered = recorded(() -> super.recoverExpiredLeases(batch));
      recoveredLeases.addAndGet(recovered.rows());
      return recovered;
    }

    @Override
    public HousekeepingBatch expireHorizons(int batch) {
      return recorded(() -> super.expireHorizons(batch));
    }

    @Override
    public int ensureControlRows() {
      return recorded(() -> super.ensureControlRows());
    }

    @Override
    public boolean releaseClaim(UUID projectId, UUID id, UUID token, String reasonCode) {
      handBacks.incrementAndGet();
      return recorded(() -> super.releaseClaim(projectId, id, token, reasonCode));
    }
  }

  /** The production worker; records every returned attempt and every exception. */
  private final class RecordingWorker extends DeliveryWorker {

    RecordingWorker(
        DeliveryStore deliveryStore,
        FanoutStore fanoutStore,
        ThreadRecordingTransport transport,
        WebhookSigner signer,
        EndpointService endpointService,
        RetryScheduler retryScheduler,
        DataSourceTransactionManager transactionManager,
        WebhookTransportProperties transportProperties) {
      super(
          deliveryStore,
          fanoutStore,
          transport,
          signer,
          endpointService,
          retryScheduler,
          transactionManager,
          new SimpleMeterRegistry(),
          transportProperties);
    }

    @Override
    public DeliveryStatus process(
        UUID projectId, UUID deliveryId, UUID leaseToken, long claimedAtNanos) {
      DeliveryStatus status =
          recorded(() -> super.process(projectId, deliveryId, leaseToken, claimedAtNanos));
      completions.add(
          new Completion(
              projectId, deliveryId, status, System.nanoTime(), Thread.currentThread().getName()));
      return status;
    }
  }
}
