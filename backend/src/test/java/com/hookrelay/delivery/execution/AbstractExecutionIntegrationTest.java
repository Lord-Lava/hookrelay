package com.hookrelay.delivery.execution;

import com.hookrelay.delivery.application.DeliveryStoreEndpointDeliveryHooks;
import com.hookrelay.delivery.application.NoOpDeliveryMutationListener;
import com.hookrelay.delivery.application.RetryPolicyProperties;
import com.hookrelay.delivery.application.RetryScheduler;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.endpoint.application.NoOpEndpointMutationListener;
import com.hookrelay.endpoint.repository.WebhookEndpointRepository;
import com.hookrelay.security.AesGcmSigningSecretService;
import com.hookrelay.security.ssrf.DefaultSsrfUrlValidator;
import com.hookrelay.security.ssrf.PublicInternetAddressPolicy;
import com.hookrelay.security.ssrf.SsrfAddressPolicy;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.dns.StaticDnsResolver;
import com.hookrelay.testsupport.ssrf.LoopbackReceiverAddressPolicy;
import com.hookrelay.testsupport.tls.TestCertificates;
import com.hookrelay.testsupport.tls.TlsReceiver;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.ssl.jks.JksSslStoreBundle;
import org.springframework.boot.ssl.jks.JksSslStoreDetails;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Base class of the execution-layer scenarios (remediation step R3.5): a fresh schema on the shared
 * PostgreSQL server and a fresh loopback {@link TlsReceiver} per test, and any number of {@link
 * EngineInstance}s against them.
 *
 * <p>Per test: a schema {@code exec_<hex>} migrated to the latest Flyway version, an observer pool
 * for seeding, sampling and assertions that no engine instance uses, a random AES-256 signing key,
 * the receiver, and the {@link RetryScheduler} of {@link #retryScheduler()}, by default one whose
 * only step is two seconds (the shortest step), so that a recovered lease is due again within two
 * seconds (the retry policy itself is tested elsewhere). Instances get their own pools to the same
 * schema. Teardown opens every gate, closes the instances (drain, pools), the receiver and the
 * observer, drops the schema, and fails the test if the captured output shows an integrity
 * violation from any thread (INV-4).
 */
@ExtendWith(OutputCaptureExtension.class)
abstract class AbstractExecutionIntegrationTest {

  private static final PostgreSQLContainer POSTGRES = SharedContainers.postgres();
  private static final String SSL_BUNDLE = "webhook-test";
  private static final String KEY_VERSION = "v1";
  private static final int OBSERVER_POOL_SIZE = 4;
  private static final SecureRandom RANDOM = new SecureRandom();

  protected TlsReceiver receiver;
  protected JdbcTemplate jdbc;
  protected ExecutionScenario scenario;

  private final List<EngineInstance> instances = new ArrayList<>();
  private final List<CountDownLatch> gates = new ArrayList<>();
  private String schema;
  private HikariDataSource observer;
  private EngineInfrastructure infrastructure;

  @BeforeEach
  void setUpExecutionEnvironment() {
    schema = "exec_" + HexFormat.of().formatHex(randomBytes(8));
    String jdbcUrl =
        POSTGRES.getJdbcUrl()
            + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
            + "currentSchema="
            + schema;
    // The schema name is generated locally from random hex digits, never from external input.
    admin().execute("CREATE SCHEMA " + schema);
    observer = pool(jdbcUrl);
    Flyway.configure().dataSource(observer).schemas(schema).defaultSchema(schema).load().migrate();
    jdbc = new JdbcTemplate(observer);
    receiver = TlsReceiver.start();
    StaticDnsResolver dns = StaticDnsResolver.loopbackReceivers();
    SsrfAddressPolicy addressPolicy =
        new LoopbackReceiverAddressPolicy(new PublicInternetAddressPolicy());
    infrastructure =
        new EngineInfrastructure(
            jdbcUrl,
            POSTGRES.getUsername(),
            POSTGRES.getPassword(),
            Base64.getEncoder().encodeToString(randomBytes(32)),
            KEY_VERSION,
            dns,
            addressPolicy,
            webhookTestBundles(),
            SSL_BUNDLE,
            retryScheduler());
    AesGcmSigningSecretService secrets =
        new AesGcmSigningSecretService(infrastructure.signingKey(), KEY_VERSION);
    secrets.afterPropertiesSet();
    TransactionTemplate transactions =
        new TransactionTemplate(new DataSourceTransactionManager(observer));
    EndpointService endpoints =
        new EndpointService(
            new WebhookEndpointRepository(jdbc),
            secrets,
            jdbc,
            JsonMapper.builder().build(),
            new DefaultSsrfUrlValidator(dns, addressPolicy),
            transactions,
            new DeliveryStoreEndpointDeliveryHooks(
                new DeliveryStore(
                    jdbc,
                    transactions,
                    new RetryScheduler(RetryPolicyProperties.defaults()),
                    new NoOpDeliveryMutationListener())),
            new NoOpEndpointMutationListener());
    scenario =
        new ExecutionScenario(jdbc, endpoints, new FanoutStore(jdbc, transactions), receiver);
  }

  @AfterEach
  void tearDownExecutionEnvironment(CapturedOutput output) {
    try {
      gates.forEach(CountDownLatch::countDown);
      instances.forEach(EngineInstance::close);
      if (receiver != null) {
        receiver.close();
      }
    } finally {
      if (observer != null) {
        observer.close();
      }
      if (schema != null) {
        admin().execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
      }
    }
    ExecutionInvariants.assertNoIntegrityViolationLogged(output.getAll());
  }

  /**
   * The retry policy of every instance of this test: by default one step of two seconds (the
   * shortest step), so that a recovered lease is due again within two seconds. A benchmark that
   * measures retry timing overrides it with the production schedule.
   */
  protected RetryScheduler retryScheduler() {
    return new RetryScheduler(
        new RetryPolicyProperties(List.of(Duration.ofSeconds(2)), null, null, null, null));
  }

  /** Starts an engine instance against this test's schema; closed at teardown. */
  protected EngineInstance instance(String instanceId, EngineInstance.Settings settings) {
    EngineInstance instance = EngineInstance.start(instanceId, settings, infrastructure);
    instances.add(instance);
    return instance;
  }

  /** A latch for held receiver replies; teardown opens it if the test did not. */
  protected CountDownLatch gate() {
    CountDownLatch gate = new CountDownLatch(1);
    gates.add(gate);
    return gate;
  }

  /**
   * A raw JDBC session on this test's schema that belongs to no instance, for holding row locks the
   * way another transaction would. The caller closes it.
   */
  protected Connection foreignSession() throws SQLException {
    Connection connection =
        DriverManager.getConnection(
            infrastructure.jdbcUrl(), infrastructure.username(), infrastructure.password());
    connection.setAutoCommit(false);
    return connection;
  }

  /** Starts the invariant sampler for {@code instances} on the observer pool. */
  protected InvariantSampler sampler(EngineInstance... sampled) {
    Map<String, Integer> pools = new LinkedHashMap<>();
    for (EngineInstance instance : sampled) {
      pools.put(instance.instanceId(), instance.workers());
    }
    return InvariantSampler.start(jdbc, pools);
  }

  /**
   * INV-4 to INV-7 at the end of a scenario: no engine exception, receiver duplicates exactly the
   * deliveries with an {@code UNKNOWN} attempt, and, if {@code sends} is true, a non-empty set of
   * client-side send threads that are all delivery workers.
   *
   * @return how often the receiver saw each {@code webhook-id}
   */
  protected Map<String, Long> assertEndOfScenarioInvariants(
      boolean sends, EngineInstance... checked) {
    List<EngineInstance> all = List.of(checked);
    ExecutionInvariants.assertNoEngineFailures(all);
    Map<String, Long> seen =
        ExecutionInvariants.assertDuplicatesMatchUnknownAttempts(receiver.requests(), jdbc);
    if (sends) {
      ExecutionInvariants.assertSendsOnWorkerThreads(
          all.stream().flatMap(instance -> instance.recordedSendThreads().stream()).toList());
    }
    return seen;
  }

  private static JdbcTemplate admin() {
    return new JdbcTemplate(
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
  }

  private static HikariDataSource pool(String jdbcUrl) {
    HikariConfig config = new HikariConfig();
    config.setPoolName("execution-observer");
    config.setJdbcUrl(jdbcUrl);
    config.setUsername(POSTGRES.getUsername());
    config.setPassword(POSTGRES.getPassword());
    config.setMaximumPoolSize(OBSERVER_POOL_SIZE);
    config.setMinimumIdle(1);
    return new HikariDataSource(config);
  }

  private static SslBundles webhookTestBundles() {
    JksSslStoreDetails trustStore =
        new JksSslStoreDetails(
            "PKCS12",
            null,
            TestCertificates.truststorePath().toUri().toString(),
            TestCertificates.truststorePassword());
    return new DefaultSslBundleRegistry(
        SSL_BUNDLE, SslBundle.of(new JksSslStoreBundle(null, trustStore)));
  }

  private static byte[] randomBytes(int length) {
    byte[] bytes = new byte[length];
    RANDOM.nextBytes(bytes);
    return bytes;
  }
}
