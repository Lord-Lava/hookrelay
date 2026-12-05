package com.hookrelay.auth;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hookrelay.delivery.repository.AbstractDeliveryIntegrationTest;
import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.time.Poll;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;

/**
 * {@link ApiKeyAuthService} against real PostgreSQL (remediation step R5.3, audit M-13): the
 * sampled {@code last_used_at} write, per-request revocation, the tenant predicate on the write and
 * authentication that survives a failing write. Each test runs on a schema of its own migrated to
 * the latest version; the service is constructed directly with a {@link SimpleMeterRegistry}.
 *
 * <p>A row rewrite is observed two ways: {@code xmin} (PostgreSQL gives every new row version the
 * writing transaction's id, so it changes only when the row is rewritten) and a test-only {@code
 * AFTER UPDATE} row trigger that records every rewrite in {@code api_key_writes}. A row trigger
 * fires once per row version written and never for an {@code UPDATE} that matches no row.
 */
class ApiKeyAuthServiceIntegrationTest extends AbstractDeliveryIntegrationTest {

  private static final int SAMPLING_SECONDS = 60;
  private static final String FAILURE_COUNTER = "hookrelay.auth.last_used_write_failures";

  private SimpleMeterRegistry registry;
  private ListAppender<ILoggingEvent> serviceLogs;

  /** How the seeded key was last used before the test authenticates with it. */
  enum LastUse {
    NEVER,
    BEFORE_WINDOW
  }

  private record SeededKey(UUID id, String rawKey, String secret, String hash) {}

  @BeforeEach
  void setUpAuth() {
    registry = new SimpleMeterRegistry();
    jdbc.execute("CREATE TABLE api_key_writes (key_id uuid NOT NULL, written_at timestamptz)");
    jdbc.execute(
        """
        CREATE FUNCTION record_api_key_write() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
          INSERT INTO api_key_writes(key_id, written_at) VALUES (NEW.id, NEW.last_used_at);
          RETURN NEW;
        END
        $$
        """);
    jdbc.execute(
        """
        CREATE TRIGGER api_keys_record_write AFTER UPDATE ON api_keys
        FOR EACH ROW EXECUTE FUNCTION record_api_key_write()
        """);
    serviceLogs = new ListAppender<>();
    serviceLogs.start();
    ((Logger) LoggerFactory.getLogger(ApiKeyAuthService.class)).addAppender(serviceLogs);
  }

  @AfterEach
  void detachLogs() {
    ((Logger) LoggerFactory.getLogger(ApiKeyAuthService.class)).detachAppender(serviceLogs);
    serviceLogs.stop();
  }

  // ==================== SAMPLING TESTS ====================

  @Test
  void givenKeyUsedWithinSamplingWindow_whenAuthenticate_thenRowVersionUnchanged() {
    // Given: a key last used 5 s ago, well inside the 60 s sampling window
    SeededKey key = seedKey(project, "insidewin");
    setLastUsedSecondsAgo(key.id(), 5);
    String versionBefore = rowVersion(key.id());
    OffsetDateTime lastUsedBefore = lastUsedAt(key.id());
    clearWrites();

    // When: fifty sequential authentications
    ApiKeyAuthService service = service(SAMPLING_SECONDS);
    for (int i = 0; i < 50; i++) {
      assertThat(service.authenticate(key.rawKey())).contains(identity(project, key));
    }

    // Then: the row was never rewritten
    assertThat(rowVersion(key.id())).isEqualTo(versionBefore);
    assertThat(lastUsedAt(key.id())).isEqualTo(lastUsedBefore);
    assertThat(writes(key.id())).isZero();
  }

  @Test
  void givenNeverUsedKey_whenAuthenticate_thenLastUsedAtSet() {
    // Given: a key that has never been used
    SeededKey key = seedKey(project, "neverused");
    assertThat(lastUsedAt(key.id())).isNull();

    // When
    Optional<ProjectIdentity> identity = service(SAMPLING_SECONDS).authenticate(key.rawKey());

    // Then: last_used_at is the database clock of this request, written once
    assertThat(identity).contains(identity(project, key));
    assertThat(lastUsedAt(key.id())).isNotNull();
    assertThat(secondsSinceLastUse(key.id())).isBetween(0.0, 5.0);
    assertThat(writes(key.id())).isEqualTo(1);
  }

