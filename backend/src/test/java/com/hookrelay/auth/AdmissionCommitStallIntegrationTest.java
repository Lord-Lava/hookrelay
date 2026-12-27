package com.hookrelay.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.time.Poll;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.assertj.core.api.SoftAssertions;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Admission while PostgreSQL's commits stall (staging game day 3, defect R9.2-GD3-GD1-POOL; ADR-011
 * amendment of 2026-12-27). Every request of a project writes the project's one row in {@code
 * project_request_limits}, and once per sampling window its key's row in {@code api_keys}.
 * PostgreSQL keeps a row locked until the writer's commit has ended, and a synchronous commit ends
 * only when its WAL is on disk. So with a synchronous commit one slow flush makes every other
 * request of the project wait for the row, each with a pooled connection in hand, until no
 * connection is left for anybody.
 *
 * <p>The stall is PostgreSQL's own and needs no timing: {@code synchronous_standby_names} names a
 * standby that does not exist, so a synchronous commit waits ({@code wait_event = SyncRep}) until
 * the setting is removed. Like the wait for a slow flush, that wait comes after the commit record
 * is written and before the row locks are released. An asynchronous commit waits for neither. The
 * setting is server-wide, so this class has a PostgreSQL server of its own instead of the shared
 * one, which every other test class of the JVM uses.
 */
class AdmissionCommitStallIntegrationTest {

  private static final int POOL_SIZE = 4;
  private static final int CALLERS = 12;
  private static final int CONNECTION_TIMEOUT_MS = 2000;
  private static final int WINDOW_SECONDS = 3600;
  private static final int SAMPLING_SECONDS = 60;
  private static final String POOL_NAME = "admission-pool";
  private static final String PROBE_NAME = "stall-probe";
  private static final Duration BOUND = Duration.ofSeconds(30);

  private static PostgreSQLContainer postgres;
  private static JdbcTemplate admin;

  private HikariDataSource pool;
  private JdbcTemplate pooled;
  private ExecutorService executor;
  private final List<Future<?>> tasks = Collections.synchronizedList(new ArrayList<>());

  private record Tenant(UUID project, String rawKey) {}

  @BeforeAll
  static void startServer() {
    postgres = new PostgreSQLContainer(SharedContainers.POSTGRES_IMAGE);
    postgres.start();
    Flyway.configure()
        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
        .load()
        .migrate();
    admin = new JdbcTemplate(session("admin", "local"));
    recordCommitModes();
  }

  @AfterAll
  static void stopServer() {
    if (postgres != null) {
      postgres.stop();
    }
  }