  @Test
  void givenNeverUsedKey_whenAuthenticatedFiftyTimes_thenRowRewrittenAtMostOnce() {
    // Given
    SeededKey key = seedKey(project, "fiftyseq");
    String versionBefore = rowVersion(key.id());
    ApiKeyAuthService service = service(SAMPLING_SECONDS);

    // When: fifty sequential authentications inside one sampling window
    for (int i = 0; i < 50; i++) {
      assertThat(service.authenticate(key.rawKey())).contains(identity(project, key));
    }

    // Then: the first use wrote the row; the other 49 did not
    assertThat(writes(key.id())).isEqualTo(1);
    assertThat(rowVersion(key.id())).isNotEqualTo(versionBefore);
    assertThat(lastUsedAt(key.id())).isNotNull();
  }

  @ParameterizedTest(name = "window {0} s, last used {1} s ago")
  @CsvSource({"60, 120", "1, 5", "3600, 3700"})
  void givenKeyUsedBeforeSamplingWindow_whenAuthenticate_thenLastUsedAtAdvances(
      int samplingSeconds, int lastUsedSecondsAgo) {
    // Given: a key last used before the configured window began
    SeededKey key = seedKey(project, "beforewin");
    setLastUsedSecondsAgo(key.id(), lastUsedSecondsAgo);
    OffsetDateTime lastUsedBefore = lastUsedAt(key.id());
    String versionBefore = rowVersion(key.id());
    clearWrites();

    // When
    Optional<ProjectIdentity> identity = service(samplingSeconds).authenticate(key.rawKey());

    // Then: one rewrite moved last_used_at to the database clock of this request
    assertThat(identity).contains(identity(project, key));
    assertThat(lastUsedAt(key.id())).isAfter(lastUsedBefore);
    assertThat(secondsSinceLastUse(key.id())).isBetween(0.0, 5.0);
    assertThat(rowVersion(key.id())).isNotEqualTo(versionBefore);
    assertThat(writes(key.id())).isEqualTo(1);
  }

  // ==================== CONCURRENCY TESTS ====================

  @ParameterizedTest
  @EnumSource(LastUse.class)
  void givenConcurrentAuthenticationsOfOneKey_whenWriteIsDue_thenRowRewrittenExactlyOnce(
      LastUse lastUse) throws Exception {
    // Given: a key whose write is due (never used, or last used before the window)
    SeededKey key = seedKey(project, "racing" + lastUse.ordinal());
    ApiKeyAuthService service = service(SAMPLING_SECONDS);

    for (int round = 0; round < 5; round++) {
      if (lastUse == LastUse.NEVER) {
        jdbc.update("UPDATE api_keys SET last_used_at = NULL WHERE id = ?", key.id());
      } else {
        setLastUsedSecondsAgo(key.id(), 120);
      }
      clearWrites();

      // When: sixteen authentications released together
      List<Optional<ProjectIdentity>> results =
          Races.race(16, () -> service.authenticate(key.rawKey()));

      // Then: every request authenticated; the conditional UPDATE serialised on the row lock and
      // every racer after the first re-checked the predicate against the new row version
      assertThat(results)
          .hasSize(16)
          .allSatisfy(r -> assertThat(r).contains(identity(project, key)));
      assertThat(writes(key.id())).as("round %d", round).isEqualTo(1);
      assertThat(secondsSinceLastUse(key.id())).isBetween(0.0, 5.0);
    }
  }

  @Test
  void givenRowLockedByConcurrentWriter_whenAuthenticationsWaitThenProceed_thenNoneRewritesRow()
      throws Exception {
    // Given: a key due for a write, and a foreign transaction that has just written last_used_at
    // and still holds the row lock
    SeededKey key = seedKey(project, "lockheld");
    setLastUsedSecondsAgo(key.id(), 120);
    clearWrites();
    ApiKeyAuthService service = service(SAMPLING_SECONDS);
    int waiters = 8;
    ExecutorService executor = Executors.newFixedThreadPool(waiters);
    List<Future<Optional<ProjectIdentity>>> results = new ArrayList<>();
    try (Connection holder = source.getConnection()) {
      holder.setAutoCommit(false);
      try (PreparedStatement write =
          holder.prepareStatement("UPDATE api_keys SET last_used_at = now() WHERE id = ?")) {
        write.setObject(1, key.id());
        assertThat(write.executeUpdate()).isEqualTo(1);
      }

      // When: eight authentications pass the lookup and queue on the row lock for their write
      for (int i = 0; i < waiters; i++) {
        results.add(executor.submit(() -> service.authenticate(key.rawKey())));
      }
      Poll.until(
          Duration.ofSeconds(20),
          waiters + " sampled writes waiting for the api_keys row lock",
          () -> sampledWritesWaitingForLock() == waiters);
      holder.commit();

      // Then: every request authenticated, and each waiter re-checked the predicate against the
      // committed row version and skipped its write; only the foreign writer's version exists
      for (Future<Optional<ProjectIdentity>> result : results) {
        assertThat(result.get(Races.TIMEOUT_SECONDS, TimeUnit.SECONDS))
            .contains(identity(project, key));
      }
      assertThat(writes(key.id())).isEqualTo(1);
    } finally {
      // The holder connection is closed first, which releases the row lock; then the waiters are
      // stopped within a bound instead of ExecutorService.close()'s unbounded wait (PR #26)
      BoundedShutdown.stopOrFail(executor, Duration.ofSeconds(10), results);
    }
  }

  // ==================== REVOCATION AND TENANT TESTS ====================

  @Test
  void givenRevokedKey_whenAuthenticate_thenEmptyAndNoWrite() {
    // Given: a revoked key whose write would otherwise be due
    SeededKey key = seedKey(project, "revoked");
    setLastUsedSecondsAgo(key.id(), 120);
    jdbc.update("UPDATE api_keys SET revoked_at = now() WHERE id = ?", key.id());
    String versionBefore = rowVersion(key.id());
    OffsetDateTime lastUsedBefore = lastUsedAt(key.id());
    clearWrites();

    // When
    Optional<ProjectIdentity> identity = service(SAMPLING_SECONDS).authenticate(key.rawKey());

    // Then: rejected by the lookup, and the row is untouched
    assertThat(identity).isEmpty();
    assertThat(rowVersion(key.id())).isEqualTo(versionBefore);
    assertThat(lastUsedAt(key.id())).isEqualTo(lastUsedBefore);
    assertThat(writes(key.id())).isZero();
  }

  @Test
  void givenCrossProjectKeyId_whenAuthenticate_thenNoWriteToForeignRow() {
    // Given: keys of two projects, both due for a write
    UUID foreignProject = UUID.randomUUID();
    seedProject(foreignProject, organizationId, foreignProject.toString());
    SeededKey own = seedKey(project, "ownkey");
    SeededKey foreign = seedKey(foreignProject, "foreignkey");
    setLastUsedSecondsAgo(own.id(), 120);
    setLastUsedSecondsAgo(foreign.id(), 120);
    String foreignVersion = rowVersion(foreign.id());
    OffsetDateTime foreignLastUsed = lastUsedAt(foreign.id());
    clearWrites();

    // When: the own key authenticates
    Optional<ProjectIdentity> identity = service(SAMPLING_SECONDS).authenticate(own.rawKey());

    // Then: the identity is the own project's and only the own row was written
    assertThat(identity).contains(identity(project, own));
    assertThat(writes(own.id())).isEqualTo(1);
    assertThat(writes(foreign.id())).isZero();
    assertThat(rowVersion(foreign.id())).isEqualTo(foreignVersion);
    assertThat(lastUsedAt(foreign.id())).isEqualTo(foreignLastUsed);
    assertThat(totalWrites()).isEqualTo(1);
  }

  // ==================== WRITE FAILURE TESTS ====================