  @BeforeEach
  void openPool() {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(postgres.getJdbcUrl());
    config.setUsername(postgres.getUsername());
    config.setPassword(postgres.getPassword());
    config.setMaximumPoolSize(POOL_SIZE);
    config.setConnectionTimeout(CONNECTION_TIMEOUT_MS);
    config.addDataSourceProperty("ApplicationName", POOL_NAME);
    pool = new HikariDataSource(config);
    pooled = new JdbcTemplate(pool);
    executor = Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory());
    admin.update("DELETE FROM commit_modes");
  }

  @AfterEach
  void resumeCommitsAndClosePool() {
    try {
      admin.execute("ALTER SYSTEM RESET synchronous_standby_names");
      admin.queryForObject("SELECT pg_reload_conf()", Boolean.class);
      Poll.until(BOUND, "every stalled commit released", () -> sessionsIn("SyncRep") == 0);
      BoundedShutdown.stopOrFail(executor, BOUND, List.copyOf(tasks));
    } finally {
      pool.close();
    }
  }

  // ==================== STALLED COMMIT TESTS ====================

  @Test
  void givenStalledCommits_whenProjectSendsMoreRequestsThanPool_thenAnotherProjectIsStillCharged()
      throws Exception {
    // Given
    ProjectRateLimiter limiter = limiter(pooled, 1000);
    Tenant busy = seedTenant("busy");
    Tenant other = seedTenant("other");
    limiter.acquire(busy.project()); // the project's row exists, as for every project in use
    stallCommits();

    // When: one project's requests outnumber the pool, then another project sends one
    List<Integer> answers =
        chargeWhileStalled(
            () -> limiter.acquire(busy.project()), () -> limiter.acquire(other.project()), 0);

    // Then: every request was admitted and counted
    assertThat(answers).hasSize(CALLERS).containsOnly(0);
    assertThat(charged(busy)).isEqualTo(CALLERS + 1);
    assertThat(charged(other)).isEqualTo(1);
  }

  @Test
  void givenStalledCommits_whenProjectExceedsItsLimit_thenExactlyTheLimitIsAdmitted()
      throws Exception {
    // Given: a limit below the number of concurrent requests
    int limit = 5;
    ProjectRateLimiter limiter = limiter(pooled, limit);
    Tenant busy = seedTenant("limited");
    Tenant other = seedTenant("unlimited");
    stallCommits();

    // When
    List<Integer> answers =
        chargeWhileStalled(
            () -> limiter.acquire(busy.project()), () -> limiter.acquire(other.project()), 0);

    // Then: the excess is refused with a Retry-After inside the window; no request is let through
    assertThat(answers).hasSize(CALLERS);
    assertThat(answers).filteredOn(answer -> answer == 0).hasSize(limit);
    assertThat(answers)
        .filteredOn(answer -> answer != 0)
        .allSatisfy(seconds -> assertThat(seconds).isBetween(1, WINDOW_SECONDS));
    assertThat(charged(busy)).isEqualTo(limit);
  }

  @Test
  void givenStalledCommits_whenKeyUseIsDueForManyRequests_thenAnotherKeyStillAuthenticates()
      throws Exception {
    // Given: keys never used before, so every request finds the sampled write due
    ApiKeyAuthService auth = authService(pooled);
    Tenant busy = seedTenant("busykey");
    Tenant other = seedTenant("otherkey");
    stallCommits();

    // When
    List<Optional<UUID>> answers =
        chargeWhileStalled(
            () -> auth.authenticate(busy.rawKey()).map(ProjectIdentity::projectId),
            () -> auth.authenticate(other.rawKey()).map(ProjectIdentity::projectId),
            Optional.of(other.project()));

    // Then
    assertThat(answers).hasSize(CALLERS).containsOnly(Optional.of(busy.project()));
    assertThat(
            admin.queryForObject(
                "SELECT count(*) FROM api_keys WHERE project_id=? AND last_used_at IS NOT NULL",
                Integer.class,
                busy.project()))
        .isEqualTo(1);
  }

  // ==================== COMMIT MODE TESTS ====================

  @Test
  void givenPooledConnection_whenAdmissionWritesCommit_thenOnlyThoseCommitsAreAsynchronous() {
    // Given: one connection for everything, as a pool would hand it on
    SingleConnectionDataSource connection =
        new SingleConnectionDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(), true);
    try {
      JdbcTemplate single = new JdbcTemplate(connection);
      Tenant tenant = seedTenant("single");

      // When
      authService(single).authenticate(tenant.rawKey());
      limiter(single, 1000).acquire(tenant.project());

      // Then: each write's transaction commits with synchronous_commit off, and the connection
      // keeps the server's setting for the next transaction
      assertThat(
              admin.queryForList(
                  "SELECT written || '=' || mode FROM commit_modes ORDER BY written", String.class))
          .containsExactly("api_keys=off", "project_request_limits=off");
      assertThat(single.queryForObject("SHOW synchronous_commit", String.class)).isEqualTo("on");
    } finally {
      connection.destroy();
    }
  }

  @Test
  void givenCallersTransaction_whenAcquire_thenRefusedSoCallersCommitStaysSynchronous() {
    // Given
    ProjectRateLimiter limiter = limiter(pooled, 1000);
    Tenant tenant = seedTenant("joined");
    TransactionTemplate transaction =
        new TransactionTemplate(new DataSourceTransactionManager(pool));

    // When / Then
    assertThatThrownBy(
            () -> transaction.executeWithoutResult(status -> limiter.acquire(tenant.project())))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("outside a transaction");
    assertThat(charged(tenant)).isZero();
  }

  @Test
  void givenCallersTransaction_whenAuthenticate_thenKeyUseIsLeftOutAndCommitStaysSynchronous() {
    // Given
    ApiKeyAuthService auth = authService(pooled);
    Tenant tenant = seedTenant("joinedkey");
    TransactionTemplate transaction =
        new TransactionTemplate(new DataSourceTransactionManager(pool));

    // When
    String modeAfterAuthentication =
        transaction.execute(status -> {
          assertThat(auth.authenticate(tenant.rawKey())).isPresent();
          return pooled.queryForObject("SHOW synchronous_commit", String.class);
        });

    // Then
    assertThat(modeAfterAuthentication).isEqualTo("on");
    assertThat(admin.queryForObject("SELECT count(*) FROM commit_modes", Integer.class)).isZero();
  }

  // ==================== HELPERS ====================

  /**
   * Runs {@code busy} on {@value #CALLERS} threads until all have returned or the whole pool waits
   * behind a stalled commit, then runs {@code other} once and expects {@code otherAnswer}.
   *
   * @return the answers of {@code busy}
   */
  private <T> List<T> chargeWhileStalled(Callable<T> busy, Callable<T> other, T otherAnswer)
      throws Exception {
    List<Future<T>> calls = new ArrayList<>();
    for (int caller = 0; caller < CALLERS; caller++) {
      calls.add(submit(busy));
    }
    Poll.until(
        BOUND,
        "all requests answered, or every connection waiting behind a stalled commit",
        () -> calls.stream().allMatch(Future::isDone) || wholePoolWaitsForStalledCommit());

    List<String> waits = poolWaits();
    Future<T> otherCall = submit(other);
    SoftAssertions softly = new SoftAssertions();
    softly.assertThat(waits).as("what the pool's connections wait for").isEmpty();
    softly
        .assertThatCode(() ->
            assertThat(otherCall.get(BOUND.toSeconds(), TimeUnit.SECONDS)).isEqualTo(otherAnswer))
        .as("the other tenant's request")
        .doesNotThrowAnyException();
    softly.assertAll();

    List<T> answers = new ArrayList<>();
    for (Future<T> call : calls) {
      answers.add(call.get(BOUND.toSeconds(), TimeUnit.SECONDS));
    }
    return answers;
  }

  private boolean wholePoolWaitsForStalledCommit() {
    List<String> waits = poolWaits();
    return waits.size() == POOL_SIZE && waits.contains("SyncRep");
  }

  /** Wait events of the pool's sessions that wait for a commit or for a row lock. */
  private static List<String> poolWaits() {
    return admin.queryForList(
        """
        SELECT wait_event FROM pg_stat_activity
        WHERE application_name = ? AND state = 'active'
          AND (wait_event_type = 'Lock' OR wait_event = 'SyncRep')
        ORDER BY wait_event
        """,
        String.class,
        POOL_NAME);
  }

  /** Makes every synchronous commit wait, and returns once one is seen waiting. */
  private void stallCommits() {
    admin.execute("ALTER SYSTEM SET synchronous_standby_names = 'absent_standby'");
    admin.queryForObject("SELECT pg_reload_conf()", Boolean.class);
    JdbcTemplate probe = new JdbcTemplate(session(PROBE_NAME, "on"));
    submit(() -> {
      // The setting reaches the server's processes after the reload: commit until one waits
      while (!Thread.currentThread().isInterrupted()) {
        probe.update("INSERT INTO commit_modes(written, mode) VALUES ('probe', 'on')");
      }
      return null;
    });
    Poll.until(BOUND, "a synchronous commit waiting", () -> sessionsIn("SyncRep") == 1);
  }

  private static int sessionsIn(String waitEvent) {
    return admin.queryForObject(
        "SELECT count(*) FROM pg_stat_activity WHERE wait_event = ?", Integer.class, waitEvent);
  }

  private <T> Future<T> submit(Callable<T> task) {
    Future<T> future = executor.submit(task);
    tasks.add(future);
    return future;
  }

  /** A deferred trigger runs when the commit begins, so it reads the mode the commit uses. */
  private static void recordCommitModes() {
    admin.execute("CREATE TABLE commit_modes (written text NOT NULL, mode text NOT NULL)");
    admin.execute(
        """
        CREATE FUNCTION record_commit_mode() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
          INSERT INTO commit_modes VALUES (TG_TABLE_NAME, current_setting('synchronous_commit'));
          RETURN NULL;
        END
        $$
        """);
    admin.execute(
        """
        CREATE CONSTRAINT TRIGGER record_commit_mode AFTER INSERT OR UPDATE
        ON project_request_limits DEFERRABLE INITIALLY DEFERRED
        FOR EACH ROW EXECUTE FUNCTION record_commit_mode()
        """);
    admin.execute(
        """
        CREATE CONSTRAINT TRIGGER record_commit_mode AFTER UPDATE
        ON api_keys DEFERRABLE INITIALLY DEFERRED
        FOR EACH ROW EXECUTE FUNCTION record_commit_mode()
        """);
  }

  private static DriverManagerDataSource session(String name, String synchronousCommit) {
    DriverManagerDataSource source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    Properties properties = new Properties();
    properties.setProperty("ApplicationName", name);
    properties.setProperty("options", "-c synchronous_commit=" + synchronousCommit);
    source.setConnectionProperties(properties);
    return source;
  }

  private static ProjectRateLimiter limiter(JdbcTemplate jdbc, int requests) {
    return new ProjectRateLimiter(jdbc, new RateLimitProperties(requests, WINDOW_SECONDS));
  }

  private static ApiKeyAuthService authService(JdbcTemplate jdbc) {
    return new ApiKeyAuthService(jdbc, new SimpleMeterRegistry(), SAMPLING_SECONDS);
  }

  private static int charged(Tenant tenant) {
    return admin.queryForObject(
        "SELECT coalesce(sum(requests), 0) FROM project_request_limits WHERE project_id=?",
        Integer.class,
        tenant.project());
  }

  /** An organization with one project and one never-used key. */
  private static Tenant seedTenant(String name) {
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    String prefix = project.toString().substring(0, 8);
    String rawKey = "hr_live_" + prefix + "_synthetic-secret-abcdefghijklmnop";
    admin.update("INSERT INTO organizations(id,name) VALUES (?,?)", organization, name);
    admin.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        name);
    admin.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,?,?,?)",
        UUID.randomUUID(),
        project,
        name,
        prefix,
        ApiKeyAuthService.sha256(rawKey));
    return new Tenant(project, rawKey);
  }
}