  @Test
  void givenLastUsedWriteFails_whenAuthenticate_thenIdentityReturnedAndFailureCounted() {
    // Given: a never-used key and a constraint that rejects every last_used_at write
    SeededKey key = seedKey(project, "failwrite");
    jdbc.execute(
        "ALTER TABLE api_keys ADD CONSTRAINT ck_test_last_used_unwritable"
            + " CHECK (last_used_at IS NULL)");
    try {
      // When
      Optional<ProjectIdentity> identity = service(SAMPLING_SECONDS).authenticate(key.rawKey());

      // Then: authentication succeeds, the failure is counted and logged without key material
      assertThat(identity).contains(identity(project, key));
      assertThat(lastUsedAt(key.id())).isNull();
      assertThat(registry.get(FAILURE_COUNTER).counter().count()).isEqualTo(1.0);
      List<ILoggingEvent> warnings =
          serviceLogs.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
      assertThat(warnings).hasSize(1);
      ILoggingEvent warning = warnings.getFirst();
      assertThat(warning.getFormattedMessage())
          .contains(key.id().toString())
          .doesNotContain(key.rawKey(), key.secret(), key.hash());
      assertThat(warning.getThrowableProxy()).as("no exception text (it names the row)").isNull();
    } finally {
      jdbc.execute("ALTER TABLE api_keys DROP CONSTRAINT ck_test_last_used_unwritable");
    }
  }

  // ==================== HELPERS ====================

  private ApiKeyAuthService service(int samplingSeconds) {
    return new ApiKeyAuthService(jdbc, registry, samplingSeconds);
  }

  private SeededKey seedKey(UUID projectId, String prefix) {
    UUID id = UUID.randomUUID();
    String secret = UUID.randomUUID().toString().replace("-", "");
    String rawKey = "hr_live_" + prefix + "_" + secret;
    String hash = ApiKeyAuthService.sha256(rawKey);
    jdbc.update(
        "INSERT INTO api_keys(id, project_id, name, key_prefix, key_hash) VALUES (?, ?, 'r53', ?, ?)",
        id,
        projectId,
        prefix,
        hash);
    return new SeededKey(id, rawKey, secret, hash);
  }

  private ProjectIdentity identity(UUID projectId, SeededKey key) {
    return new ProjectIdentity(organizationId, projectId, new ApiKeyActor(key.id()));
  }

  private void setLastUsedSecondsAgo(UUID keyId, int seconds) {
    jdbc.update(
        "UPDATE api_keys SET last_used_at = now() - make_interval(secs => ?) WHERE id = ?",
        seconds,
        keyId);
  }

  private String rowVersion(UUID keyId) {
    return jdbc.queryForObject("SELECT xmin::text FROM api_keys WHERE id = ?", String.class, keyId);
  }

  private OffsetDateTime lastUsedAt(UUID keyId) {
    return jdbc.queryForObject(
        "SELECT last_used_at FROM api_keys WHERE id = ?", OffsetDateTime.class, keyId);
  }

  private double secondsSinceLastUse(UUID keyId) {
    return jdbc.queryForObject(
        "SELECT extract(epoch FROM clock_timestamp() - last_used_at)::float8 FROM api_keys"
            + " WHERE id = ?",
        Double.class,
        keyId);
  }

  /**
   * Other backends blocked on a lock inside a {@code last_used_at} UPDATE. The lock holder never
   * waits, so only the service's writes match.
   */
  private int sampledWritesWaitingForLock() {
    return jdbc.queryForObject(
        """
        SELECT count(*) FROM pg_stat_activity
        WHERE datname = current_database() AND pid <> pg_backend_pid()
          AND wait_event_type = 'Lock' AND query LIKE '%UPDATE api_keys SET last_used_at = now()%'
        """,
        Integer.class);
  }

  private void clearWrites() {
    jdbc.update("DELETE FROM api_key_writes");
  }

  private int writes(UUID keyId) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM api_key_writes WHERE key_id = ?", Integer.class, keyId);
  }

  private int totalWrites() {
    return jdbc.queryForObject("SELECT count(*) FROM api_key_writes", Integer.class);
  }
}
