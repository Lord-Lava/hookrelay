package com.hookrelay.delivery.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.mock;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hookrelay.delivery.application.DeliveryDispatcher;
import com.hookrelay.delivery.application.DeliveryDispatcherProperties;
import com.hookrelay.delivery.application.DeliveryWorker;
import com.hookrelay.delivery.application.DispatchControlService;
import com.hookrelay.delivery.application.NoOpDeliveryMutationListener;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.AttemptStart;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryErrorCodes;
import com.hookrelay.delivery.domain.DeliveryPolicy;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.time.MutableClock;
import com.hookrelay.testsupport.time.Poll;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.transaction.support.TransactionTemplate;

class DeliveryStoreIntegrationTest extends AbstractDeliveryIntegrationTest {
  private FanoutStore fanouts;
  private UUID foreignProject;
  private final DeliveryPolicy policy = new DeliveryPolicy("v1", 8, Duration.ofHours(24));
  private final byte[] body = "{\"data\":{}}".getBytes(StandardCharsets.UTF_8);

  @BeforeEach
  protected void setUp() {
    super.setUp();
    foreignProject = UUID.randomUUID();
    seedProject(foreignProject, organizationId, foreignProject.toString());
    fanouts = new FanoutStore(jdbc, tx);
    jdbc.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,signing_secret_key_version)
        VALUES (?,?,'https://8.8.8.8/test','synthetic-ciphertext',?,'v1')
        """,
        endpoint,
        project,
        new byte[12]);
  }

  private Delivery create() {
    fanouts.create(project, event, List.of(endpoint), body, policy);
    return deliveries.list(project, 100, 0).getFirst();
  }

  private Delivery claim(UUID id) {
    return deliveries.claim(project, id, "test-worker", Duration.ofSeconds(60)).orElseThrow();
  }

  @Test
  void createsSnapshotDeliveryAndInitialCycleAtomically() {
    var d = create();
    assertThat(d.status()).isEqualTo(DeliveryStatus.PENDING);
    assertThat(d.attemptCount()).isZero();
    assertThat(d.destinationUrl()).isEqualTo("https://8.8.8.8/test");
    assertThat(deliveries.cycles(project, d.id(), 100, 0)).hasSize(1);
    assertThat(fanouts.find(project, event).orElseThrow().body()).isEqualTo(body);
    jdbc.update(
        "UPDATE endpoints SET url='https://8.8.8.8/new' WHERE project_id=? AND id=?",
        project,
        endpoint);
    assertThat(deliveries.find(project, d.id()).orElseThrow().destinationUrl()).endsWith("/test");
  }

  @Test
  void zeroRecipientsRemainFinalWhenReplayedWithNewRecipients() {
    fanouts.create(project, event, List.of(), body, policy);
    var replay =
        fanouts.create(
            project, event, List.of(endpoint), "{}".getBytes(StandardCharsets.UTF_8), policy);
    assertThat(replay.recipientCount()).isZero();
    assertThat(replay.body()).isEqualTo(body);
    assertThat(deliveries.list(project, 100, 0)).isEmpty();
  }

  @Test
  void concurrentFanoutsCreateOnePairAndOneCycle() throws Exception {
    Races.race(4, () -> fanouts.create(project, event, List.of(endpoint), body, policy));
    assertThat(deliveries.list(project, 100, 0)).hasSize(1);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM delivery_cycles", Integer.class))
        .isEqualTo(1);
  }

  @Test
  void rollbackIncludesTheMarkerAndAllChildren() {
    tx.executeWithoutResult(status -> {
      create();
      status.setRollbackOnly();
    });
    assertThat(fanouts.find(project, event)).isEmpty();
    assertThat(deliveries.list(project, 100, 0)).isEmpty();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM delivery_cycles", Integer.class)).isZero();
  }

  @Test
  void rejectsForeignOrInactiveRecipientsWithoutPartialWrites() {
    UUID foreignEndpoint = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,enabled) VALUES (?,?,'https://8.8.4.4/','',false)
        """,
        foreignEndpoint,
        foreignProject);
    assertThatThrownBy(
            () -> fanouts.create(project, event, List.of(endpoint, foreignEndpoint), body, policy))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(fanouts.find(project, event)).isEmpty();
    assertThat(deliveries.list(project, 100, 0)).isEmpty();
    assertThatThrownBy(() -> fanouts.create(foreignProject, event, List.of(), body, policy))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void crossTenantReadsAndMutationsAreDenied() {
    Delivery d = claim(create().id());
    var a =
        deliveries
            .startAttempt(project, d.id(), d.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    assertThat(deliveries.find(foreignProject, d.id())).isEmpty();
    assertThat(deliveries.list(foreignProject, 100, 0)).isEmpty();
    assertThat(deliveries.attempts(foreignProject, d.id(), 100, 0)).isEmpty();
    assertThat(deliveries.cycles(foreignProject, d.id(), 100, 0)).isEmpty();
    assertThat(fanouts.find(foreignProject, event)).isEmpty();
    assertThat(deliveries.claim(foreignProject, d.id(), "other", Duration.ofSeconds(60))).isEmpty();
    assertThat(
            deliveries
                .startAttempt(foreignProject, d.id(), d.leaseToken(), Duration.ZERO)
                .attempt())
        .isEmpty();
    assertThat(
            deliveries.finishAttempt(
                foreignProject,
                d.id(),
                d.leaseToken(),
                a.id(),
                AttemptOutcome.SUCCEEDED,
                200,
                1,
                null,
                null))
        .isFalse();
    assertThat(deliveries.recoverExpired(foreignProject, d.id(), d.leaseToken())).isFalse();
    assertThat(deliveries.cancel(foreignProject, d.id(), "CANCELLED")).isFalse();
    assertThat(deliveries.expireHorizon(foreignProject, d.id())).isFalse();
    assertThat(deliveries.find(project, d.id()).orElseThrow().status())
        .isEqualTo(DeliveryStatus.IN_PROGRESS);
  }

  @Test
  void onlyOneConcurrentClaimAndStartSucceeds() throws Exception {
    UUID id = create().id();
    var claims = Races.race(4, () -> deliveries.claim(project, id, "test", Duration.ofSeconds(60)));
    assertThat(claims.stream().filter(Optional::isPresent).count()).isEqualTo(1);
    var d = deliveries.find(project, id).orElseThrow();
    var starts =
        Races.race(
            4, () -> deliveries.startAttempt(project, id, d.leaseToken(), Duration.ZERO).attempt());
    assertThat(starts.stream().filter(Optional::isPresent).count()).isEqualTo(1);
    assertThat(deliveries.find(project, id).orElseThrow().attemptCount()).isEqualTo(1);
  }

  @Test
  void concurrentCompletionsFinalizeExactlyOneStoredResult() throws Exception {
    Delivery d = claim(create().id());
    var a =
        deliveries
            .startAttempt(project, d.id(), d.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    var results =
        Races.race(
            4,
            () ->
                deliveries.finishAttempt(
                    project,
                    d.id(),
                    d.leaseToken(),
                    a.id(),
                    AttemptOutcome.SUCCEEDED,
                    204,
                    12,
                    null,
                    null));
    assertThat(results.stream().filter(Boolean::booleanValue).count()).isEqualTo(1);
    assertThat(deliveries.attempts(project, d.id(), 100, 0)).hasSize(1);
    assertThat(deliveries.cycles(project, d.id(), 100, 0).getFirst().terminalStatus())
        .isEqualTo(DeliveryStatus.DELIVERED);
  }

  @Test
  void successFinalizesAttemptDeliveryAndCycleWithoutAllowingAnotherClaim() {
    Delivery d = claim(create().id());
    assertThat(d.attemptCount()).isZero();
    var a =
        deliveries
            .startAttempt(project, d.id(), d.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    assertThat(
            deliveries.finishAttempt(
                project,
                d.id(),
                d.leaseToken(),
                a.id(),
                AttemptOutcome.SUCCEEDED,
                204,
                12,
                null,
                null))
        .isTrue();
    assertThat(
            deliveries.finishAttempt(
                project,
                d.id(),
                d.leaseToken(),
                a.id(),
                AttemptOutcome.SUCCEEDED,
                204,
                12,
                null,
                null))
        .isFalse();
    var completed = deliveries.find(project, d.id()).orElseThrow();
    assertThat(completed.status()).isEqualTo(DeliveryStatus.DELIVERED);
    assertThat(completed.leaseToken()).isNull();
    assertThat(completed.nextAttemptAt()).isNull();
    assertThat(deliveries.attempts(project, d.id(), 100, 0).getFirst().outcome())
        .isEqualTo(AttemptOutcome.SUCCEEDED);
    assertThat(deliveries.cycles(project, d.id(), 100, 0).getFirst().terminalStatus())
        .isEqualTo(DeliveryStatus.DELIVERED);
    assertThat(deliveries.claim(project, d.id(), "test", Duration.ofSeconds(60))).isEmpty();
  }

  @Test
  void expiredWorkerCannotStartOrCompleteAndRecoveryFencesItsToken() {
    Delivery d = claim(create().id());
    var a =
        deliveries
            .startAttempt(project, d.id(), d.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    jdbc.update(
        "UPDATE deliveries SET lease_expires_at=clock_timestamp()-interval '1 second' WHERE project_id=? AND id=?",
        project,
        d.id());
    assertThat(deliveries.startAttempt(project, d.id(), d.leaseToken(), Duration.ZERO).attempt())
        .isEmpty();
    assertThat(
            deliveries.finishAttempt(
                project,
                d.id(),
                d.leaseToken(),
                a.id(),
                AttemptOutcome.SUCCEEDED,
                200,
                1,
                null,
                null))
        .isFalse();
    assertThat(deliveries.recoverExpired(project, d.id(), d.leaseToken())).isTrue();
    assertThat(deliveries.attempts(project, d.id(), 100, 0).getFirst().outcome())
        .isEqualTo(AttemptOutcome.UNKNOWN);
    jdbc.update(
        "UPDATE deliveries SET next_attempt_at=clock_timestamp() WHERE project_id=? AND id=?",
        project,
        d.id());
    Delivery next = claim(d.id());
    assertThat(next.leaseToken()).isNotEqualTo(d.leaseToken());
    assertThat(deliveries.startAttempt(project, d.id(), d.leaseToken(), Duration.ZERO).attempt())
        .isEmpty();
    assertThat(
            deliveries
                .startAttempt(project, d.id(), next.leaseToken(), Duration.ZERO)
                .attempt()
                .orElseThrow()
                .attemptNumber())
        .isEqualTo(2);
  }

  @Test
  void cancellationWinsOverLateCompletionAndRetainsDeletedEndpointHistory() {
    Delivery d = claim(create().id());
    var a =
        deliveries
            .startAttempt(project, d.id(), d.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    jdbc.update(
        "UPDATE endpoints SET deleted_at=clock_timestamp() WHERE project_id=? AND id=?",
        project,
        endpoint);
    assertThat(deliveries.cancel(project, d.id(), "ENDPOINT_DELETED")).isTrue();
    assertThat(
            deliveries.finishAttempt(
                project,
                d.id(),
                d.leaseToken(),
                a.id(),
                AttemptOutcome.SUCCEEDED,
                200,
                1,
                null,
                null))
        .isFalse();
    assertThat(deliveries.find(project, d.id()).orElseThrow().status())
        .isEqualTo(DeliveryStatus.CANCELLED);
    assertThat(deliveries.attempts(project, d.id(), 100, 0)).hasSize(1);
  }

  @Test
  void disabledEndpointCannotBeClaimedOrStarted() {
    Delivery d = create();
    jdbc.update(
        "UPDATE endpoints SET enabled=false WHERE project_id=? AND id=?", project, endpoint);
    assertThat(deliveries.claim(project, d.id(), "test", Duration.ofSeconds(60))).isEmpty();
    jdbc.update("UPDATE endpoints SET enabled=true WHERE project_id=? AND id=?", project, endpoint);
    Delivery claimed = claim(d.id());
    jdbc.update(
        "UPDATE endpoints SET enabled=false WHERE project_id=? AND id=?", project, endpoint);
    assertThat(
            deliveries.startAttempt(project, d.id(), claimed.leaseToken(), Duration.ZERO).attempt())
        .isEmpty();
  }

  @Test
  void databaseRejectsCrossProjectReferencesInvalidStateAndRawResponseStorage() {
    Delivery d = create();
    assertThatThrownBy(() ->
            jdbc.update("UPDATE deliveries SET project_id=? WHERE id=?", foreignProject, d.id()))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> jdbc.update("UPDATE deliveries SET status='OTHER' WHERE id=?", d.id()))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(
            () -> jdbc.update("UPDATE deliveries SET status='IN_PROGRESS' WHERE id=?", d.id()))
        .isInstanceOf(DataIntegrityViolationException.class);
    Delivery claimed = claim(d.id());
    var a =
        deliveries
            .startAttempt(project, d.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    assertThatThrownBy(() ->
            jdbc.update(
                "UPDATE delivery_attempts SET response_body='private data' WHERE id=?", a.id()))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() ->
            jdbc.update(
                "UPDATE delivery_attempts SET project_id=? WHERE id=?", foreignProject, a.id()))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void failedResultTransactionRollsBackAttemptAndStatusTogether() {
    Delivery d = claim(create().id());
    var a =
        deliveries
            .startAttempt(project, d.id(), d.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    tx.executeWithoutResult(status -> {
      assertThat(
              deliveries.finishAttempt(
                  project,
                  d.id(),
                  d.leaseToken(),
                  a.id(),
                  AttemptOutcome.PERMANENT_FAILURE,
                  400,
                  1,
                  "HTTP_4XX",
                  null))
          .isTrue();
      status.setRollbackOnly();
    });
    assertThat(deliveries.find(project, d.id()).orElseThrow().status())
        .isEqualTo(DeliveryStatus.IN_PROGRESS);
    assertThat(deliveries.attempts(project, d.id(), 100, 0).getFirst().outcome())
        .isEqualTo(AttemptOutcome.STARTED);
    assertThat(deliveries.cycles(project, d.id(), 100, 0).getFirst().terminalStatus()).isNull();
  }

  @Test
  void retryResultPersistsDueTimeAndFinalAttemptExhaustsBudget() {
    fanouts.create(
        project, event, List.of(endpoint), body, new DeliveryPolicy("v1", 2, Duration.ofHours(1)));
    Delivery d = claim(deliveries.list(project, 100, 0).getFirst().id());
    var first =
        deliveries
            .startAttempt(project, d.id(), d.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    Instant due = Instant.now().plusSeconds(60).truncatedTo(ChronoUnit.MICROS);
    assertThat(
            deliveries.finishAttempt(
                project,
                d.id(),
                d.leaseToken(),
                first.id(),
                AttemptOutcome.RETRYABLE_FAILURE,
                503,
                10,
                "HTTP_5XX",
                due))
        .isTrue();
    var scheduled = deliveries.find(project, d.id()).orElseThrow();
    assertThat(scheduled.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(scheduled.nextAttemptAt()).isEqualTo(due.truncatedTo(ChronoUnit.MICROS));
    assertThat(deliveries.claim(project, d.id(), "too-early", Duration.ofSeconds(60))).isEmpty();
    jdbc.update(
        "UPDATE deliveries SET next_attempt_at=clock_timestamp() WHERE project_id=? AND id=?",
        project,
        d.id());
    Delivery next = claim(d.id());
    var second =
        deliveries
            .startAttempt(project, d.id(), next.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    assertThat(
            deliveries.finishAttempt(
                project,
                d.id(),
                next.leaseToken(),
                second.id(),
                AttemptOutcome.RETRYABLE_FAILURE,
                503,
                10,
                "HTTP_5XX",
                due))
        .isTrue();
    assertThat(deliveries.find(project, d.id()).orElseThrow().status())
        .isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(deliveries.attempts(project, d.id(), 100, 0)).hasSize(2);
    assertThat(deliveries.cycles(project, d.id(), 100, 0).getFirst().terminalStatus())
        .isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(deliveries.claim(project, d.id(), "exhausted", Duration.ofSeconds(60))).isEmpty();
  }

  @Test
  void givenSlowStartedAttemptCheck_whenRemainingLeaseDropsBelowBudget_thenClaimHandedBack() {
    // Given: a 10 s claim with 9 s attempt budget (1 s headroom before preflight queries),
    // stalled 1.5 s on the started-attempt check so ~8.5 s remain on the DB clock afterward
    Delivery claimed =
        deliveries
            .claim(project, create().id(), "test-worker", Duration.ofSeconds(10))
            .orElseThrow();
    DeliveryStore delayedStore = storeWithDelayDuringStartedAttemptQuery(1.5);

    // When
    AttemptStart result =
        delayedStore.startAttempt(
            project, claimed.id(), claimed.leaseToken(), Duration.ofSeconds(9));

    // Then: startAttempt reads the DB clock after the delay and hands the claim back
    assertThat(result)
        .isInstanceOfSatisfying(
            AttemptStart.LeaseBudgetExhausted.class,
            exhausted -> {
              assertThat(exhausted.leaseLeft()).isPositive().isLessThan(Duration.ofSeconds(9));
              assertThat(exhausted.leaseBudget()).isEqualTo(Duration.ofSeconds(9));
            });
    Delivery row = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(row.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(row.lastErrorCode()).isEqualTo(DeliveryErrorCodes.LEASE_BUDGET_EXHAUSTED);
    assertThat(row.attemptCount()).isZero();
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0)).isEmpty();
  }

  @Test
  void givenSlowStartedAttemptCheck_whenLeaseExpiresDuringCheck_thenNotStarted() {
    // Given: a 1 s claim whose lease expires during the 1.5 s started-attempt query
    Delivery claimed =
        deliveries
            .claim(project, create().id(), "test-worker", Duration.ofSeconds(1))
            .orElseThrow();
    DeliveryStore delayedStore = storeWithDelayDuringStartedAttemptQuery(1.5);

    // When
    AttemptStart result =
        delayedStore.startAttempt(
            project, claimed.id(), claimed.leaseToken(), Duration.ofSeconds(5));

    // Then: expired claims are refused as NOT_STARTED rather than handed back as budget exhausted
    assertThat(result).isEqualTo(AttemptStart.NOT_STARTED);
    Delivery row = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(row.status()).isEqualTo(DeliveryStatus.IN_PROGRESS);
    assertThat(row.leaseToken()).isEqualTo(claimed.leaseToken());
    assertThat(row.attemptCount()).isZero();
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0)).isEmpty();
  }

  private DeliveryStore storeWithDelayDuringStartedAttemptQuery(double delaySeconds) {
    JdbcTemplate delayedJdbc =
        new JdbcTemplate(source) {
          @Override
          public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
            if (sql.contains("FROM delivery_attempts") && sql.contains("outcome='STARTED'")) {
              super.queryForObject("SELECT pg_sleep(?)", Object.class, delaySeconds);
            }
            return super.queryForObject(sql, requiredType, args);
          }
        };
    return new DeliveryStore(delayedJdbc, tx, retryScheduler, new NoOpDeliveryMutationListener());
  }

  @Test
  void abandonedClaimBeforeStartConsumesNoAttempt() {
    Delivery d = claim(create().id());
    jdbc.update(
        "UPDATE deliveries SET lease_expires_at=clock_timestamp()-interval '1 second' WHERE project_id=? AND id=?",
        project,
        d.id());
    assertThat(deliveries.recoverExpired(project, d.id(), d.leaseToken())).isTrue();
    assertThat(deliveries.recoverExpired(project, d.id(), d.leaseToken())).isFalse();
    assertThat(deliveries.find(project, d.id()).orElseThrow().attemptCount()).isZero();
    assertThat(deliveries.attempts(project, d.id(), 100, 0)).isEmpty();
  }

  @Test
  void expiresDisabledPendingWorkWithoutInventingAttempts() {
    Delivery d = create();
    assertThat(deliveries.expireHorizon(project, d.id())).isFalse();
    jdbc.update(
        "UPDATE endpoints SET enabled=false WHERE project_id=? AND id=?", project, endpoint);
    tx.executeWithoutResult(status -> {
      jdbc.update(
          """
          UPDATE deliveries SET cycle_started_at=clock_timestamp()-interval '2 hours',
          cycle_deadline=clock_timestamp()-interval '1 hour',next_attempt_at=clock_timestamp()-interval '90 minutes'
          WHERE project_id=? AND id=?
          """,
          project,
          d.id());
      jdbc.update(
          """
          UPDATE delivery_cycles SET started_at=clock_timestamp()-interval '2 hours',deadline=clock_timestamp()-interval '1 hour'
          WHERE project_id=? AND delivery_id=?
          """,
          project,
          d.id());
    });
    assertThat(deliveries.expireHorizon(project, d.id())).isTrue();
    assertThat(deliveries.expireHorizon(project, d.id())).isFalse();
    assertThat(deliveries.find(project, d.id()).orElseThrow().status())
        .isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(deliveries.find(project, d.id()).orElseThrow().lastErrorCode())
        .isEqualTo("ENDPOINT_DISABLED_HORIZON_EXPIRED");
    assertThat(deliveries.attempts(project, d.id(), 100, 0)).isEmpty();
  }

  @Test
  void databaseEnforcesPairUniquenessAndRequiresInitialCycleAtCommit() {
    Delivery d = create();
    assertThatThrownBy(() ->
            jdbc.update(
                """
                INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,attempt_count,
                  next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,cycle_deadline,policy_version,max_attempts)
                SELECT ?,project_id,event_id,endpoint_id,destination_url,status,attempt_count,next_attempt_at,
                  cycle_number,cycle_attempt_count,cycle_started_at,cycle_deadline,policy_version,max_attempts
                FROM deliveries WHERE project_id=? AND id=?
                """,
                UUID.randomUUID(),
                project,
                d.id()))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() ->
            jdbc.update(
                "DELETE FROM delivery_cycles WHERE project_id=? AND delivery_id=?",
                project,
                d.id()))
        .isInstanceOf(DataIntegrityViolationException.class);
    // History deletion is explicit: deleting the owning delivery removes attempts/cycles together.
    assertThat(jdbc.update("DELETE FROM deliveries WHERE project_id=? AND id=?", project, d.id()))
        .isEqualTo(1);
    assertThat(deliveries.cycles(project, d.id(), 100, 0)).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void upgradesV7ButRefusesUnexpectedLegacyDeliveryHistory(boolean existingHistory) {
    String legacy = "legacy_" + UUID.randomUUID().toString().replace("-", "");
    jdbc.execute("CREATE SCHEMA " + legacy);
    var legacySource =
        new DriverManagerDataSource(
            postgres.getJdbcUrl()
                + (postgres.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema="
                + legacy,
            postgres.getUsername(),
            postgres.getPassword());
    var old = new JdbcTemplate(legacySource);
    try {
      Flyway.configure()
          .dataSource(legacySource)
          .schemas(legacy)
          .defaultSchema(legacy)
          .target("7")
          .load()
          .migrate();
      UUID org = UUID.randomUUID();
      old.update("INSERT INTO organizations(id,name) VALUES (?,'legacy')", org);
      old.update(
          "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,'legacy','development')",
          project,
          org);
      old.update(
          "INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,enabled) VALUES (?,?,'https://8.8.8.8/','',false)",
          endpoint,
          project);
      old.update(
          "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint) VALUES (?,?,'legacy','{}',?)",
          event,
          project,
          "a".repeat(64));
      var upgrade =
          Flyway.configure().dataSource(legacySource).schemas(legacy).defaultSchema(legacy).load();
      if (existingHistory) {
        old.update(
            "INSERT INTO deliveries(id,event_id,endpoint_id,status) VALUES (?,?,?,'PENDING')",
            UUID.randomUUID(),
            event,
            endpoint);
        assertThatThrownBy(upgrade::migrate).hasStackTraceContaining("operator-reviewed backfill");
        assertThat(old.queryForObject("SELECT count(*) FROM deliveries", Integer.class))
            .isEqualTo(1);
      } else {
        upgrade.migrate();
        assertThat(old.queryForObject("SELECT count(*) FROM deliveries", Integer.class)).isZero();
        assertThat(
                old.queryForObject(
                    "SELECT count(*) FROM events WHERE project_id=? AND id=?",
                    Integer.class,
                    project,
                    event))
            .isEqualTo(1);
        assertThat(
                old.queryForObject(
                    "SELECT count(*) FROM endpoints WHERE project_id=? AND id=?",
                    Integer.class,
                    project,
                    endpoint))
            .isEqualTo(1);
      }
      assertThat(
              old.queryForObject(
                  "SELECT max(version::int) FROM flyway_schema_history WHERE success",
                  Integer.class))
          .isEqualTo(existingHistory ? 7 : 36);
    } finally {
      jdbc.execute("DROP SCHEMA " + legacy + " CASCADE");
    }
  }

  @Test
  void retryHorizonExceededDeadLettersWithoutAttempt() {
    Delivery d = create();
    Instant now = Instant.now();
    tx.executeWithoutResult(status -> {
      jdbc.update(
          """
          UPDATE deliveries SET status='RETRY_SCHEDULED', next_attempt_at=?, cycle_deadline=?,
            cycle_started_at=?
          WHERE project_id=? AND id=?
          """,
          Timestamp.from(now.minusSeconds(120)),
          Timestamp.from(now.minusSeconds(60)),
          Timestamp.from(now.minusSeconds(300)),
          project,
          d.id());
      jdbc.update(
          """
          UPDATE delivery_cycles SET started_at=?, deadline=? WHERE project_id=? AND delivery_id=? AND cycle_number=0
          """,
          Timestamp.from(now.minusSeconds(300)),
          Timestamp.from(now.minusSeconds(60)),
          project,
          d.id());
    });
    assertThat(deliveries.expireHorizon(project, d.id())).isTrue();
    assertThat(deliveries.find(project, d.id()).orElseThrow().status())
        .isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(deliveries.attempts(project, d.id(), 100, 0)).isEmpty();
    assertThat(deliveries.cycles(project, d.id(), 100, 0).getFirst().terminalStatus())
        .isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(deliveries.expireHorizon(project, d.id())).isFalse();
  }

  @Test
  void deadLetteredStatePreservesDiagnosticInfoAndAttemptHistory() {
    Delivery d = create();
    Delivery claimed = claim(d.id());
    var first =
        deliveries
            .startAttempt(project, d.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    Instant due = Instant.now().plusSeconds(60);
    assertThat(
            deliveries.finishAttempt(
                project,
                d.id(),
                claimed.leaseToken(),
                first.id(),
                AttemptOutcome.PERMANENT_FAILURE,
                400,
                10,
                "HTTP_4XX",
                null))
        .isTrue();
    var dead = deliveries.find(project, d.id()).orElseThrow();
    assertThat(dead.status()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(dead.lastErrorCode()).isEqualTo("HTTP_4XX");
    assertThat(dead.terminalAt()).isNotNull();
    assertThat(dead.nextAttemptAt()).isNull();
    assertThat(dead.leaseToken()).isNull();

    var attempts = deliveries.attempts(project, d.id(), 100, 0);
    assertThat(attempts).hasSize(1);
    assertThat(attempts.getFirst().outcome()).isEqualTo(AttemptOutcome.PERMANENT_FAILURE);
    assertThat(attempts.getFirst().httpStatus()).isEqualTo(400);
    assertThat(attempts.getFirst().errorCode()).isEqualTo("HTTP_4XX");
    assertThat(attempts.getFirst().durationMs()).isEqualTo(10L);

    assertThat(
            deliveries.finishAttempt(
                project,
                d.id(),
                claimed.leaseToken(),
                first.id(),
                AttemptOutcome.PERMANENT_FAILURE,
                400,
                10,
                "HTTP_4XX",
                null))
        .isFalse();
    assertThat(deliveries.find(project, d.id()).orElseThrow().status())
        .isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(deliveries.attempts(project, d.id(), 100, 0)).hasSize(1);
  }

  @Test
  void retryableFailureReschedulesAndRestartRecoveryResumes() {
    Delivery d = create();
    Delivery claimed = claim(d.id());
    var first =
        deliveries
            .startAttempt(project, d.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    Instant due = Instant.now().plusSeconds(60);
    assertThat(
            deliveries.finishAttempt(
                project,
                d.id(),
                claimed.leaseToken(),
                first.id(),
                AttemptOutcome.RETRYABLE_FAILURE,
                503,
                10,
                "HTTP_5XX",
                due))
        .isTrue();
    var scheduled = deliveries.find(project, d.id()).orElseThrow();
    assertThat(scheduled.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(scheduled.nextAttemptAt().truncatedTo(ChronoUnit.MILLIS))
        .isEqualTo(due.truncatedTo(ChronoUnit.MILLIS));
    assertThat(deliveries.claim(project, d.id(), "too-early", Duration.ofSeconds(60))).isEmpty();

    jdbc.update(
        "UPDATE deliveries SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE project_id=? AND id=?",
        project,
        d.id());
    DeliveryStore restarted =
        new DeliveryStore(jdbc, tx, retryScheduler, new NoOpDeliveryMutationListener());
    Delivery reclaimed =
        restarted.claim(project, d.id(), "restarted-worker", Duration.ofSeconds(60)).orElseThrow();
    assertThat(reclaimed.leaseToken()).isNotEqualTo(claimed.leaseToken());
    assertThat(reclaimed.status()).isEqualTo(DeliveryStatus.IN_PROGRESS);
    assertThat(reclaimed.nextAttemptAt()).isNull();
  }

  @Test
  void multipleAttemptsPreserveFullHistory() {
    Delivery d = create();
    jdbc.update(
        "UPDATE deliveries SET max_attempts=3 WHERE project_id=? AND id=?", project, d.id());
    jdbc.update(
        "UPDATE delivery_cycles SET max_attempts=3 WHERE project_id=? AND delivery_id=? AND cycle_number=0",
        project,
        d.id());

    Optional<Delivery> claimed =
        deliveries.claim(project, d.id(), "test-worker", Duration.ofSeconds(60));
    assertThat(claimed).isPresent();
    Delivery claim1 = claimed.orElseThrow();
    var a1 =
        deliveries
            .startAttempt(project, d.id(), claim1.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    Instant t1 = Instant.now();
    deliveries.finishAttempt(
        project,
        d.id(),
        claim1.leaseToken(),
        a1.id(),
        AttemptOutcome.RETRYABLE_FAILURE,
        503,
        10,
        "HTTP_5XX",
        t1.plusSeconds(30));

    jdbc.update(
        "UPDATE deliveries SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE project_id=? AND id=?",
        project,
        d.id());
    Optional<Delivery> claimed2 =
        deliveries.claim(project, d.id(), "test-worker", Duration.ofSeconds(60));
    assertThat(claimed2).isPresent();
    Delivery claim2 = claimed2.orElseThrow();
    var a2 =
        deliveries
            .startAttempt(project, d.id(), claim2.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    deliveries.finishAttempt(
        project,
        d.id(),
        claim2.leaseToken(),
        a2.id(),
        AttemptOutcome.RETRYABLE_FAILURE,
        503,
        12,
        "HTTP_5XX",
        Instant.now().plusSeconds(60));

    jdbc.update(
        "UPDATE deliveries SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE project_id=? AND id=?",
        project,
        d.id());
    Optional<Delivery> claimed3 =
        deliveries.claim(project, d.id(), "test-worker", Duration.ofSeconds(60));
    assertThat(claimed3).isPresent();
    Delivery claim3 = claimed3.orElseThrow();
    var a3 =
        deliveries
            .startAttempt(project, d.id(), claim3.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    deliveries.finishAttempt(
        project,
        d.id(),
        claim3.leaseToken(),
        a3.id(),
        AttemptOutcome.PERMANENT_FAILURE,
        503,
        8,
        "HTTP_5XX",
        null);

    var attempts = deliveries.attempts(project, d.id(), 100, 0);
    assertThat(attempts).hasSize(3);
    assertThat(attempts.get(0).attemptNumber()).isEqualTo(1);
    assertThat(attempts.get(0).outcome()).isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
    assertThat(attempts.get(1).attemptNumber()).isEqualTo(2);
    assertThat(attempts.get(2).attemptNumber()).isEqualTo(3);
    assertThat(attempts.get(2).outcome()).isEqualTo(AttemptOutcome.PERMANENT_FAILURE);
    assertThat(deliveries.find(project, d.id()).orElseThrow().status())
        .isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(deliveries.cycles(project, d.id(), 100, 0).getFirst().terminalStatus())
        .isEqualTo(DeliveryStatus.DEAD_LETTERED);
  }

  // ==================== PREFLIGHT RELEASE TESTS ====================

  @Test
  void givenOwnedClaim_whenReleasePreflightFailure_thenRescheduledWithoutAttempt() {
    // Given
    Delivery claimed = claim(create().id());
    // PostgreSQL stores microseconds and pgJDBC rounds a finer instant (half up), so a nanosecond
    // Instant.now() (Linux) could be stored 1 us later than its truncation: pass microseconds
    Instant retryAt = Instant.now().plusSeconds(60).truncatedTo(ChronoUnit.MICROS);

    // When
    boolean released =
        deliveries.releasePreflightFailure(
            project, claimed.id(), claimed.leaseToken(), "SIGNING_UNAVAILABLE", retryAt);

    // Then
    assertThat(released).isTrue();
    Delivery row = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(row.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(row.nextAttemptAt()).isEqualTo(retryAt);
    assertThat(row.lastErrorCode()).isEqualTo("SIGNING_UNAVAILABLE");
    assertThat(row.leaseOwner()).isNull();
    assertThat(row.leaseToken()).isNull();
    assertThat(row.leaseExpiresAt()).isNull();
    assertThat(row.attemptCount()).isZero();
    assertThat(row.cycleAttemptCount()).isZero();
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0)).isEmpty();
  }

  @Test
  void givenStaleLeaseToken_whenReleasePreflightFailure_thenFencedAndRowUnchanged() {
    // Given
    Delivery claimed = claim(create().id());
    Map<String, Object> before = row(claimed.id());

    // When
    boolean released =
        deliveries.releasePreflightFailure(
            project,
            claimed.id(),
            UUID.randomUUID(),
            "SIGNING_UNAVAILABLE",
            Instant.now().plusSeconds(60));

    // Then
    assertThat(released).isFalse();
    assertThat(row(claimed.id())).isEqualTo(before);
  }

  @Test
  void givenExpiredLease_whenReleasePreflightFailure_thenFencedAndLeftForRecovery() {
    // Given
    Delivery claimed = claim(create().id());
    jdbc.update(
        "UPDATE deliveries SET lease_expires_at=clock_timestamp()-interval '1 second' WHERE project_id=? AND id=?",
        project,
        claimed.id());
    Map<String, Object> before = row(claimed.id());

    // When
    boolean released =
        deliveries.releasePreflightFailure(
            project, claimed.id(), claimed.leaseToken(), "SIGNING_UNAVAILABLE", null);

    // Then
    assertThat(released).isFalse();
    assertThat(row(claimed.id())).isEqualTo(before);
  }

  @Test
  void givenForeignProject_whenReleasePreflightFailure_thenFencedAndRowUnchanged() {
    // Given
    Delivery claimed = claim(create().id());
    Map<String, Object> before = row(claimed.id());

    // When
    boolean released =
        deliveries.releasePreflightFailure(
            foreignProject, claimed.id(), claimed.leaseToken(), "SIGNING_UNAVAILABLE", null);

    // Then
    assertThat(released).isFalse();
    assertThat(row(claimed.id())).isEqualTo(before);
  }

  @Test
  void givenStartedAttempt_whenReleasePreflightFailure_thenRefused() {
    // Given
    Delivery claimed = claim(create().id());
    var attempt =
        deliveries
            .startAttempt(project, claimed.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    Map<String, Object> before = row(claimed.id());

    // When
    boolean released =
        deliveries.releasePreflightFailure(
            project,
            claimed.id(),
            claimed.leaseToken(),
            "SIGNING_UNAVAILABLE",
            Instant.now().plusSeconds(60));

    // Then
    assertThat(released).isFalse();
    assertThat(row(claimed.id())).isEqualTo(before);
    var attempts = deliveries.attempts(project, claimed.id(), 100, 0);
    assertThat(attempts).hasSize(1);
    assertThat(attempts.getFirst().id()).isEqualTo(attempt.id());
    assertThat(attempts.getFirst().outcome()).isEqualTo(AttemptOutcome.STARTED);
  }

  @ParameterizedTest(name = "lease {0}")
  @CsvSource({"live, release, SIGNING_UNAVAILABLE", "expired, recovery, LEASE_EXPIRED"})
  void givenConcurrentReleaseAndRecovery_whenRaced_thenExactlyOneTransitionWins(
      String lease, String expectedWinner, String expectedReason) throws Exception {
    // Given: a claim whose lease is pinned live (+1 h) or expired (-1 s) on the DB clock; no
    // attempt was started
    Delivery claimed = claim(create().id());
    jdbc.update(
        "UPDATE deliveries SET lease_expires_at=clock_timestamp() + ?::interval WHERE project_id=? AND id=?",
        lease.equals("live") ? "1 hour" : "-1 second",
        project,
        claimed.id());
    Instant retryAt = Instant.now().plusSeconds(60).truncatedTo(ChronoUnit.MICROS);
    AtomicInteger racer = new AtomicInteger();

    // When: two racers release the claim and two try to recover it with the same token; each
    // reports its role when it changed the row
    List<String> results =
        Races.race(
            4,
            () -> {
              boolean release = racer.getAndIncrement() % 2 == 0;
              boolean changed =
                  release
                      ? deliveries.releasePreflightFailure(
                          project,
                          claimed.id(),
                          claimed.leaseToken(),
                          "SIGNING_UNAVAILABLE",
                          retryAt)
                      : deliveries.recoverExpired(project, claimed.id(), claimed.leaseToken());
              return changed ? (release ? "release" : "recovery") : "fenced";
            });

    // Then: exactly one racer, of the eligible kind, moved the row; no attempt was consumed
    assertThat(results).containsOnlyOnce(expectedWinner).filteredOn("fenced"::equals).hasSize(3);
    Delivery row = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(row.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(row.lastErrorCode()).isEqualTo(expectedReason);
    assertThat(row.attemptCount()).isZero();
    assertThat(row.leaseExpiresAt()).isNull();
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0)).isEmpty();
    assertThat(deliveries.recoverExpiredLeases(500).rows()).isZero();
    assertThat(deliveries.find(project, claimed.id()).orElseThrow()).isEqualTo(row);
    assertThat(deliveries.recoverExpired(project, claimed.id(), claimed.leaseToken())).isFalse();
    assertThat(
            deliveries.releasePreflightFailure(
                project, claimed.id(), claimed.leaseToken(), "SIGNING_UNAVAILABLE", retryAt))
        .isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"signing unavailable", "SIGNING-UNAVAILABLE", ""})
  void givenInvalidErrorCode_whenReleasePreflightFailure_thenRejected(String errorCode) {
    // Given
    Delivery claimed = claim(create().id());
    Map<String, Object> before = row(claimed.id());

    // When / Then
    assertThatThrownBy(() ->
            deliveries.releasePreflightFailure(
                project, claimed.id(), claimed.leaseToken(), errorCode, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(row(claimed.id())).isEqualTo(before);
  }

  @Test
  void givenNullErrorCode_whenReleasePreflightFailure_thenRejected() {
    // Given
    Delivery claimed = claim(create().id());

    // When / Then
    assertThatThrownBy(() ->
            deliveries.releasePreflightFailure(
                project, claimed.id(), claimed.leaseToken(), null, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(deliveries.find(project, claimed.id()).orElseThrow().status())
        .isEqualTo(DeliveryStatus.IN_PROGRESS);
  }

  // ==================== CLAIM RELEASE TESTS ====================

  @Test
  void givenClaimedDelivery_whenReleaseClaimWithToken_thenRetryScheduledDueNowWithoutAttempt() {
    // Given
    Delivery claimed = claim(create().id());

    // When
    Instant before = databaseNow();
    boolean released =
        deliveries.releaseClaim(project, claimed.id(), claimed.leaseToken(), "WORKER_SATURATED");
    Instant after = databaseNow();

    // Then: due again at the database clock, lease cleared, no attempt consumed
    assertThat(released).isTrue();
    Delivery row = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(row.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(row.nextAttemptAt()).isBetween(before, after);
    assertThat(row.lastErrorCode()).isEqualTo("WORKER_SATURATED");
    assertThat(row.leaseOwner()).isNull();
    assertThat(row.leaseToken()).isNull();
    assertThat(row.leaseExpiresAt()).isNull();
    assertThat(row.attemptCount()).isZero();
    assertThat(row.cycleAttemptCount()).isZero();
    assertThat(row.terminalAt()).isNull();
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0)).isEmpty();
    assertThat(deliveries.listDue(after.plusSeconds(1), 100))
        .extracting(Delivery::id)
        .contains(claimed.id());
    assertThat(claim(claimed.id()).status()).isEqualTo(DeliveryStatus.IN_PROGRESS);
  }

  @Test
  void givenStaleToken_whenReleaseClaim_thenFalse() {
    // Given
    Delivery claimed = claim(create().id());
    Map<String, Object> before = row(claimed.id());

    // When
    boolean released =
        deliveries.releaseClaim(project, claimed.id(), UUID.randomUUID(), "WORKER_SATURATED");

    // Then
    assertThat(released).isFalse();
    assertThat(row(claimed.id())).isEqualTo(before);
  }

  @Test
  void givenForeignProject_whenReleaseClaim_thenFalseAndRowUnchanged() {
    // Given
    Delivery claimed = claim(create().id());
    Map<String, Object> before = row(claimed.id());

    // When
    boolean released =
        deliveries.releaseClaim(
            foreignProject, claimed.id(), claimed.leaseToken(), "WORKER_SATURATED");

    // Then
    assertThat(released).isFalse();
    assertThat(row(claimed.id())).isEqualTo(before);
  }

  @Test
  void givenStartedAttempt_whenReleaseClaim_thenRefusedAndAttemptKept() {
    // Given
    Delivery claimed = claim(create().id());
    var attempt =
        deliveries
            .startAttempt(project, claimed.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    Map<String, Object> before = row(claimed.id());

    // When
    boolean released =
        deliveries.releaseClaim(project, claimed.id(), claimed.leaseToken(), "WORKER_SATURATED");

    // Then
    assertThat(released).isFalse();
    assertThat(row(claimed.id())).isEqualTo(before);
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0))
        .singleElement()
        .satisfies(only -> {
          assertThat(only.id()).isEqualTo(attempt.id());
          assertThat(only.outcome()).isEqualTo(AttemptOutcome.STARTED);
        });
  }

  @Test
  void givenAlreadyReleasedClaim_whenReleasedAgain_thenFalse() {
    // Given
    Delivery claimed = claim(create().id());
    assertThat(
            deliveries.releaseClaim(
                project, claimed.id(), claimed.leaseToken(), "WORKER_SATURATED"))
        .isTrue();
    Map<String, Object> before = row(claimed.id());

    // When
    boolean releasedAgain =
        deliveries.releaseClaim(project, claimed.id(), claimed.leaseToken(), "WORKER_SATURATED");

    // Then
    assertThat(releasedAgain).isFalse();
    assertThat(row(claimed.id())).isEqualTo(before);
  }

  @Test
  void givenCycleDeadlinePassed_whenReleaseClaim_thenDueAtDeadlineAndHorizonDeadLetters() {
    // Given: a claim whose cycle ended after it was taken
    Delivery claimed = claim(create().id());
    jdbc.update(
        """
        UPDATE deliveries SET cycle_started_at=clock_timestamp()-interval '2 hours',
          cycle_deadline=clock_timestamp()-interval '1 second'
        WHERE project_id=? AND id=?
        """,
        project,
        claimed.id());

    // When
    boolean released =
        deliveries.releaseClaim(project, claimed.id(), claimed.leaseToken(), "WORKER_SATURATED");

    // Then: the due time is capped at the deadline, so it is never claimable again
    assertThat(released).isTrue();
    Delivery row = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(row.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(row.nextAttemptAt()).isEqualTo(row.cycleDeadline());
    assertThat(deliveries.listDue(Instant.now().plusSeconds(1), 100))
        .extracting(Delivery::id)
        .doesNotContain(claimed.id());
    assertThat(deliveries.expireHorizon(project, claimed.id())).isTrue();
    Delivery expired = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(expired.status()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(expired.lastErrorCode()).isEqualTo("RETRY_HORIZON_EXPIRED");
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"worker saturated", "WORKER-SATURATED"})
  void givenInvalidReasonCode_whenReleaseClaim_thenRejected(String reasonCode) {
    // Given
    Delivery claimed = claim(create().id());
    Map<String, Object> before = row(claimed.id());

    // When / Then
    assertThatThrownBy(
            () -> deliveries.releaseClaim(project, claimed.id(), claimed.leaseToken(), reasonCode))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(row(claimed.id())).isEqualTo(before);
  }

  // ==================== FAIR CLAIM TESTS ====================

  private static final Duration LEASE = Duration.ofSeconds(60);

  @Test
  void
      givenTwoProjectsWithSkewedBacklog_whenClaimBatch_thenFreshProjectIsServedAndPerProjectCapHolds() {
    // Given: project A with 200 due rows (20 endpoints x 10 events), one hour older than
    // project B's 3 rows (3 endpoints x 1 event)
    UUID projectB = foreignProject;
    List<UUID> endpointsA = endpoints(project, 20);
    List<UUID> endpointsB = endpoints(projectB, 3);
    for (int index = 0; index < 10; index++) {
      fanOut(project, endpointsA);
    }
    jdbc.update(
        "UPDATE deliveries SET next_attempt_at=next_attempt_at-interval '1 hour' WHERE project_id=?",
        project);
    List<UUID> rowsB = fanOut(projectB, endpointsB);

    // When: one claim with sixteen free workers and a per-project batch of four
    List<Delivery> claimed = deliveries.claimBatch("fair-node", LEASE, 16, 4, Set.of());

    // Then: B is served in the same poll, A is capped at four, oldest first
    assertThat(claimed).hasSizeLessThanOrEqualTo(16);
    assertThat(claimed)
        .filteredOn(d -> d.projectId().equals(projectB))
        .extracting(Delivery::id)
        .containsExactlyInAnyOrderElementsOf(rowsB);
    assertThat(claimed).filteredOn(d -> d.projectId().equals(project)).hasSize(4);
    assertThat(claimed.subList(0, 4)).allSatisfy(d -> assertThat(d.projectId()).isEqualTo(project));
    assertThat(claimed)
        .allSatisfy(d -> {
          assertThat(d.status()).isEqualTo(DeliveryStatus.IN_PROGRESS);
          assertThat(d.leaseOwner()).isEqualTo("fair-node");
          assertThat(d.leaseToken()).isNotNull();
          assertThat(d.nextAttemptAt()).isNull();
        });
    assertThat(claimed).extracting(Delivery::endpointId).doesNotHaveDuplicates();
  }

  @Test
  void givenEndpointWithInFlightDelivery_whenClaimBatch_thenNoSecondClaimForThatEndpoint() {
    // Given: two endpoints with two due rows each; the first endpoint already has one in flight
    List<UUID> endpoints = endpoints(project, 2);
    List<UUID> first = fanOut(project, endpoints);
    fanOut(project, endpoints);
    deliveries.claim(project, first.get(0), "other-node", LEASE).orElseThrow();

    // When
    List<Delivery> claimed = deliveries.claimBatch("batch-node", LEASE, 16, 16, Set.of());

    // Then: only the second endpoint's head is claimed
    assertThat(claimed).extracting(Delivery::id).containsExactly(first.get(1));
    assertThat(inFlightPerEndpoint())
        .containsEntry(endpoints.get(0), 1L)
        .containsEntry(endpoints.get(1), 1L);
  }

  @Test
  void givenTwoDueRowsSameEndpoint_whenClaimBatch_thenOnlyOldestClaimed() {
    // Given: one endpoint with an older and a newer due row
    List<UUID> endpoints = endpoints(project, 1);
    UUID newer = fanOut(project, endpoints).getFirst();
    UUID older = fanOut(project, endpoints).getFirst();
    jdbc.update(
        "UPDATE deliveries SET next_attempt_at=next_attempt_at-interval '1 minute' WHERE project_id=? AND id=?",
        project,
        older);

    // When
    List<Delivery> claimed = deliveries.claimBatch("batch-node", LEASE, 16, 16, Set.of());

    // Then: the head is claimed, the newer row waits for it
    assertThat(claimed).extracting(Delivery::id).containsExactly(older);
    assertThat(deliveries.find(project, newer).orElseThrow().status())
        .isEqualTo(DeliveryStatus.PENDING);
    assertThat(deliveries.claimBatch("batch-node", LEASE, 16, 16, Set.of())).isEmpty();
  }

  @Test
  void givenControlRowLockedByAnotherSession_whenClaimBatch_thenEndpointSkippedAndOthersClaimed()
      throws Exception {
    // Given: a second session holds the first endpoint's control row in an open transaction
    List<UUID> endpoints = endpoints(project, 2);
    List<UUID> due = fanOut(project, endpoints);
    List<Delivery> whileLocked;
    try (Connection holder = source.getConnection()) {
      holder.setAutoCommit(false);
      try (PreparedStatement lock =
          holder.prepareStatement(
              """
              SELECT endpoint_id FROM endpoint_dispatch_controls
              WHERE project_id=? AND endpoint_id=? FOR UPDATE
              """)) {
        lock.setObject(1, project);
        lock.setObject(2, endpoints.get(0));
        try (ResultSet locked = lock.executeQuery()) {
          assertThat(locked.next()).as("control row locked").isTrue();
        }
      }

      // When: the claim must skip, not wait
      whileLocked =
          assertTimeoutPreemptively(
              Duration.ofSeconds(2),
              () -> deliveries.claimBatch("batch-node", LEASE, 16, 16, Set.of()));
      holder.commit();
    }

    // Then: the locked endpoint was skipped; once released, the next claim takes it
    assertThat(whileLocked).extracting(Delivery::id).containsExactly(due.get(1));
    assertThat(deliveries.claimBatch("batch-node", LEASE, 16, 16, Set.of()))
        .extracting(Delivery::id)
        .containsExactly(due.get(0));
  }

  @Test
  void
      givenCommittedInFlightAfterCandidateSelection_whenClaimBatch_thenFreshSnapshotPreventsDoubleInFlight() {
    // Given: one endpoint with its head and a second due row
    List<UUID> endpoints = endpoints(project, 1);
    UUID second = fanOut(project, endpoints).getFirst();
    UUID head = fanOut(project, endpoints).getFirst();
    jdbc.update(
        "UPDATE deliveries SET next_attempt_at=next_attempt_at-interval '1 minute' WHERE project_id=? AND id=?",
        project,
        head);
    DeliveryStore otherInstance =
        new DeliveryStore(jdbc, tx, retryScheduler, new NoOpDeliveryMutationListener());
    AtomicReference<Optional<Delivery>> otherClaim = new AtomicReference<>();

    // When: after statement 1 chose the head, another instance claims the endpoint's second row
    // on its own connection and commits; then this claim locks the control row and updates
    List<Delivery> claimed =
        deliveries.claimBatch(
            "first-node",
            LEASE,
            16,
            16,
            Set.of(),
            () ->
                otherClaim.set(
                    CompletableFuture.supplyAsync(
                            () -> otherInstance.claim(project, second, "second-node", LEASE))
                        .orTimeout(10, TimeUnit.SECONDS)
                        .join()));

    // Then: statement 3 saw the committed in-flight row and claimed nothing for the endpoint
    assertThat(otherClaim.get()).isPresent();
    assertThat(claimed).isEmpty();
    assertThat(
            jdbc.queryForList(
                "SELECT id FROM deliveries WHERE project_id=? AND endpoint_id=? AND status='IN_PROGRESS'",
                UUID.class,
                project,
                endpoints.getFirst()))
        .containsExactly(second);
    assertThat(deliveries.find(project, head).orElseThrow().status())
        .isEqualTo(DeliveryStatus.PENDING);
  }

  @Test
  void
      givenTwoStoreInstances_whenRacingClaimBatches_thenEveryDeliveryClaimedOnceAndNoEndpointHasTwoInFlight()
          throws Exception {
    // Given: 400 due rows on 16 endpoints of two projects (25 events each), two store instances
    List<UUID> endpointsA = endpoints(project, 8);
    List<UUID> endpointsB = endpoints(foreignProject, 8);
    Set<UUID> due = new HashSet<>();
    for (int event = 0; event < 25; event++) {
      due.addAll(fanOut(project, endpointsA));
      due.addAll(fanOut(foreignProject, endpointsB));
    }
    assertThat(due).hasSize(400);
    List<DeliveryStore> stores =
        List.of(
            new DeliveryStore(jdbc, tx, retryScheduler, new NoOpDeliveryMutationListener()),
            new DeliveryStore(jdbc, tx, retryScheduler, new NoOpDeliveryMutationListener()));
    AtomicInteger racer = new AtomicInteger();
    List<UUID> claimedIds = new ArrayList<>();

    for (int round = 0; round < 25; round++) {
      // When: four racers per store claim at once
      List<List<Delivery>> results =
          Races.race(
              8,
              () -> {
                int index = racer.getAndIncrement() % 2;
                return stores.get(index).claimBatch("store-" + index, LEASE, 16, 16, Set.of());
              });
      List<Delivery> roundClaims = results.stream().flatMap(List::stream).toList();

      // Then (every round): one claim per endpoint and never two in flight on one endpoint
      assertThat(endpointsWithTwoInFlight()).as("round %d", round).isEmpty();
      assertThat(roundClaims)
          .as("round %d", round)
          .hasSize(16)
          .extracting(Delivery::endpointId)
          .doesNotHaveDuplicates();
      roundClaims.forEach(d -> claimedIds.add(d.id()));
      roundClaims.forEach(this::deliver);
    }

    // Then: the claimed id sets are disjoint and together cover every due delivery
    assertThat(claimedIds).doesNotHaveDuplicates().hasSize(400);
    assertThat(new HashSet<>(claimedIds)).isEqualTo(due);
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      value = {
        "disabled | UPDATE endpoints SET enabled=false WHERE project_id=? AND id=?",
        "soft-deleted | UPDATE endpoints SET deleted_at=clock_timestamp() WHERE project_id=? AND id=?"
      })
  void givenDisabledOrDeletedEndpoint_whenClaimBatch_thenExcluded(String state, String change) {
    // Given
    List<UUID> endpoints = endpoints(project, 2);
    List<UUID> due = fanOut(project, endpoints);
    jdbc.update(change, project, endpoints.get(0));

    // When
    List<Delivery> claimed = deliveries.claimBatch("batch-node", LEASE, 16, 16, Set.of());

    // Then
    assertThat(claimed).extracting(Delivery::id).containsExactly(due.get(1));
    assertThat(deliveries.find(project, due.get(0)).orElseThrow().status())
        .isEqualTo(DeliveryStatus.PENDING);
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      value = {
        "cycle deadline passed | UPDATE deliveries SET cycle_started_at=clock_timestamp()-interval"
            + " '2 hours', cycle_deadline=clock_timestamp()-interval '1 hour',"
            + " next_attempt_at=clock_timestamp()-interval '90 minutes'"
            + " WHERE project_id=? AND id=?",
        "attempt budget exhausted | UPDATE deliveries SET attempt_count=max_attempts,"
            + " cycle_attempt_count=max_attempts WHERE project_id=? AND id=?"
      })
  void givenDueRowPastDeadlineOrExhausted_whenClaimBatch_thenExcluded(String state, String change) {
    // Given
    List<UUID> endpoints = endpoints(project, 2);
    List<UUID> due = fanOut(project, endpoints);
    jdbc.update(change, project, due.get(0));

    // When
    List<Delivery> claimed = deliveries.claimBatch("batch-node", LEASE, 16, 16, Set.of());

    // Then
    assertThat(claimed).extracting(Delivery::id).containsExactly(due.get(1));
    assertThat(deliveries.find(project, due.get(0)).orElseThrow().status())
        .isEqualTo(DeliveryStatus.PENDING);
  }

  @Test
  void givenSaturatedProject_whenClaimBatch_thenProjectExcluded() {
    // Given
    fanOut(project, endpoints(project, 2));
    List<UUID> foreignDue = fanOut(foreignProject, endpoints(foreignProject, 2));

    // When
    List<Delivery> claimed = deliveries.claimBatch("batch-node", LEASE, 16, 16, Set.of(project));

    // Then
    assertThat(claimed).extracting(Delivery::projectId).containsOnly(foreignProject);
    assertThat(claimed).extracting(Delivery::id).containsExactlyInAnyOrderElementsOf(foreignDue);
  }

  @ParameterizedTest(name = "free={0} perProjectBatch={1} widestClaim={2}")
  @CsvSource({"0, 4, 16", "1001, 4, 1001", "16, 0, 16", "16, 1001, 16", "16, 4, 15", "16, 4, 1001"})
  void givenOutOfRangeBatch_whenClaimBatch_thenRejectedWithoutClaiming(
      int free, int perProjectBatch, int widestClaim) {
    // Given
    Delivery d = create();

    // When / Then: a widest claim below the claim's own free workers is rejected too
    assertThatThrownBy(() ->
            deliveries.claimBatch(
                "batch-node", LEASE, free, perProjectBatch, Set.of(), widestClaim))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(deliveries.find(project, d.id()).orElseThrow().status())
        .isEqualTo(DeliveryStatus.PENDING);
  }

  // ==================== CONTROL ROW TESTS ====================

  @Test
  void givenDeliveryWithoutControlRow_whenEnsureControlRows_thenClaimable() {
    // Given: a due delivery whose endpoint lost its control row
    Delivery d = create();
    jdbc.update(
        "DELETE FROM endpoint_dispatch_controls WHERE project_id=? AND endpoint_id=?",
        project,
        endpoint);
    assertThat(deliveries.claimBatch("batch-node", LEASE, 16, 16, Set.of())).isEmpty();

    // When
    int healed = deliveries.ensureControlRows();

    // Then
    assertThat(healed).isEqualTo(1);
    assertThat(deliveries.ensureControlRows()).isZero();
    assertThat(deliveries.claimBatch("batch-node", LEASE, 16, 16, Set.of()))
        .extracting(Delivery::id)
        .containsExactly(d.id());
  }

  // ==================== LOCK FOOTPRINT TESTS ====================

  /** Worker and housekeeping mutations whose lock footprint is inspected. */
  enum Mutation {
    START_ATTEMPT,
    FINISH_ATTEMPT,
    RECOVER_EXPIRED,
    RELEASE_PREFLIGHT_FAILURE,
    RELEASE_CLAIM,
    CANCEL,
    EXPIRE_HORIZON,
    RECOVER_EXPIRED_LEASES_BATCH,
    EXPIRE_HORIZONS_BATCH,
    RETARGET_NON_TERMINAL_DELIVERIES,
    RECONCILE_STALE_DESTINATIONS_BATCH,
    FINISH_ATTEMPT_OF_DELETED_ENDPOINT,
    CANCEL_QUEUED_DELIVERIES_FOR_ENDPOINT,
    CANCEL_QUEUED_DELIVERIES_OF_DELETED_ENDPOINTS_BATCH
  }

  @ParameterizedTest
  @EnumSource(
      value = Mutation.class,
      mode = EnumSource.Mode.EXCLUDE,
      names = "RECONCILE_STALE_DESTINATIONS_BATCH")
  void givenWorkerMutationInTransaction_whenInspectingPgLocks_thenNoControlOrEndpointRelationLocked(
      Mutation mutation) {
    // Given
    Runnable call = prepare(mutation);

    // When: the mutation joins an outer transaction, so its locks are still held when read
    List<Map<String, Object>> locks =
        tx.execute(status -> {
          call.run();
          return heldLocks();
        });

    // Then: no lock at all on either control table; endpoints is at most read (no row lock)
    assertThat(locks)
        .as("relation locks held by %s", mutation)
        .allSatisfy(lock -> {
          assertThat(lock.get("relname")).isEqualTo("endpoints");
          assertThat(lock.get("mode")).isEqualTo("AccessShareLock");
        });
  }

  @Test
  void
      givenReconcileBatchInTransaction_whenInspectingPgLocks_thenEndpointRowsShareLockedAndNoControlTableTouched() {
    // Given
    Runnable call = prepare(Mutation.RECONCILE_STALE_DESTINATIONS_BATCH);

    // When: the batch joins an outer transaction, so its locks are still held when read and probed
    Map<String, Boolean> probes = new HashMap<>();
    List<Map<String, Object>> locks =
        tx.execute(status -> {
          call.run();
          for (String strength : List.of("FOR KEY SHARE", "FOR SHARE", "FOR NO KEY UPDATE")) {
            probes.put(strength, endpointRowLockableByAnotherSession(strength));
          }
          return heldLocks();
        });

    // Then: the endpoint row is share-locked (FOR SHARE ... SKIP LOCKED, CodeRabbit PR #26 M1): an
    // endpoint mutation cannot commit a newer URL under it, while replay (FOR SHARE) and fan-out's
    // foreign-key check (FOR KEY SHARE) proceed; no control table is touched
    assertThat(locks)
        .extracting(lock -> lock.get("relname") + ":" + lock.get("mode"))
        .containsExactly("endpoints:RowShareLock");
    assertThat(probes)
        .containsEntry("FOR KEY SHARE", true)
        .containsEntry("FOR SHARE", true)
        .containsEntry("FOR NO KEY UPDATE", false);
    assertThat(endpointRowLockableByAnotherSession("FOR UPDATE")).isTrue();
  }

  @Test
  void givenClaimBatchInTransaction_whenInspectingPgLocks_thenOnlyEndpointControlRowsLocked() {
    // Given
    create();

    // When
    List<Map<String, Object>> locks =
        tx.execute(status -> {
          assertThat(deliveries.claimBatch("batch-node", LEASE, 16, 16, Set.of())).hasSize(1);
          return heldLocks();
        });

    // Then: the control rows are row-locked, endpoints only read, the project table untouched
    assertThat(locks)
        .extracting(lock -> lock.get("relname") + ":" + lock.get("mode"))
        .contains("endpoint_dispatch_controls:RowShareLock")
        .doesNotContain("endpoints:RowShareLock")
        .noneMatch(entry -> entry.startsWith("project_dispatch_controls:"));
  }

  // ==================== FENCING TESTS ====================

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"disabled", "soft-deleted"})
  void givenClaimedDelivery_whenStartAttemptWithDisabledEndpoint_thenEmpty(String state) {
    // Given
    Delivery claimed = claim(create().id());
    jdbc.update(
        state.equals("disabled")
            ? "UPDATE endpoints SET enabled=false WHERE project_id=? AND id=?"
            : "UPDATE endpoints SET deleted_at=clock_timestamp() WHERE project_id=? AND id=?",
        project,
        endpoint);
    Map<String, Object> before = row(claimed.id());

    // When
    Optional<?> attempt =
        deliveries
            .startAttempt(project, claimed.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt();

    // Then
    assertThat(attempt).isEmpty();
    assertThat(row(claimed.id())).isEqualTo(before);
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0)).isEmpty();
  }

  @Test
  void givenStaleTokenTransition_whenFinishAttempt_thenDeliveryRowUnchanged() {
    // Given: the first worker's lease was recovered and the delivery claimed again
    Delivery first = claim(create().id());
    var attempt =
        deliveries
            .startAttempt(project, first.id(), first.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    jdbc.update(
        "UPDATE deliveries SET lease_expires_at=clock_timestamp()-interval '1 second' WHERE project_id=? AND id=?",
        project,
        first.id());
    assertThat(deliveries.recoverExpired(project, first.id(), first.leaseToken())).isTrue();
    jdbc.update(
        "UPDATE deliveries SET next_attempt_at=clock_timestamp() WHERE project_id=? AND id=?",
        project,
        first.id());
    Delivery second = claim(first.id());
    Map<String, Object> before = row(first.id());

    // When: the stale worker reports success
    boolean finished =
        deliveries.finishAttempt(
            project,
            first.id(),
            first.leaseToken(),
            attempt.id(),
            AttemptOutcome.SUCCEEDED,
            200,
            1,
            null,
            null);

    // Then
    assertThat(finished).isFalse();
    assertThat(row(first.id())).isEqualTo(before);
    assertThat(row(first.id())).containsEntry("lease_token", second.leaseToken());
  }

  @ParameterizedTest(name = "fence={0}")
  @CsvSource({"stale, 0", "owner, 1", "housekeeping, 1"})
  void givenFenceToken_whenTransitionStatementRuns_thenOnlyOwnerOrHousekeepingChangesRow(
      String fence, int expectedRows) {
    // Given
    Delivery claimed = claim(create().id());
    Map<String, Object> before = row(claimed.id());
    UUID token =
        switch (fence) {
          case "stale" -> UUID.randomUUID();
          case "owner" -> claimed.leaseToken();
          default -> null;
        };
    Instant now = databaseNow();

    // When: the transition statement itself runs with that fencing token
    int changed =
        jdbc.update(
            DeliveryStore.TRANSITION,
            "RETRY_SCHEDULED",
            Timestamp.from(now.plusSeconds(60)),
            null,
            "HTTP_5XX",
            Timestamp.from(now),
            project,
            claimed.id(),
            "IN_PROGRESS",
            token,
            token);

    // Then
    assertThat(changed).isEqualTo(expectedRows);
    if (expectedRows == 0) {
      assertThat(row(claimed.id())).isEqualTo(before);
    } else {
      assertThat(deliveries.find(project, claimed.id()).orElseThrow().status())
          .isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    }
  }

  // ==================== LEASE RECOVERY BATCH TESTS ====================

  @Test
  void
      givenThousandExpiredLeases_whenRecoverExpiredLeasesLoop_thenAllRecoveredWithinThreeBatchesAndNoAdmission()
          throws Exception {
    // Given: 1,000 crashed IN_PROGRESS deliveries with STARTED attempts on 50 endpoints of two
    // projects; 200 of them (10 endpoints) have used their last attempt
    seedExpiredLeases(project, 25, 20, 5);
    seedExpiredLeases(foreignProject, 25, 20, 5);
    assertThat(countWhere("status='IN_PROGRESS' AND lease_expires_at < clock_timestamp()"))
        .isEqualTo(1000);
    DispatchControlService admission =
        new DispatchControlService(new MutableClock(Instant.parse("2026-11-26T00:00:00Z")));
    Instant tickStart = databaseNow();

    // When: one lease-recovery tick of a dispatcher with the production defaults
    try (ThreadPoolExecutor workers = singleWorkerPool()) {
      DeliveryDispatcher dispatcher =
          new DeliveryDispatcher(
              deliveries,
              mock(DeliveryWorker.class),
              admission,
              defaultDispatcherProperties(),
              workers,
              new LifecycleProperties(),
              new SimpleMeterRegistry());
      dispatcher.start();
      dispatcher.recoverExpiredLeases();
    }
    Instant tickEnd = databaseNow();

    // Then: nothing is left in flight, each row got its cycle-relative target
    assertThat(countWhere("status='IN_PROGRESS'")).as("left in flight").isZero();
    assertThat(countWhere("status='RETRY_SCHEDULED' AND last_error_code='LEASE_EXPIRED'"))
        .isEqualTo(800);
    // the 200 rows on their last attempt record exhaustion (R4.1); their attempts stay
    // LEASE_EXPIRED
    assertThat(countWhere("status='DEAD_LETTERED' AND last_error_code='RETRY_EXHAUSTED'"))
        .isEqualTo(200);
    assertThat(countWhere("lease_owner IS NOT NULL OR lease_token IS NOT NULL")).isZero();
    // the crashed attempt 1 of the cycle: step 1 (10 s) +/- 50 % = [5 s, 15 s], never after the
    // deadline (ADR-018 decision 3)
    assertThat(
            countWhere(
                "status='RETRY_SCHEDULED' AND next_attempt_at BETWEEN ? AND ?"
                    + " AND next_attempt_at <= cycle_deadline",
                Timestamp.from(tickStart.plusSeconds(5)),
                Timestamp.from(tickEnd.plusSeconds(15))))
        .isEqualTo(800);
    assertThat(
            countWhere(
                "status='DEAD_LETTERED' AND terminal_at IS NOT NULL AND next_attempt_at IS NULL"))
        .isEqualTo(200);
    assertThat(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM delivery_cycles c JOIN deliveries d
                  ON d.project_id=c.project_id AND d.id=c.delivery_id AND d.cycle_number=c.cycle_number
                WHERE d.status='DEAD_LETTERED' AND c.terminal_status='DEAD_LETTERED'
                  AND c.terminal_at=d.terminal_at
                """,
                Integer.class))
        .as("closed cycles of dead-lettered rows")
        .isEqualTo(200);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM delivery_cycles WHERE terminal_status IS NOT NULL",
                Integer.class))
        .isEqualTo(200);
    // every STARTED attempt became UNKNOWN/LEASE_EXPIRED; no attempt row was added
    assertThat(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM delivery_attempts
                WHERE outcome='UNKNOWN' AND error_code='LEASE_EXPIRED' AND completed_at IS NOT NULL
                """,
                Integer.class))
        .isEqualTo(1000);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM delivery_attempts", Integer.class))
        .isEqualTo(1000);
    // two set-based transactions of 500 rows each (the third, empty batch ended the loop)
    assertThat(
            jdbc.queryForList(
                "SELECT count(*) FROM deliveries GROUP BY xmin::text ORDER BY 1", Integer.class))
        .as("rows per recovery transaction")
        .containsExactly(500, 500);
    // housekeeping neither asked for nor recorded admission
    assertThat(admission.saturatedProjects(1, 1)).isEmpty();
    assertThat(admission.projectActiveClaims(project)).isZero();
  }

  @Test
  void
      givenExpiredLeaseWithStartedAttempt_whenRecoverBatch_thenRescheduledCycleRelativeWithinDeadline() {
    // Given: a replayed delivery in cycle 1 (attempt 10 overall, attempt 2 of the cycle) whose
    // worker crashed during the attempt; attempt 9 of the same cycle already failed
    UUID oldToken = UUID.randomUUID();
    UUID token = UUID.randomUUID();
    Delivery d = create();
    seedReplayCycleInProgress(d.id(), oldToken, token);
    Map<String, Object> earlierAttempt = attemptRow(d.id(), 9);
    Instant before = databaseNow();

    // When
    int recovered = deliveries.recoverExpiredLeases(500).rows();
    Instant after = databaseNow();

    // Then: the crashed attempt 2 of the cycle is retried after step 2 (1 min) +/- 50 % = [30 s,
    // 90 s], the step the scheduler gives the attempt that just failed (ADR-018), not after step 3
    // and not for attempt 10 overall
    assertThat(recovered).isEqualTo(1);
    Delivery row = deliveries.find(project, d.id()).orElseThrow();
    assertThat(row.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(row.lastErrorCode()).isEqualTo("LEASE_EXPIRED");
    assertThat(row.nextAttemptAt())
        .isBetween(before.plusSeconds(30), after.plusSeconds(90))
        .isBefore(row.cycleDeadline());
    assertThat(row.leaseOwner()).isNull();
    assertThat(row.leaseToken()).isNull();
    assertThat(row.leaseExpiresAt()).isNull();
    assertThat(row.terminalAt()).isNull();
    assertThat(row.cycleNumber()).isEqualTo(1);
    assertThat(row.attemptCount()).isEqualTo(10);
    assertThat(row.cycleAttemptCount()).isEqualTo(2);
    // only the crashed attempt changed; the earlier, completed attempt kept its result
    assertThat(attemptRow(d.id(), 9)).isEqualTo(earlierAttempt);
    var attempts = deliveries.attempts(project, d.id(), 100, 0);
    assertThat(attempts).hasSize(2);
    assertThat(attempts.get(1).attemptNumber()).isEqualTo(10);
    assertThat(attempts.get(1).outcome()).isEqualTo(AttemptOutcome.UNKNOWN);
    assertThat(attempts.get(1).errorCode()).isEqualTo("LEASE_EXPIRED");
    assertThat(attempts.get(1).completedAt()).isNotNull();
    assertThat(attempts.get(1).httpStatus()).isNull();
    var cycles = deliveries.cycles(project, d.id(), 100, 0);
    assertThat(cycles)
        .extracting(c -> c.terminalStatus())
        .containsExactly(DeliveryStatus.DEAD_LETTERED, null);
  }

  @Test
  void
      givenExpiredLeaseAtAttemptBudget_whenRecoverBatch_thenDeadLetteredLeaseExpiredAndCycleClosed() {
    // Given: the cycle's only attempt was started, then the worker's lease expired
    fanouts.create(
        project, event, List.of(endpoint), body, new DeliveryPolicy("v1", 1, Duration.ofHours(24)));
    Delivery claimed = claim(deliveries.list(project, 100, 0).getFirst().id());
    var attempt =
        deliveries
            .startAttempt(project, claimed.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    expireLease(claimed.id());

    // When
    int recovered = deliveries.recoverExpiredLeases(500).rows();

    // Then: the delivery records exhaustion (R4.1); its attempt keeps UNKNOWN/LEASE_EXPIRED
    assertThat(recovered).isEqualTo(1);
    Delivery dead = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(dead.status()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(dead.lastErrorCode()).isEqualTo("RETRY_EXHAUSTED");
    assertThat(dead.cycleAttemptCount()).isEqualTo(dead.maxAttempts()).isEqualTo(1);
    assertThat(dead.terminalAt()).isNotNull();
    assertThat(dead.nextAttemptAt()).isNull();
    assertThat(dead.leaseToken()).isNull();
    assertThat(deliveries.cycles(project, claimed.id(), 100, 0))
        .singleElement()
        .satisfies(cycle -> {
          assertThat(cycle.terminalStatus()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
          assertThat(cycle.terminalAt()).isEqualTo(dead.terminalAt());
        });
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0))
        .singleElement()
        .satisfies(only -> {
          assertThat(only.id()).isEqualTo(attempt.id());
          assertThat(only.outcome()).isEqualTo(AttemptOutcome.UNKNOWN);
          assertThat(only.errorCode()).isEqualTo("LEASE_EXPIRED");
        });
    assertThat(deliveries.claim(project, claimed.id(), "next", LEASE)).isEmpty();
    assertThat(deliveries.recoverExpiredLeases(500).rows()).isZero();
  }

  @Test
  void givenRowLockedByFinishingWorker_whenRecoverBatch_thenSkippedAndRecoveredNextTick()
      throws Exception {
    // Given: two crashed attempts on two endpoints; a worker transaction holds the first row
    List<UUID> endpointIds = endpoints(project, 2);
    List<UUID> ids = fanOut(project, endpointIds);
    List<Delivery> claimed = new ArrayList<>();
    for (UUID id : ids) {
      Delivery delivery = claim(id);
      deliveries
          .startAttempt(project, id, delivery.leaseToken(), Duration.ZERO)
          .attempt()
          .orElseThrow();
      expireLease(id);
      claimed.add(delivery);
    }
    int whileLocked;
    try (Connection holder = source.getConnection()) {
      holder.setAutoCommit(false);
      try (PreparedStatement lock =
          holder.prepareStatement(
              "SELECT id FROM deliveries WHERE project_id=? AND id=? FOR UPDATE")) {
        lock.setObject(1, project);
        lock.setObject(2, ids.get(0));
        try (ResultSet locked = lock.executeQuery()) {
          assertThat(locked.next()).as("delivery row locked").isTrue();
        }
      }

      // When: the batch must skip the held row, not wait for it
      whileLocked =
          assertTimeoutPreemptively(
              Duration.ofSeconds(2), () -> deliveries.recoverExpiredLeases(500).rows());
      assertThat(deliveries.find(project, ids.get(0)).orElseThrow().status())
          .isEqualTo(DeliveryStatus.IN_PROGRESS);
      holder.commit();
    }

    // Then: the free row was recovered; the held one is recovered by the next batch
    assertThat(whileLocked).isEqualTo(1);
    assertThat(deliveries.find(project, ids.get(1)).orElseThrow().status())
        .isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(deliveries.attempts(project, ids.get(0), 100, 0).getFirst().outcome())
        .isEqualTo(AttemptOutcome.STARTED);
    assertThat(deliveries.recoverExpiredLeases(500).rows()).isEqualTo(1);
    Delivery recovered = deliveries.find(project, ids.get(0)).orElseThrow();
    assertThat(recovered.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(recovered.lastErrorCode()).isEqualTo("LEASE_EXPIRED");
    assertThat(deliveries.attempts(project, ids.get(0), 100, 0).getFirst().outcome())
        .isEqualTo(AttemptOutcome.UNKNOWN);
    assertThat(claimed).hasSize(2);
  }

  @Test
  void givenUnexpiredLease_whenRecoverBatch_thenRowAndAttemptUntouched() {
    // Given: a worker inside its lease, attempt started
    Delivery claimed = claim(create().id());
    deliveries
        .startAttempt(project, claimed.id(), claimed.leaseToken(), Duration.ZERO)
        .attempt()
        .orElseThrow();
    Map<String, Object> before = row(claimed.id());

    // When
    int recovered = deliveries.recoverExpiredLeases(500).rows();

    // Then
    assertThat(recovered).isZero();
    assertThat(row(claimed.id())).isEqualTo(before);
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0).getFirst().outcome())
        .isEqualTo(AttemptOutcome.STARTED);
  }

  @Test
  void givenRecoveryAndFinishAttemptRacing_whenBoth_thenExactlyOneOutcomePersisted(
      TestReporter reporter) throws Exception {
    Map<DeliveryStatus, Integer> outcomes = new HashMap<>();
    for (int round = 0; round < 20; round++) {
      // Given: a started attempt whose lease expires 0 to 9 ms after now
      UUID id = fanOut(project, endpoints(project, 1)).getFirst();
      Delivery claimed = claim(id);
      var attempt =
          deliveries
              .startAttempt(project, id, claimed.leaseToken(), Duration.ZERO)
              .attempt()
              .orElseThrow();
      jdbc.update(
          """
          UPDATE deliveries SET lease_expires_at=clock_timestamp() + ? * interval '1 millisecond'
          WHERE project_id=? AND id=?
          """,
          round % 10,
          project,
          id);
      AtomicInteger racer = new AtomicInteger();
      AtomicReference<Boolean> finished = new AtomicReference<>();
      AtomicInteger recovered = new AtomicInteger();

      // When: the worker reports success while the recovery batch runs
      Races.race(
          2,
          () -> {
            if (racer.getAndIncrement() == 0) {
              finished.set(
                  deliveries.finishAttempt(
                      project,
                      id,
                      claimed.leaseToken(),
                      attempt.id(),
                      AttemptOutcome.SUCCEEDED,
                      204,
                      5,
                      null,
                      null));
            } else {
              recovered.addAndGet(deliveries.recoverExpiredLeases(500).rows());
            }
            return null;
          });
      if (!finished.get() && recovered.get() == 0) {
        // the worker was fenced while recovery skipped its locked row: the next tick recovers it
        Poll.until(
            Duration.ofSeconds(2), Duration.ofMillis(5), "lease expired", () -> leaseExpired(id));
        recovered.addAndGet(deliveries.recoverExpiredLeases(500).rows());
      }

      // Then: exactly one of the two outcomes, with a matching attempt and one attempt row
      Delivery row = deliveries.find(project, id).orElseThrow();
      var attempts = deliveries.attempts(project, id, 100, 0);
      assertThat(attempts).as("round %d", round).hasSize(1);
      if (row.status() == DeliveryStatus.DELIVERED) {
        assertThat(finished.get()).as("round %d", round).isTrue();
        assertThat(recovered.get()).as("round %d", round).isZero();
        assertThat(attempts.getFirst().outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
        assertThat(attempts.getFirst().httpStatus()).isEqualTo(204);
        assertThat(row.lastErrorCode()).isNull();
      } else {
        assertThat(row.status()).as("round %d", round).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
        assertThat(finished.get()).as("round %d", round).isFalse();
        assertThat(recovered.get()).as("round %d", round).isEqualTo(1);
        assertThat(attempts.getFirst().outcome()).isEqualTo(AttemptOutcome.UNKNOWN);
        assertThat(attempts.getFirst().errorCode()).isEqualTo("LEASE_EXPIRED");
        assertThat(row.lastErrorCode()).isEqualTo("LEASE_EXPIRED");
      }
      assertThat(row.leaseToken()).isNull();
      outcomes.merge(row.status(), 1, Integer::sum);
    }
    reporter.publishEntry("outcomes over 20 rounds", outcomes.toString());
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1001})
  void givenOutOfRangeBatch_whenRecoverOrExpire_thenRejectedWithoutChanges(int batch) {
    // Given
    Delivery claimed = claim(create().id());
    expireLease(claimed.id());
    Map<String, Object> before = row(claimed.id());

    // When / Then
    assertThatThrownBy(() -> deliveries.recoverExpiredLeases(batch))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> deliveries.expireHorizons(batch))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(row(claimed.id())).isEqualTo(before);
  }

  // ==================== HORIZON EXPIRY BATCH TESTS ====================

  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      value = {
        "enabled | UPDATE endpoints SET enabled=true WHERE project_id=? AND id=? | RETRY_HORIZON_EXPIRED",
        "disabled | UPDATE endpoints SET enabled=false WHERE project_id=? AND id=?"
            + " | ENDPOINT_DISABLED_HORIZON_EXPIRED",
        "deleted | UPDATE endpoints SET deleted_at=clock_timestamp() WHERE project_id=? AND id=?"
            + " | ENDPOINT_DELETED",
        "disabled and deleted | UPDATE endpoints SET enabled=false, deleted_at=clock_timestamp()"
            + " WHERE project_id=? AND id=? | ENDPOINT_DELETED"
      })
  void givenEnabledDisabledAndDeletedEndpointsPastDeadline_whenExpireHorizons_thenReasonsDistinct(
      String state, String change, String expectedReason) {
    // Given
    Delivery d = create();
    pastDeadline(d.id());
    jdbc.update(change, project, endpoint);

    // When
    int expired = deliveries.expireHorizons(500).rows();

    // Then
    assertThat(expired).isEqualTo(1);
    assertExpired(d.id(), expectedReason);
    assertThat(deliveries.expireHorizons(500).rows()).isZero();
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      value = {
        "enabled | UPDATE endpoints SET enabled=true WHERE project_id=? AND id=? | RETRY_HORIZON_EXPIRED",
        "disabled | UPDATE endpoints SET enabled=false WHERE project_id=? AND id=?"
            + " | ENDPOINT_DISABLED_HORIZON_EXPIRED",
        "deleted | UPDATE endpoints SET deleted_at=clock_timestamp() WHERE project_id=? AND id=?"
            + " | ENDPOINT_DELETED"
      })
  void givenEndpointStatePastDeadline_whenExpireHorizonSingleRow_thenSameReasonAsBatch(
      String state, String change, String expectedReason) {
    // Given
    Delivery d = create();
    pastDeadline(d.id());
    jdbc.update(change, project, endpoint);

    // When
    boolean expired = deliveries.expireHorizon(project, d.id());

    // Then
    assertThat(expired).isTrue();
    assertExpired(d.id(), expectedReason);
  }

  @Test
  void
      givenTwelveHundredExpiredQueuedRows_whenExpireHorizonsLoop_thenThreeBatchesAndAllDeadLettered() {
    // Given: 1,200 queued rows past their deadline on 40 endpoints of two projects, plus 60 rows
    // whose deadline has not passed
    seedQueued(project, 20, 30, "- interval '1 hour'");
    seedQueued(foreignProject, 20, 30, "- interval '1 hour'");
    seedQueued(foreignProject, 2, 30, "+ interval '1 hour'");
    assertThat(countWhere("status IN ('PENDING','RETRY_SCHEDULED')")).isEqualTo(1260);

    // When: batches of 500 until one is short
    List<Integer> batches = new ArrayList<>();
    int expired;
    do {
      expired = deliveries.expireHorizons(500).rows();
      batches.add(expired);
    } while (expired == 500);

    // Then
    assertThat(batches).containsExactly(500, 500, 200);
    assertThat(countWhere("status='DEAD_LETTERED' AND last_error_code='RETRY_HORIZON_EXPIRED'"))
        .isEqualTo(1200);
    assertThat(
            countWhere(
                "status='DEAD_LETTERED' AND terminal_at IS NOT NULL AND next_attempt_at IS NULL"))
        .isEqualTo(1200);
    assertThat(
            countWhere(
                "status IN ('PENDING','RETRY_SCHEDULED') AND cycle_deadline > clock_timestamp()"))
        .as("rows inside their deadline")
        .isEqualTo(60);
    assertThat(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM delivery_cycles c JOIN deliveries d
                  ON d.project_id=c.project_id AND d.id=c.delivery_id AND d.cycle_number=c.cycle_number
                WHERE d.status='DEAD_LETTERED' AND c.terminal_status='DEAD_LETTERED'
                  AND c.terminal_at=d.terminal_at
                """,
                Integer.class))
        .isEqualTo(1200);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM delivery_attempts", Integer.class))
        .isZero();
  }

  @Test
  void givenInProgressRowPastDeadline_whenExpireHorizons_thenUntouched() {
    // Given: a claimed delivery whose cycle deadline passed while its lease is still valid
    Delivery claimed = claim(create().id());
    deliveries
        .startAttempt(project, claimed.id(), claimed.leaseToken(), Duration.ZERO)
        .attempt()
        .orElseThrow();
    jdbc.update(
        """
        UPDATE deliveries SET cycle_started_at=clock_timestamp()-interval '2 hours',
          cycle_deadline=clock_timestamp()-interval '1 second'
        WHERE project_id=? AND id=?
        """,
        project,
        claimed.id());
    Map<String, Object> before = row(claimed.id());

    // When
    int expired = deliveries.expireHorizons(500).rows();

    // Then: lease recovery, not horizon expiry, owns IN_PROGRESS rows
    assertThat(expired).isZero();
    assertThat(row(claimed.id())).isEqualTo(before);
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0).getFirst().outcome())
        .isEqualTo(AttemptOutcome.STARTED);
  }

  // ==================== CLOCK SKEW TESTS ====================

  /** The store calls that write a started attempt's {@code completed_at}. */
  enum AttemptCompletion {
    FINISH_ATTEMPT,
    CANCEL,
    RECOVER_EXPIRED,
    RECOVER_EXPIRED_LEASES_BATCH
  }

  @ParameterizedTest
  @EnumSource(AttemptCompletion.class)
  void givenDatabaseClockSteppedBackAfterStart_whenAttemptCompleted_thenCompletionNotBeforeStart(
      AttemptCompletion completion) {
    // Given: a started attempt whose start lies one second after the database clock, as when the
    // wall clock that clock_timestamp() reads steps back while the request runs
    Delivery claimed = claim(create().id());
    var attempt =
        deliveries
            .startAttempt(project, claimed.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    jdbc.update(
        """
        UPDATE delivery_attempts SET started_at = clock_timestamp() + interval '1 second'
        WHERE project_id=? AND id=?
        """,
        project,
        attempt.id());
    if (completion == AttemptCompletion.RECOVER_EXPIRED
        || completion == AttemptCompletion.RECOVER_EXPIRED_LEASES_BATCH) {
      jdbc.update(
          """
          UPDATE deliveries SET lease_expires_at = clock_timestamp() - interval '1 second'
          WHERE project_id=? AND id=?
          """,
          project,
          claimed.id());
    }

    // When
    boolean completed =
        switch (completion) {
          case FINISH_ATTEMPT ->
              deliveries.finishAttempt(
                  project,
                  claimed.id(),
                  claimed.leaseToken(),
                  attempt.id(),
                  AttemptOutcome.RETRYABLE_FAILURE,
                  503,
                  3,
                  "HTTP_5XX",
                  Instant.now().plusSeconds(10));
          case CANCEL -> deliveries.cancel(project, claimed.id(), "CANCELLED");
          case RECOVER_EXPIRED ->
              deliveries.recoverExpired(project, claimed.id(), claimed.leaseToken());
          case RECOVER_EXPIRED_LEASES_BATCH -> deliveries.recoverExpiredLeases(10).rows() == 1;
        };

    // Then: the attempt is completed at its start instead of failing ck_attempt_completion
    assertThat(completed).isTrue();
    Map<String, Object> row =
        jdbc.queryForMap(
            "SELECT outcome, started_at, completed_at FROM delivery_attempts WHERE id=?",
            attempt.id());
    assertThat(row.get("outcome")).isNotEqualTo("STARTED");
    assertThat(row.get("completed_at")).isEqualTo(row.get("started_at"));
  }

  /** The store calls that end a cycle that has just started. */
  enum CycleEnd {
    FINISH_ATTEMPT_DELIVERED,
    CANCEL,
    RECOVER_EXPIRED_LEASES_BATCH_EXHAUSTED,
    EXPIRE_HORIZONS_BATCH
  }

  @ParameterizedTest
  @EnumSource(CycleEnd.class)
  void givenDatabaseClockSteppedBackAfterCycleStart_whenCycleEnds_thenTerminalNotBeforeStart(
      CycleEnd end) {
    // Given: a cycle that started one second after the database clock, as when the wall clock
    // steps back right after a fresh cycle started; its attempt too, when it has one
    UUID id = create().id();
    Delivery claimed = null;
    UUID attemptId = null;
    if (end == CycleEnd.EXPIRE_HORIZONS_BATCH) {
      jdbc.update(
          """
          UPDATE deliveries SET cycle_started_at = clock_timestamp() - interval '2 seconds',
            next_attempt_at = clock_timestamp() - interval '2 seconds',
            cycle_deadline = clock_timestamp() - interval '1 second'
          WHERE project_id=? AND id=?
          """,
          project,
          id);
    } else {
      claimed = claim(id);
      attemptId =
          deliveries
              .startAttempt(project, id, claimed.leaseToken(), Duration.ZERO)
              .attempt()
              .orElseThrow()
              .id();
      jdbc.update(
          """
          UPDATE delivery_attempts SET started_at = clock_timestamp() + interval '1 second'
          WHERE project_id=? AND id=?
          """,
          project,
          attemptId);
    }
    jdbc.update(
        """
        UPDATE delivery_cycles SET started_at = clock_timestamp() + interval '1 second'
        WHERE project_id=? AND delivery_id=?
        """,
        project,
        id);
    if (end == CycleEnd.RECOVER_EXPIRED_LEASES_BATCH_EXHAUSTED) {
      jdbc.update(
          """
          UPDATE deliveries SET max_attempts = 1,
            lease_expires_at = clock_timestamp() - interval '1 second'
          WHERE project_id=? AND id=?
          """,
          project,
          id);
    }

    // When
    boolean ended =
        switch (end) {
          case FINISH_ATTEMPT_DELIVERED ->
              deliveries.finishAttempt(
                  project,
                  id,
                  claimed.leaseToken(),
                  attemptId,
                  AttemptOutcome.SUCCEEDED,
                  200,
                  3,
                  null,
                  null);
          case CANCEL -> deliveries.cancel(project, id, "CANCELLED");
          case RECOVER_EXPIRED_LEASES_BATCH_EXHAUSTED ->
              deliveries.recoverExpiredLeases(10).rows() == 1;
          case EXPIRE_HORIZONS_BATCH -> deliveries.expireHorizons(10).rows() == 1;
        };

    // Then: the cycle ends at its start instead of failing its terminal_at check
    assertThat(ended).isTrue();
    Map<String, Object> cycle =
        jdbc.queryForMap(
            """
            SELECT terminal_status, started_at, terminal_at FROM delivery_cycles
            WHERE project_id=? AND delivery_id=?
            """,
            project,
            id);
    assertThat(cycle.get("terminal_status")).isNotNull();
    assertThat(cycle.get("terminal_at")).isEqualTo(cycle.get("started_at"));
  }

  @Test
  void givenJvmClockBehindDatabase_whenFinishAttemptRetryable_thenDueTimeClampedNotThrown() {
    // Given: a started attempt and a retry time from a JVM clock 8 s behind PostgreSQL
    Delivery claimed = claim(create().id());
    var attempt =
        deliveries
            .startAttempt(project, claimed.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    Instant before = databaseNow();
    Instant retryAt = before.minusSeconds(8);
    ListAppender<ILoggingEvent> logs = captureStoreLogs();

    // When
    boolean finished;
    try {
      finished =
          deliveries.finishAttempt(
              project,
              claimed.id(),
              claimed.leaseToken(),
              attempt.id(),
              AttemptOutcome.RETRYABLE_FAILURE,
              503,
              10,
              "HTTP_5XX",
              retryAt);
    } finally {
      releaseStoreLogs(logs);
    }
    Instant after = databaseNow();

    // Then: rescheduled at the database clock, the skew logged at WARN
    assertThat(finished).isTrue();
    Delivery row = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(row.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(row.lastErrorCode()).isEqualTo("HTTP_5XX");
    assertThat(row.nextAttemptAt()).isBetween(before, after);
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0))
        .singleElement()
        .satisfies(only -> assertThat(only.outcome()).isEqualTo(AttemptOutcome.RETRYABLE_FAILURE));
    // the logged skew is 8 s plus the time until the store read its clock, so it lies between
    // the skew against the clock read before the call and the one read after it
    assertThat(logs.list)
        .filteredOn(event -> event.getLevel() == Level.WARN)
        .singleElement()
        .satisfies(event -> {
          String message = event.getFormattedMessage();
          assertThat(message)
              .contains("delivery.clock_skew")
              .contains("deliveryId=" + claimed.id());
          Matcher skew = Pattern.compile("skewMs=(\\d+)\\b").matcher(message);
          assertThat(skew.find()).as("skewMs in %s", message).isTrue();
          assertThat(Long.parseLong(skew.group(1)))
              .isBetween(
                  Duration.between(retryAt, before).toMillis(),
                  Duration.between(retryAt, after).toMillis());
        });
  }

  @Test
  void givenSmallClockSkew_whenFinishAttemptRetryable_thenClampedWithoutWarning() {
    // Given: a retry time one second behind the database clock
    Delivery claimed = claim(create().id());
    var attempt =
        deliveries
            .startAttempt(project, claimed.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    Instant before = databaseNow();
    ListAppender<ILoggingEvent> logs = captureStoreLogs();

    // When
    boolean finished;
    try {
      finished =
          deliveries.finishAttempt(
              project,
              claimed.id(),
              claimed.leaseToken(),
              attempt.id(),
              AttemptOutcome.RETRYABLE_FAILURE,
              503,
              10,
              "HTTP_5XX",
              before.minusSeconds(1));
    } finally {
      releaseStoreLogs(logs);
    }
    Instant after = databaseNow();

    // Then
    assertThat(finished).isTrue();
    assertThat(deliveries.find(project, claimed.id()).orElseThrow().nextAttemptAt())
        .isBetween(before, after);
    assertThat(logs.list).noneMatch(event -> event.getLevel() == Level.WARN);
  }

  @Test
  void givenJvmClockBehindDatabase_whenPreflightReleaseRetryable_thenDueTimeClampedNotThrown() {
    // Given: the worker's 60 s preflight retry time, computed by a JVM clock 90 s behind
    Delivery claimed = claim(create().id());
    Instant before = databaseNow();

    // When
    boolean released =
        deliveries.releasePreflightFailure(
            project,
            claimed.id(),
            claimed.leaseToken(),
            "SIGNING_UNAVAILABLE",
            before.minusSeconds(30));
    Instant after = databaseNow();

    // Then
    assertThat(released).isTrue();
    Delivery row = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(row.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(row.nextAttemptAt()).isBetween(before, after);
  }

  @Test
  void givenRetryAtAfterDeadline_whenFinishAttempt_thenDeadLettered() {
    // Given: a retry time one second after the cycle deadline
    fanouts.create(
        project, event, List.of(endpoint), body, new DeliveryPolicy("v1", 8, Duration.ofHours(1)));
    Delivery claimed = claim(deliveries.list(project, 100, 0).getFirst().id());
    var attempt =
        deliveries
            .startAttempt(project, claimed.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();

    // When
    boolean finished =
        deliveries.finishAttempt(
            project,
            claimed.id(),
            claimed.leaseToken(),
            attempt.id(),
            AttemptOutcome.RETRYABLE_FAILURE,
            503,
            10,
            "HTTP_5XX",
            claimed.cycleDeadline().plusSeconds(1));

    // Then: the delivery records the horizon (R4.1); the attempt keeps its own classification
    assertThat(finished).isTrue();
    Delivery dead = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(dead.status()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(dead.lastErrorCode()).isEqualTo("RETRY_HORIZON_EXPIRED");
    assertThat(dead.nextAttemptAt()).isNull();
    assertThat(dead.terminalAt()).isNotNull();
    assertThat(deliveries.cycles(project, claimed.id(), 100, 0).getFirst().terminalStatus())
        .isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0).getFirst().outcome())
        .isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0).getFirst().errorCode())
        .isEqualTo("HTTP_5XX");
  }

  // ==================== RETRY POLICY REASON TESTS ====================

  @Test
  void givenBudgetExhausted_whenFinishAttemptRetryable_thenDeadLetteredWithRetryExhausted() {
    // Given: a cycle of 8 attempts that has used 7, now running its last one
    Delivery queued = create();
    jdbc.update(
        "UPDATE deliveries SET attempt_count=7, cycle_attempt_count=7 WHERE project_id=? AND id=?",
        project,
        queued.id());
    Delivery claimed = claim(queued.id());
    assertThat(claimed.cycleAttemptCount()).isEqualTo(claimed.maxAttempts() - 1);
    var attempt =
        deliveries
            .startAttempt(project, claimed.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    Instant retryAt = Instant.now().plusSeconds(60);

    // When
    boolean finished =
        deliveries.finishAttempt(
            project,
            claimed.id(),
            claimed.leaseToken(),
            attempt.id(),
            AttemptOutcome.RETRYABLE_FAILURE,
            503,
            10,
            "HTTP_5XX",
            retryAt);

    // Then: exhaustion is the delivery's reason; the attempt keeps the HTTP classification
    assertThat(finished).isTrue();
    Delivery dead = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(dead.status()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(dead.lastErrorCode()).isEqualTo("RETRY_EXHAUSTED");
    assertThat(dead.cycleAttemptCount()).isEqualTo(dead.maxAttempts()).isEqualTo(8);
    assertThat(dead.nextAttemptAt()).isNull();
    assertThat(dead.terminalAt()).isNotNull();
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0))
        .singleElement()
        .satisfies(only -> {
          assertThat(only.outcome()).isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
          assertThat(only.httpStatus()).isEqualTo(503);
          assertThat(only.errorCode()).isEqualTo("HTTP_5XX");
        });
    assertThat(deliveries.cycles(project, claimed.id(), 100, 0))
        .singleElement()
        .satisfies(cycle -> {
          assertThat(cycle.terminalStatus()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
          assertThat(cycle.terminalAt()).isEqualTo(dead.terminalAt());
        });
  }

  @Test
  void
      givenNoRoomBeforeDeadline_whenFinishAttemptRetryable_thenDeadLetteredWithRetryHorizonExpired() {
    // Given: 30 s left in the cycle, less than the scheduler's 60 s deadline margin, so the
    // scheduler has no retry time (it returns null; RetrySchedulerTest proves that)
    Delivery claimed = claim(create().id());
    tx.executeWithoutResult(status -> {
      jdbc.update(
          "UPDATE deliveries SET cycle_deadline=clock_timestamp()+interval '30 seconds' WHERE project_id=? AND id=?",
          project,
          claimed.id());
      jdbc.update(
          """
          UPDATE delivery_cycles SET deadline=clock_timestamp()+interval '30 seconds'
          WHERE project_id=? AND delivery_id=? AND cycle_number=0
          """,
          project,
          claimed.id());
    });
    var attempt =
        deliveries
            .startAttempt(project, claimed.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();

    // When
    boolean finished =
        deliveries.finishAttempt(
            project,
            claimed.id(),
            claimed.leaseToken(),
            attempt.id(),
            AttemptOutcome.RETRYABLE_FAILURE,
            503,
            10,
            "HTTP_5XX",
            null);

    // Then
    assertThat(finished).isTrue();
    Delivery dead = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(dead.status()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(dead.lastErrorCode()).isEqualTo("RETRY_HORIZON_EXPIRED");
    assertThat(dead.cycleAttemptCount()).isEqualTo(1);
    assertThat(dead.terminalAt()).isNotNull();
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0))
        .singleElement()
        .satisfies(only -> assertThat(only.errorCode()).isEqualTo("HTTP_5XX"));
    assertThat(deliveries.cycles(project, claimed.id(), 100, 0).getFirst().terminalStatus())
        .isEqualTo(DeliveryStatus.DEAD_LETTERED);
  }

  @Test
  void givenPermanentFailureOnLastAttempt_whenFinishAttempt_thenAttemptCodeIsTheReason() {
    // Given: the cycle's last attempt
    Delivery queued = create();
    jdbc.update(
        "UPDATE deliveries SET attempt_count=7, cycle_attempt_count=7 WHERE project_id=? AND id=?",
        project,
        queued.id());
    Delivery claimed = claim(queued.id());
    var attempt =
        deliveries
            .startAttempt(project, claimed.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();

    // When: the receiver rejects it permanently
    boolean finished =
        deliveries.finishAttempt(
            project,
            claimed.id(),
            claimed.leaseToken(),
            attempt.id(),
            AttemptOutcome.PERMANENT_FAILURE,
            410,
            10,
            "HTTP_4XX",
            null);

    // Then: the customer-caused reason wins over exhaustion
    assertThat(finished).isTrue();
    Delivery dead = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(dead.status()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(dead.lastErrorCode()).isEqualTo("HTTP_4XX");
    assertThat(dead.cycleAttemptCount()).isEqualTo(dead.maxAttempts());
  }

  @Test
  void givenExpiredLease_whenRecovered_thenRescheduleUsesCycleAttemptNumberAndDeadline() {
    // Given: a replayed delivery crashed during attempt 2 of cycle 1 (attempt 10 overall) whose
    // deadline is 80 seconds away
    UUID oldToken = UUID.randomUUID();
    UUID token = UUID.randomUUID();
    Delivery d = create();
    seedReplayCycleInProgress(d.id(), oldToken, token);
    tx.executeWithoutResult(status -> {
      jdbc.update(
          "UPDATE deliveries SET cycle_deadline=clock_timestamp()+interval '80 seconds' WHERE project_id=? AND id=?",
          project,
          d.id());
      jdbc.update(
          """
          UPDATE delivery_cycles SET deadline=clock_timestamp()+interval '80 seconds'
          WHERE project_id=? AND delivery_id=? AND cycle_number=1
          """,
          project,
          d.id());
    });

    // When
    int recovered = deliveries.recoverExpiredLeases(500).rows();

    // Then: the crashed attempt 2 of the cycle gets step 2 (1 min +/- 50 %, at least 30 s), which
    // no
    // longer fits, so it is clamped to the row's own deadline minus the 60 s margin
    assertThat(recovered).isEqualTo(1);
    Delivery row = deliveries.find(project, d.id()).orElseThrow();
    assertThat(row.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(row.lastErrorCode()).isEqualTo("LEASE_EXPIRED");
    assertThat(row.nextAttemptAt()).isEqualTo(row.cycleDeadline().minusSeconds(60));
    assertThat(row.cycleAttemptCount()).isEqualTo(2);
    assertThat(row.attemptCount()).isEqualTo(10);
  }

  @ParameterizedTest(name = "{0}: {1} earlier attempt(s), attempt started in the lease: {2}")
  @CsvSource({
    "batch, 0, true, 5, 15",
    "batch, 0, false, 5, 15",
    "batch, 1, true, 30, 90",
    "batch, 1, false, 5, 15",
    "single-row, 0, true, 5, 15",
    "single-row, 0, false, 5, 15",
    "single-row, 1, true, 30, 90",
    "single-row, 1, false, 5, 15"
  })
  void givenExpiredClaim_whenLeaseRecovered_thenRetryUsesTheStepOfTheLastAttemptMade(
      String path,
      int earlierAttempts,
      boolean attemptStarted,
      long minimumSeconds,
      long maximumSeconds) {
    // Given: a delivery whose cycle already made earlierAttempts retryable attempts; it is claimed
    // again, optionally starts its attempt, and the lease expires (a crashed worker)
    UUID id = create().id();
    for (int attempt = 0; attempt < earlierAttempts; attempt++) {
      Delivery claimed = claim(id);
      UUID started =
          deliveries
              .startAttempt(project, id, claimed.leaseToken(), Duration.ZERO)
              .attempt()
              .orElseThrow()
              .id();
      assertThat(
              deliveries.finishAttempt(
                  project,
                  id,
                  claimed.leaseToken(),
                  started,
                  AttemptOutcome.RETRYABLE_FAILURE,
                  503,
                  5,
                  "HTTP_5XX",
                  databaseNow()))
          .isTrue();
    }
    Delivery crashed = claim(id);
    if (attemptStarted) {
      deliveries
          .startAttempt(project, id, crashed.leaseToken(), Duration.ZERO)
          .attempt()
          .orElseThrow();
    }
    jdbc.update(
        "UPDATE deliveries SET lease_expires_at=clock_timestamp()-interval '1 second' WHERE project_id=? AND id=?",
        project,
        id);
    Instant before = databaseNow();

    // When
    boolean recovered =
        path.equals("batch")
            ? deliveries.recoverExpiredLeases(500).rows() == 1
            : deliveries.recoverExpired(project, id, crashed.leaseToken());
    Instant after = databaseNow();

    // Then: the retry index is the number of the last attempt the cycle made (at least 1), the
    // RetryScheduler contract the worker also follows: the first started attempt that expired is
    // retried after step 1 (10 s +/- 50 %), a claim that expired before its attempt started repeats
    // the step of the cycle's last attempt (step 1 when it had none)
    assertThat(recovered).isTrue();
    Delivery row = deliveries.find(project, id).orElseThrow();
    assertThat(row.status()).isEqualTo(DeliveryStatus.RETRY_SCHEDULED);
    assertThat(row.lastErrorCode()).isEqualTo("LEASE_EXPIRED");
    assertThat(row.cycleAttemptCount()).isEqualTo(earlierAttempts + (attemptStarted ? 1 : 0));
    assertThat(row.nextAttemptAt())
        .isBetween(before.plusSeconds(minimumSeconds), after.plusSeconds(maximumSeconds));
  }

  // ==================== ENDPOINT LIFECYCLE TESTS ====================

  private static final String MOVED_URL = "https://8.8.8.8/moved";

  @Test
  void givenStaleRowFromFanoutRace_whenReconcileRuns_thenRetargeted() {
    // Given: endpoint A's URL changed after fan-outs had captured the old one, as a fan-out whose
    // snapshot predates a URL change leaves it: a PENDING row, an IN_PROGRESS row with a STARTED
    // attempt and a DELIVERED row of A; a queued row of a deleted endpoint B; a queued row of
    // endpoint C whose change is older than the lookback
    List<UUID> ids = endpoints(project, 3);
    UUID edited = ids.get(0);
    UUID deleted = ids.get(1);
    UUID editedLongAgo = ids.get(2);
    UUID delivered = fanOut(project, List.of(edited)).getFirst();
    deliver(claim(delivered));
    UUID inFlight = fanOut(project, List.of(edited)).getFirst();
    Delivery claimed = claim(inFlight);
    deliveries
        .startAttempt(project, inFlight, claimed.leaseToken(), Duration.ZERO)
        .attempt()
        .orElseThrow();
    UUID pending = fanOut(project, List.of(edited)).getFirst();
    UUID deletedRow = fanOut(project, List.of(deleted)).getFirst();
    UUID longAgoRow = fanOut(project, List.of(editedLongAgo)).getFirst();
    Map<UUID, String> capturedUrls = new HashMap<>();
    for (UUID id : List.of(delivered, inFlight, pending, deletedRow, longAgoRow)) {
      capturedUrls.put(id, deliveries.find(project, id).orElseThrow().destinationUrl());
    }
    Map<String, Object> inFlightBefore = rowWithoutDestination(inFlight);
    jdbc.update(
        """
        UPDATE endpoints SET url = url || '-moved', updated_at = clock_timestamp(),
          url_changed_at = clock_timestamp()
        WHERE project_id = ? AND id = ANY(?::uuid[])
        """,
        project,
        new SqlArrayValue("uuid", ids.toArray()));
    jdbc.update(
        "UPDATE endpoints SET deleted_at = clock_timestamp() WHERE project_id=? AND id=?",
        project,
        deleted);
    // URL changed two days ago, outside the lookback; its secret was re-encrypted just now, which
    // must not bring it back into reconciliation (PR #26 review, issue 9)
    jdbc.update(
        """
        UPDATE endpoints SET url_changed_at = clock_timestamp() - interval '2 days',
          updated_at = clock_timestamp()
        WHERE project_id=? AND id=?
        """,
        project,
        editedLongAgo);

    // When
    int reconciled = deliveries.reconcileStaleDestinations(500);

    // Then: A's two non-terminal rows carry A's URL, only their destination changed; the terminal
    // row, the deleted endpoint's row and the row outside the lookback are untouched
    assertThat(reconciled).isEqualTo(2);
    String editedUrl = capturedUrls.get(pending) + "-moved";
    assertThat(deliveries.find(project, pending).orElseThrow().destinationUrl())
        .isEqualTo(editedUrl);
    assertThat(deliveries.find(project, inFlight).orElseThrow().destinationUrl())
        .isEqualTo(editedUrl);
    assertThat(rowWithoutDestination(inFlight)).isEqualTo(inFlightBefore);
    for (UUID untouched : List.of(delivered, deletedRow, longAgoRow)) {
      assertThat(deliveries.find(project, untouched).orElseThrow().destinationUrl())
          .isEqualTo(capturedUrls.get(untouched));
    }
    assertThat(deliveries.reconcileStaleDestinations(500)).isZero();
  }

  @ParameterizedTest(name = "{0} queued")
  @CsvSource({"1200, 1200, 3, 0", "10250, 10000, 20, 250"})
  void
      givenQueuedDeliveries_whenRetargetInTransaction_thenBoundedStatementsAndReconciliationRetargetsTheRest(
          int queued, int retargeted, int statements, int left) {
    // Given: the endpoint's queued deliveries and its row already at the new URL, as the PATCH's
    // own endpoint update leaves it
    seedQueuedOnEndpoint(endpoint, queued);
    jdbc.update(
        "UPDATE endpoints SET url=?, updated_at=clock_timestamp(), url_changed_at=clock_timestamp()"
            + " WHERE project_id=? AND id=?",
        MOVED_URL,
        project,
        endpoint);

    // When
    var result =
        tx.execute(
            status -> deliveries.retargetNonTerminalDeliveries(project, endpoint, MOVED_URL));

    // Then: at most 20 statements of at most 500 rows (one command id each); reconciliation
    // retargets what the request left
    assertThat(result).isEqualTo(new DeliveryStore.Retargeted(retargeted, statements));
    assertThat(
            jdbc.queryForList(
                """
                SELECT count(*) FROM deliveries WHERE project_id=? AND destination_url=?
                GROUP BY cmin::text
                """,
                Integer.class,
                project,
                MOVED_URL))
        .as("rows per retarget statement")
        .hasSize(statements)
        .allSatisfy(rows -> assertThat(rows).isLessThanOrEqualTo(DeliveryStore.RETARGET_BATCH));
    assertThat(countWhere("destination_url <> ?", MOVED_URL)).isEqualTo(left);
    assertThat(deliveries.reconcileStaleDestinations(500)).isEqualTo(left);
    assertThat(countWhere("destination_url <> ?", MOVED_URL)).isZero();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "lockEndpointDispatchControl",
        "retargetNonTerminalDeliveries",
        "cancelQueuedDeliveriesForEndpoint"
      })
  void
      givenNoActiveTransaction_whenEndpointLifecycleMutationCalled_thenIllegalStateAndNothingChanged(
          String operation) {
    // Given: a queued delivery and an endpoint that has no control row yet
    Delivery queued = create();
    UUID withoutControlRow = endpoints(project, 1).getFirst();
    Runnable call =
        switch (operation) {
          case "lockEndpointDispatchControl" ->
              () -> deliveries.lockEndpointDispatchControl(project, withoutControlRow);
          case "retargetNonTerminalDeliveries" ->
              () -> deliveries.retargetNonTerminalDeliveries(project, endpoint, MOVED_URL);
          default ->
              () ->
                  deliveries.cancelQueuedDeliveriesForEndpoint(
                      project, endpoint, "ENDPOINT_DELETED", DeliveryStore.MAX_CANCEL_BATCHES);
        };

    // When / Then (audit L-23)
    assertThatThrownBy(call::run)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(operation);
    assertThat(deliveries.find(project, queued.id()).orElseThrow().destinationUrl())
        .isEqualTo("https://8.8.8.8/test");
    assertThat(deliveries.find(project, queued.id()).orElseThrow().status())
        .isEqualTo(DeliveryStatus.PENDING);
    assertThat(controlRows(project, withoutControlRow)).isZero();
  }

  @Test
  void givenEndpointWithoutControlRow_whenLockEndpointDispatchControl_thenRowCreatedAndLocked() {
    // Given: an endpoint that has had no fan-out, so no control row
    UUID fresh = endpoints(project, 1).getFirst();
    assertThat(controlRows(project, fresh)).isZero();

    // When
    Boolean locked = tx.execute(status -> deliveries.lockEndpointDispatchControl(project, fresh));

    // Then
    assertThat(locked).isTrue();
    assertThat(controlRows(project, fresh)).isEqualTo(1);
  }

  @Test
  void givenControlRowLockedForEndpointMutation_whenAnotherSessionProbes_thenHeldUntilCommit() {
    // Given: fan-out created the endpoint's control row
    create();

    // When / Then: while the mutation's transaction is open another session cannot take the row
    tx.executeWithoutResult(status -> {
      assertThat(deliveries.lockEndpointDispatchControl(project, endpoint)).isTrue();
      assertThat(controlRowFreeForAnotherSession(project, endpoint)).isFalse();
    });
    assertThat(controlRowFreeForAnotherSession(project, endpoint)).isTrue();
  }

  @Test
  void givenForeignProject_whenLockControlRowOrRetarget_thenNothingLockedCreatedOrChanged() {
    // Given: a queued delivery; the foreign project knows the endpoint id
    Delivery queued = create();

    // When / Then: both statements are scoped by the foreign project and match nothing
    tx.executeWithoutResult(status -> {
      assertThat(deliveries.lockEndpointDispatchControl(foreignProject, endpoint)).isFalse();
      assertThat(deliveries.retargetNonTerminalDeliveries(foreignProject, endpoint, MOVED_URL))
          .isEqualTo(new DeliveryStore.Retargeted(0, 1));
      assertThat(controlRowFreeForAnotherSession(project, endpoint)).isTrue();
    });
    assertThat(controlRows(foreignProject, endpoint)).isZero();
    assertThat(deliveries.find(project, queued.id()).orElseThrow().destinationUrl())
        .isEqualTo("https://8.8.8.8/test");
  }

  @ParameterizedTest(name = "{0} bytes")
  @ValueSource(ints = {2000, 2001, 2048})
  void givenEndpointUrlUpToTheEndpointLimit_whenReconcile_thenRowGetsItAndOtherTenantsToo(
      int urlBytes) {
    // Given: two stale queued rows of two projects; one endpoint's URL has up to the 2,048 bytes
    // an endpoint admits, which ck_delivery_destination admits too since V15
    UUID longEndpoint = endpoints(project, 1).getFirst();
    UUID foreignEndpoint = endpoints(foreignProject, 1).getFirst();
    UUID longRow = fanOut(project, List.of(longEndpoint)).getFirst();
    UUID foreignRow = fanOut(foreignProject, List.of(foreignEndpoint)).getFirst();
    String longUrl = urlOfBytes(urlBytes);
    jdbc.update(
        "UPDATE endpoints SET url=?, updated_at=clock_timestamp(), url_changed_at=clock_timestamp()"
            + " WHERE project_id=? AND id=?",
        longUrl,
        project,
        longEndpoint);
    jdbc.update(
        "UPDATE endpoints SET url=?, updated_at=clock_timestamp(), url_changed_at=clock_timestamp()"
            + " WHERE project_id=? AND id=?",
        MOVED_URL,
        foreignProject,
        foreignEndpoint);

    // When
    int reconciled = deliveries.reconcileStaleDestinations(500);

    // Then: both rows follow their endpoint
    assertThat(reconciled).isEqualTo(2);
    assertThat(deliveries.find(foreignProject, foreignRow).orElseThrow().destinationUrl())
        .isEqualTo(MOVED_URL);
    assertThat(deliveries.find(project, longRow).orElseThrow().destinationUrl()).isEqualTo(longUrl);
    assertThat(deliveries.reconcileStaleDestinations(500)).isZero();
  }

  @ParameterizedTest(name = "{0} bytes")
  @ValueSource(ints = {2000, 2001, 2048})
  void givenUrlUpToTheEndpointLimit_whenRetargetNonTerminalDeliveries_thenRowRetargeted(
      int urlBytes) {
    // Given: a queued delivery and a URL of up to the 2,048 bytes an endpoint admits
    Delivery queued = create();
    String longUrl = urlOfBytes(urlBytes);

    // When
    var result =
        tx.execute(status -> deliveries.retargetNonTerminalDeliveries(project, endpoint, longUrl));

    // Then: one statement retargeted the row
    assertThat(result).isEqualTo(new DeliveryStore.Retargeted(1, 1));
    assertThat(deliveries.find(project, queued.id()).orElseThrow().destinationUrl())
        .isEqualTo(longUrl);
  }

  @Test
  void givenDestinationOneByteOverTheEndpointLimit_whenStored_thenCheckConstraintRejectsIt() {
    // Given: a queued delivery
    Delivery queued = create();

    // When / Then: ck_delivery_destination (V15) still bounds the column at 2,048 bytes
    assertThatThrownBy(() ->
            jdbc.update(
                "UPDATE deliveries SET destination_url=? WHERE project_id=? AND id=?",
                urlOfBytes(2049),
                project,
                queued.id()))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("ck_delivery_destination");
    assertThat(
            jdbc.update(
                "UPDATE deliveries SET destination_url=? WHERE project_id=? AND id=?",
                urlOfBytes(2048),
                project,
                queued.id()))
        .isEqualTo(1);
  }

  @Test
  void givenStaleDestination_whenLeaseRecoveryTickRuns_thenReconciledInTheSameTick() {
    // Given: a queued delivery whose endpoint URL changed without retargeting it
    Delivery queued = create();
    jdbc.update(
        "UPDATE endpoints SET url=?, updated_at=clock_timestamp(), url_changed_at=clock_timestamp()"
            + " WHERE project_id=? AND id=?",
        MOVED_URL,
        project,
        endpoint);

    // When: one lease-recovery tick of a dispatcher with the production defaults
    try (ThreadPoolExecutor workers = singleWorkerPool()) {
      DeliveryDispatcher dispatcher =
          new DeliveryDispatcher(
              deliveries,
              mock(DeliveryWorker.class),
              new DispatchControlService(new MutableClock(Instant.parse("2026-11-27T00:00:00Z"))),
              defaultDispatcherProperties(),
              workers,
              new LifecycleProperties(),
              new SimpleMeterRegistry());
      dispatcher.start();
      dispatcher.recoverExpiredLeases();
    }

    // Then
    assertThat(deliveries.find(project, queued.id()).orElseThrow().destinationUrl())
        .isEqualTo(MOVED_URL);
  }

  // ==================== ENDPOINT DELETION TESTS ====================

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "SUCCEEDED, 204, , DELIVERED, ",
    "RETRYABLE_FAILURE, 503, HTTP_5XX, CANCELLED, ENDPOINT_DELETED",
    "PERMANENT_FAILURE, 404, HTTP_4XX, CANCELLED, ENDPOINT_DELETED",
    "UNKNOWN, , TIMEOUT, CANCELLED, ENDPOINT_DELETED"
  })
  void
      givenDeletedEndpoint_whenFinishAttempt_thenAttemptKeepsResultAndDeliveryCancelledUnlessSucceeded(
          AttemptOutcome outcome,
          Integer httpStatus,
          String errorCode,
          DeliveryStatus expectedStatus,
          String expectedReason) {
    // Given: an attempt in flight whose endpoint is deleted before its result arrives
    Delivery claimed = claim(create().id());
    UUID attemptId =
        deliveries
            .startAttempt(project, claimed.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow()
            .id();
    softDeleteEndpoint(project, endpoint);
    Instant retryAt =
        outcome == AttemptOutcome.RETRYABLE_FAILURE || outcome == AttemptOutcome.UNKNOWN
            ? Instant.now().plusSeconds(60)
            : null;

    // When
    boolean finished =
        deliveries.finishAttempt(
            project,
            claimed.id(),
            claimed.leaseToken(),
            attemptId,
            outcome,
            httpStatus,
            7,
            errorCode,
            retryAt);

    // Then: the attempt row records the real result; the delivery is delivered on success and
    // cancelled with ENDPOINT_DELETED otherwise, never rescheduled or dead-lettered
    assertThat(finished).isTrue();
    Map<String, Object> attempt = attemptRow(claimed.id(), 1);
    assertThat(attempt.get("outcome")).isEqualTo(outcome.name());
    assertThat(attempt.get("http_status")).isEqualTo(httpStatus);
    assertThat(attempt.get("error_code")).isEqualTo(errorCode);
    Delivery after = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(after.status()).isEqualTo(expectedStatus);
    assertThat(after.lastErrorCode()).isEqualTo(expectedReason);
    assertThat(after.nextAttemptAt()).isNull();
    assertThat(after.leaseToken()).isNull();
    assertThat(after.terminalAt()).isNotNull();
    assertThat(deliveries.cycles(project, claimed.id(), 100, 0))
        .singleElement()
        .satisfies(cycle -> {
          assertThat(cycle.terminalStatus()).isEqualTo(expectedStatus);
          assertThat(cycle.terminalAt()).isEqualTo(after.terminalAt());
        });
  }

  @ParameterizedTest(name = "{0} queued, at most {1} statements")
  @CsvSource({"1250, 20, 1250, 3, 0", "1250, 2, 1000, 2, 250"})
  void
      givenQueuedDeliveriesOfDeletedEndpoint_whenCancelInTransaction_thenBoundedStatementsAndSweepCancelsTheRest(
          int queued, int maxBatches, int cancelled, int statements, int left) {
    // Given: the endpoint's queued deliveries; its row already soft-deleted, as the deletion's own
    // update leaves it
    seedQueuedOnEndpoint(endpoint, queued);
    softDeleteEndpoint(project, endpoint);

    // When
    var result =
        tx.execute(status ->
            deliveries.cancelQueuedDeliveriesForEndpoint(
                project, endpoint, "ENDPOINT_DELETED", maxBatches));

    // Then: at most maxBatches statements of at most 500 rows (one command id and one database
    // statement timestamp each), every cancelled row's cycle closed at the row's terminal time
    assertThat(result).isEqualTo(new DeliveryStore.Cancelled(cancelled, statements));
    assertThat(
            jdbc.queryForList(
                """
                SELECT count(*) FROM deliveries WHERE project_id=? AND status='CANCELLED'
                GROUP BY cmin::text HAVING count(DISTINCT terminal_at) = 1
                """,
                Integer.class,
                project))
        .as("rows per cancellation statement")
        .hasSize(statements)
        .allSatisfy(rows -> assertThat(rows).isLessThanOrEqualTo(DeliveryStore.CANCEL_BATCH));
    assertThat(countWhere("status IN ('PENDING','RETRY_SCHEDULED')")).isEqualTo(left);
    assertThat(deliveries.cancelQueuedDeliveriesOfDeletedEndpoints(500)).isEqualTo(left);
    assertThat(countWhere("status='CANCELLED' AND last_error_code='ENDPOINT_DELETED'"))
        .isEqualTo(queued);
    assertThat(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM deliveries d JOIN delivery_cycles c
                  ON c.project_id = d.project_id AND c.delivery_id = d.id
                 AND c.cycle_number = d.cycle_number
                WHERE d.status='CANCELLED' AND c.terminal_status='CANCELLED'
                  AND c.terminal_at = d.terminal_at AND d.terminal_at >= d.cycle_started_at
                  AND d.next_attempt_at IS NULL
                """,
                Integer.class))
        .isEqualTo(queued);
  }

  @Test
  void
      givenRowsInEveryStateAndEndpointState_whenSweep_thenOnlyQueuedRowsOfRecentlyDeletedEndpointsCancelled() {
    // Given: endpoint D, deleted now, with a delivery in every state; an active endpoint and one
    // deleted eight days ago with a PENDING row each; another project's endpoint deleted now with a
    // PENDING row
    List<UUID> ids = endpoints(project, 3);
    UUID deleted = ids.get(0);
    UUID active = ids.get(1);
    UUID deletedLongAgo = ids.get(2);
    UUID foreignDeleted = endpoints(foreignProject, 1).getFirst();
    UUID delivered = fanOut(project, List.of(deleted)).getFirst();
    deliver(claim(delivered));
    UUID deadLettered = fanOut(project, List.of(deleted)).getFirst();
    finishClaimed(claim(deadLettered), AttemptOutcome.PERMANENT_FAILURE, 404, "HTTP_4XX", null);
    UUID retrying = fanOut(project, List.of(deleted)).getFirst();
    finishClaimed(
        claim(retrying),
        AttemptOutcome.RETRYABLE_FAILURE,
        503,
        "HTTP_5XX",
        Instant.now().plus(Duration.ofMinutes(10)));
    UUID inFlight = fanOut(project, List.of(deleted)).getFirst();
    Delivery claimedInFlight = claim(inFlight);
    deliveries
        .startAttempt(project, inFlight, claimedInFlight.leaseToken(), Duration.ZERO)
        .attempt()
        .orElseThrow();
    UUID pending = fanOut(project, List.of(deleted)).getFirst();
    UUID activeRow = fanOut(project, List.of(active)).getFirst();
    UUID longAgoRow = fanOut(project, List.of(deletedLongAgo)).getFirst();
    UUID foreignRow = fanOut(foreignProject, List.of(foreignDeleted)).getFirst();
    softDeleteEndpoint(project, deleted);
    softDeleteEndpoint(foreignProject, foreignDeleted);
    jdbc.update(
        "UPDATE endpoints SET deleted_at = clock_timestamp() - interval '8 days' WHERE project_id=? AND id=?",
        project,
        deletedLongAgo);
    Map<UUID, Map<String, Object>> untouched = new HashMap<>();
    for (UUID id : List.of(delivered, deadLettered, inFlight, activeRow, longAgoRow)) {
      untouched.put(id, row(id));
    }

    // When
    int swept = deliveries.cancelQueuedDeliveriesOfDeletedEndpoints(500);

    // Then: the two queued rows of D and the other project's row are cancelled
    assertThat(swept).isEqualTo(3);
    for (UUID id : List.of(pending, retrying)) {
      Delivery cancelled = deliveries.find(project, id).orElseThrow();
      assertThat(cancelled.status()).isEqualTo(DeliveryStatus.CANCELLED);
      assertThat(cancelled.lastErrorCode()).isEqualTo("ENDPOINT_DELETED");
    }
    assertThat(deliveries.find(foreignProject, foreignRow).orElseThrow().status())
        .isEqualTo(DeliveryStatus.CANCELLED);
    // the in-flight, terminal, active and out-of-window rows are untouched
    untouched.forEach((id, before) -> assertThat(row(id)).as("row %s", id).isEqualTo(before));
    assertThat(deliveries.cancelQueuedDeliveriesOfDeletedEndpoints(500)).isZero();
  }

  @Test
  void givenForeignProject_whenCancelQueuedDeliveriesForEndpoint_thenNothingCancelled() {
    // Given: a queued delivery of a deleted endpoint; the foreign project knows the endpoint id
    Delivery queued = create();
    softDeleteEndpoint(project, endpoint);
    Map<String, Object> before = row(queued.id());

    // When
    var result =
        tx.execute(status ->
            deliveries.cancelQueuedDeliveriesForEndpoint(
                foreignProject, endpoint, "ENDPOINT_DELETED", DeliveryStore.MAX_CANCEL_BATCHES));

    // Then: the statement is scoped by the foreign project and matches nothing
    assertThat(result).isEqualTo(new DeliveryStore.Cancelled(0, 1));
    assertThat(row(queued.id())).isEqualTo(before);
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "no statement, 0, 500, ENDPOINT_DELETED",
    "too many statements, 21, 500, ENDPOINT_DELETED",
    "unsafe reason, 20, 500, endpoint deleted",
    "empty sweep batch, 20, 0, ENDPOINT_DELETED",
    "oversized sweep batch, 20, 1001, ENDPOINT_DELETED"
  })
  void givenInvalidArgument_whenCancelOrSweep_thenIllegalArgumentAndNothingChanged(
      String scenario, int maxBatches, int sweepBatch, String reason) {
    // Given
    Delivery queued = create();
    softDeleteEndpoint(project, endpoint);
    Map<String, Object> before = row(queued.id());

    // When / Then
    assertThatThrownBy(() ->
            tx.executeWithoutResult(status -> {
              deliveries.cancelQueuedDeliveriesForEndpoint(project, endpoint, reason, maxBatches);
              deliveries.cancelQueuedDeliveriesOfDeletedEndpoints(sweepBatch);
            }))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(row(queued.id())).isEqualTo(before);
  }

  @Test
  void givenDeletedEndpointQueuedRow_whenLeaseRecoveryTickRuns_thenCancelledInTheSameTick() {
    // Given: a queued delivery of an endpoint deleted without cancelling it (a racing fan-out)
    Delivery queued = create();
    softDeleteEndpoint(project, endpoint);

    // When: one lease-recovery tick of a dispatcher with the production defaults
    try (ThreadPoolExecutor workers = singleWorkerPool()) {
      DeliveryDispatcher dispatcher =
          new DeliveryDispatcher(
              deliveries,
              mock(DeliveryWorker.class),
              new DispatchControlService(new MutableClock(Instant.parse("2026-12-01T00:00:00Z"))),
              defaultDispatcherProperties(),
              workers,
              new LifecycleProperties(),
              new SimpleMeterRegistry());
      dispatcher.start();
      dispatcher.recoverExpiredLeases();
    }

    // Then
    Delivery cancelled = deliveries.find(project, queued.id()).orElseThrow();
    assertThat(cancelled.status()).isEqualTo(DeliveryStatus.CANCELLED);
    assertThat(cancelled.lastErrorCode()).isEqualTo("ENDPOINT_DELETED");
  }

  @Test
  void givenDeletedEndpointClaimReleasedByPreflight_whenSweepRuns_thenCancelledWithoutAttempt() {
    // Given: a claim of a just-deleted endpoint, released by the worker's preflight (the signing
    // secret lookup no longer finds the endpoint, so PREFLIGHT_FAILED reschedules it in 60 s)
    Delivery claimed = claim(create().id());
    softDeleteEndpoint(project, endpoint);
    assertThat(
            deliveries.releasePreflightFailure(
                project,
                claimed.id(),
                claimed.leaseToken(),
                "PREFLIGHT_FAILED",
                Instant.now().plusSeconds(60)))
        .isTrue();
    assertThat(deliveries.find(project, claimed.id()).orElseThrow().status())
        .isEqualTo(DeliveryStatus.RETRY_SCHEDULED);

    // When
    int swept = deliveries.cancelQueuedDeliveriesOfDeletedEndpoints(500);

    // Then: cancelled by the next sweep instead of waiting for its horizon; no attempt consumed
    assertThat(swept).isEqualTo(1);
    Delivery cancelled = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(cancelled.status()).isEqualTo(DeliveryStatus.CANCELLED);
    assertThat(cancelled.lastErrorCode()).isEqualTo("ENDPOINT_DELETED");
    assertThat(cancelled.attemptCount()).isZero();
    assertThat(deliveries.attempts(project, claimed.id(), 100, 0)).isEmpty();
  }

  @Test
  void
      givenExpiredLeaseOfDeletedEndpoint_whenRecoveryThenSweep_thenAttemptUnknownAndDeliveryCancelled() {
    // Given: a worker crashed mid-attempt and the endpoint was deleted meanwhile
    Delivery claimed = claim(create().id());
    deliveries
        .startAttempt(project, claimed.id(), claimed.leaseToken(), Duration.ZERO)
        .attempt()
        .orElseThrow();
    softDeleteEndpoint(project, endpoint);
    expireLease(claimed.id());

    // When
    int recovered = deliveries.recoverExpiredLeases(500).rows();
    int swept = deliveries.cancelQueuedDeliveriesOfDeletedEndpoints(500);

    // Then: recovery records the attempt as UNKNOWN (R3.3, unchanged) and the sweep cancels the
    // rescheduled delivery
    assertThat(recovered).isEqualTo(1);
    assertThat(swept).isEqualTo(1);
    assertThat(attemptRow(claimed.id(), 1).get("outcome")).isEqualTo("UNKNOWN");
    assertThat(attemptRow(claimed.id(), 1).get("error_code")).isEqualTo("LEASE_EXPIRED");
    Delivery cancelled = deliveries.find(project, claimed.id()).orElseThrow();
    assertThat(cancelled.status()).isEqualTo(DeliveryStatus.CANCELLED);
    assertThat(cancelled.lastErrorCode()).isEqualTo("ENDPOINT_DELETED");
  }

  // ==================== HOUSEKEEPING TEST HELPERS ====================

  /**
   * Seeds {@code endpointCount x eventCount} crashed deliveries of {@code projectId}: {@code
   * IN_PROGRESS} under a lease that expired a minute ago, cycle 0 with one {@code STARTED} attempt
   * and a deadline 23 hours ahead. The first {@code exhaustedEndpoints} endpoints' rows have {@code
   * max_attempts=1}, so that attempt was their last.
   */
  private void seedExpiredLeases(
      UUID projectId, int endpointCount, int eventCount, int exhaustedEndpoints) {
    List<UUID> endpointIds = endpoints(projectId, endpointCount);
    List<UUID> exhausted = endpointIds.subList(0, exhaustedEndpoints);
    List<UUID> eventIds = new ArrayList<>();
    tx.executeWithoutResult(status -> {
      for (int index = 0; index < eventCount; index++) {
        UUID eventId = UUID.randomUUID();
        seedEvent(eventId, projectId);
        eventIds.add(eventId);
      }
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,next_attempt_at,lease_owner,lease_token,lease_expires_at,cycle_number,
            cycle_attempt_count,cycle_started_at,cycle_deadline,policy_version,max_attempts)
          SELECT gen_random_uuid(), ev.project_id, ev.id, en.id, en.url, 'IN_PROGRESS', 1, NULL,
            'crashed-node', gen_random_uuid(),
            clock_timestamp() - interval '1 minute' - random() * interval '1 second', 0, 1,
            clock_timestamp() - interval '1 hour', clock_timestamp() + interval '23 hours', 'v1',
            CASE WHEN en.id = ANY(?::uuid[]) THEN 1 ELSE 8 END
          FROM events ev JOIN endpoints en ON en.project_id = ev.project_id
          WHERE ev.project_id = ? AND ev.id = ANY(?::uuid[]) AND en.id = ANY(?::uuid[])
          """,
          new SqlArrayValue("uuid", exhausted.toArray()),
          projectId,
          new SqlArrayValue("uuid", eventIds.toArray()),
          new SqlArrayValue("uuid", endpointIds.toArray()));
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts)
          SELECT project_id, id, 0, cycle_started_at, cycle_deadline, policy_version, max_attempts
          FROM deliveries d WHERE project_id = ? AND NOT EXISTS (
            SELECT 1 FROM delivery_cycles c WHERE c.project_id = d.project_id AND c.delivery_id = d.id)
          """,
          projectId);
      jdbc.update(
          """
          INSERT INTO delivery_attempts(id,project_id,delivery_id,attempt_number,cycle_number,
            lease_token,started_at,attempted_at,outcome)
          SELECT gen_random_uuid(), project_id, id, 1, 0, lease_token,
            clock_timestamp() - interval '2 minutes', clock_timestamp() - interval '2 minutes',
            'STARTED'
          FROM deliveries d WHERE project_id = ? AND status = 'IN_PROGRESS' AND NOT EXISTS (
            SELECT 1 FROM delivery_attempts a WHERE a.project_id = d.project_id AND a.delivery_id = d.id)
          """,
          projectId);
    });
  }

  /**
   * Seeds {@code endpointCount x eventCount} queued deliveries of {@code projectId}, half {@code
   * PENDING} and half {@code RETRY_SCHEDULED}, whose cycle deadline is {@code clock_timestamp()
   * <deadlineOffset>} (a test constant such as {@code - interval '1 hour'}).
   */
  private void seedQueued(
      UUID projectId, int endpointCount, int eventCount, String deadlineOffset) {
    List<UUID> endpointIds = endpoints(projectId, endpointCount);
    List<UUID> eventIds = new ArrayList<>();
    tx.executeWithoutResult(status -> {
      for (int index = 0; index < eventCount; index++) {
        UUID eventId = UUID.randomUUID();
        seedEvent(eventId, projectId);
        eventIds.add(eventId);
      }
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,
            cycle_deadline,policy_version,max_attempts)
          SELECT gen_random_uuid(), ev.project_id, ev.id, en.id, en.url,
            CASE WHEN random() < 0.5 THEN 'PENDING' ELSE 'RETRY_SCHEDULED' END, 0,
            clock_timestamp() %1$s - interval '1 minute', 0, 0,
            clock_timestamp() - interval '25 hours', clock_timestamp() %1$s
              - random() * interval '1 minute', 'v1', 8
          FROM events ev JOIN endpoints en ON en.project_id = ev.project_id
          WHERE ev.project_id = ? AND ev.id = ANY(?::uuid[]) AND en.id = ANY(?::uuid[])
          """
              .formatted(deadlineOffset),
          projectId,
          new SqlArrayValue("uuid", eventIds.toArray()),
          new SqlArrayValue("uuid", endpointIds.toArray()));
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts)
          SELECT project_id, id, 0, cycle_started_at, cycle_deadline, policy_version, max_attempts
          FROM deliveries d WHERE project_id = ? AND event_id = ANY(?::uuid[])
          """,
          projectId,
          new SqlArrayValue("uuid", eventIds.toArray()));
    });
  }

  /**
   * Turns {@code id} (fresh, cycle 0) into a replayed delivery crashed in cycle 1: cycle 0
   * dead-lettered with 8 attempts, cycle 1 started 10 minutes ago with a 1 hour deadline, attempt 9
   * failed under {@code oldToken}, attempt 10 {@code STARTED} under {@code token}, whose lease
   * expired a second ago.
   */
  private void seedReplayCycleInProgress(UUID id, UUID oldToken, UUID token) {
    UUID apiKey = UUID.randomUUID();
    tx.executeWithoutResult(status -> {
      jdbc.update(
          "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'replay',?,?)",
          apiKey,
          project,
          "r33" + apiKey.toString().substring(0, 8),
          "b".repeat(64));
      jdbc.update(
          """
          UPDATE delivery_cycles SET started_at=clock_timestamp()-interval '30 hours',
            deadline=clock_timestamp()-interval '6 hours', terminal_status='DEAD_LETTERED',
            terminal_at=clock_timestamp()-interval '6 hours'
          WHERE project_id=? AND delivery_id=? AND cycle_number=0
          """,
          project,
          id);
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts,replay_key,replay_fingerprint,actor_api_key_id,reason)
          VALUES (?,?,1,clock_timestamp()-interval '10 minutes',clock_timestamp()+interval '1 hour',
            'v1',8,?,?,?,'manual-replay')
          """,
          project,
          id,
          "replay-" + id,
          "c".repeat(64),
          apiKey);
      jdbc.update(
          """
          UPDATE deliveries SET status='IN_PROGRESS', next_attempt_at=NULL, cycle_number=1,
            attempt_count=10, cycle_attempt_count=2,
            cycle_started_at=clock_timestamp()-interval '10 minutes',
            cycle_deadline=clock_timestamp()+interval '1 hour', lease_owner='crashed-node',
            lease_token=?, lease_expires_at=clock_timestamp()-interval '1 second'
          WHERE project_id=? AND id=?
          """,
          token,
          project,
          id);
      jdbc.update(
          """
          INSERT INTO delivery_attempts(id,project_id,delivery_id,attempt_number,cycle_number,
            lease_token,started_at,attempted_at,completed_at,outcome,http_status,duration_ms,error_code)
          VALUES (?,?,?,9,1,?,clock_timestamp()-interval '5 minutes',
            clock_timestamp()-interval '5 minutes',clock_timestamp()-interval '299 seconds',
            'RETRYABLE_FAILURE',503,20,'HTTP_5XX')
          """,
          UUID.randomUUID(),
          project,
          id,
          oldToken);
      jdbc.update(
          """
          INSERT INTO delivery_attempts(id,project_id,delivery_id,attempt_number,cycle_number,
            lease_token,started_at,attempted_at,outcome)
          VALUES (?,?,?,10,1,?,clock_timestamp()-interval '2 minutes',
            clock_timestamp()-interval '2 minutes','STARTED')
          """,
          UUID.randomUUID(),
          project,
          id,
          token);
    });
  }

  /** Moves a fresh queued delivery's cycle (row and cycle 0) one hour past its deadline. */
  private void pastDeadline(UUID id) {
    tx.executeWithoutResult(status -> {
      jdbc.update(
          """
          UPDATE deliveries SET cycle_started_at=clock_timestamp()-interval '2 hours',
          cycle_deadline=clock_timestamp()-interval '1 hour',next_attempt_at=clock_timestamp()-interval '90 minutes'
          WHERE project_id=? AND id=?
          """,
          project,
          id);
      jdbc.update(
          """
          UPDATE delivery_cycles SET started_at=clock_timestamp()-interval '2 hours',deadline=clock_timestamp()-interval '1 hour'
          WHERE project_id=? AND delivery_id=?
          """,
          project,
          id);
    });
  }

  /** Asserts {@code id} was dead-lettered by horizon expiry with {@code reason}, no attempt. */
  private void assertExpired(UUID id, String reason) {
    Delivery dead = deliveries.find(project, id).orElseThrow();
    assertThat(dead.status()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(dead.lastErrorCode()).isEqualTo(reason);
    assertThat(dead.terminalAt()).isNotNull();
    assertThat(dead.nextAttemptAt()).isNull();
    assertThat(deliveries.attempts(project, id, 100, 0)).isEmpty();
    assertThat(dead.attemptCount()).isZero();
    assertThat(deliveries.cycles(project, id, 100, 0))
        .singleElement()
        .satisfies(cycle -> {
          assertThat(cycle.terminalStatus()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
          assertThat(cycle.terminalAt()).isEqualTo(dead.terminalAt());
        });
  }

  /** Lets the lease of claimed delivery {@code id} expire a second ago. */
  private void expireLease(UUID id) {
    jdbc.update(
        "UPDATE deliveries SET lease_expires_at=clock_timestamp()-interval '1 second' WHERE project_id=? AND id=?",
        project,
        id);
  }

  /** True once {@code id} is no longer in flight or its lease has expired by the database clock. */
  private boolean leaseExpired(UUID id) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            """
            SELECT status <> 'IN_PROGRESS' OR lease_expires_at <= clock_timestamp()
            FROM deliveries WHERE project_id=? AND id=?
            """,
            Boolean.class,
            project,
            id));
  }

  private Map<String, Object> attemptRow(UUID deliveryId, int attemptNumber) {
    return jdbc.queryForMap(
        "SELECT * FROM delivery_attempts WHERE project_id=? AND delivery_id=? AND attempt_number=?",
        project,
        deliveryId,
        attemptNumber);
  }

  /** Deliveries of the test schema matching {@code predicate}. */
  private int countWhere(String predicate, Object... arguments) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM deliveries WHERE " + predicate, Integer.class, arguments);
  }

  /** The dispatcher settings an operator gets without configuring anything but the owner. */
  private static DeliveryDispatcherProperties defaultDispatcherProperties() {
    return new Binder(
            new MapConfigurationPropertySource(
                Map.of("hookrelay.delivery.dispatcher.instance-id", "housekeeping-node")))
        .bindOrCreate("hookrelay.delivery.dispatcher", DeliveryDispatcherProperties.class);
  }

  /** A worker pool the housekeeping tick never uses; the dispatcher only reads its size. */
  private static ThreadPoolExecutor singleWorkerPool() {
    return new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));
  }

  /** Captures every event of the {@link DeliveryStore} logger until released. */
  private static ListAppender<ILoggingEvent> captureStoreLogs() {
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    ((Logger) LoggerFactory.getLogger(DeliveryStore.class)).addAppender(appender);
    return appender;
  }

  private static void releaseStoreLogs(ListAppender<ILoggingEvent> appender) {
    ((Logger) LoggerFactory.getLogger(DeliveryStore.class)).detachAppender(appender);
    appender.stop();
  }

  /**
   * Seeds {@code count} queued deliveries of {@code endpointId} (project {@link #project}) at the
   * endpoint's URL in one transaction, half {@code PENDING} and half {@code RETRY_SCHEDULED}, due
   * in an hour, each with its own event and cycle 0.
   */
  private void seedQueuedOnEndpoint(UUID endpointId, int count) {
    tx.executeWithoutResult(status -> {
      jdbc.update(
          """
          INSERT INTO events(id,project_id,event_type,payload,request_fingerprint)
          SELECT gen_random_uuid(), ?, 'bulk.created', '{}', repeat('a', 64)
          FROM generate_series(1, ?)
          """,
          project,
          count);
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,
            cycle_deadline,policy_version,max_attempts)
          SELECT gen_random_uuid(), ev.project_id, ev.id, en.id, en.url,
            CASE WHEN random() < 0.5 THEN 'PENDING' ELSE 'RETRY_SCHEDULED' END, 0,
            clock_timestamp() + interval '1 hour', 0, 0, clock_timestamp(),
            clock_timestamp() + interval '23 hours', 'v1', 8
          FROM events ev JOIN endpoints en ON en.project_id = ev.project_id AND en.id = ?
          WHERE ev.project_id = ? AND ev.event_type = 'bulk.created'
          """,
          endpointId,
          project);
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts)
          SELECT project_id, id, 0, cycle_started_at, cycle_deadline, policy_version, max_attempts
          FROM deliveries d WHERE project_id = ? AND NOT EXISTS (
            SELECT 1 FROM delivery_cycles c WHERE c.project_id = d.project_id AND c.delivery_id = d.id)
          """,
          project);
    });
  }

  /** Soft-deletes an endpoint the way {@code WebhookEndpointRepository.softDelete} does. */
  private void softDeleteEndpoint(UUID projectId, UUID endpointId) {
    jdbc.update(
        "UPDATE endpoints SET deleted_at = clock_timestamp(), updated_at = clock_timestamp() WHERE project_id=? AND id=?",
        projectId,
        endpointId);
  }

  /** Starts and finishes a claimed delivery with the given result. */
  private void finishClaimed(
      Delivery claimed,
      AttemptOutcome outcome,
      Integer httpStatus,
      String errorCode,
      Instant retryAt) {
    UUID attemptId =
        deliveries
            .startAttempt(claimed.projectId(), claimed.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow()
            .id();
    assertThat(
            deliveries.finishAttempt(
                claimed.projectId(),
                claimed.id(),
                claimed.leaseToken(),
                attemptId,
                outcome,
                httpStatus,
                1,
                errorCode,
                retryAt))
        .isTrue();
  }

  /** {@code endpoint_dispatch_controls} rows of {@code (projectId, endpointId)}. */
  private int controlRows(UUID projectId, UUID endpointId) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM endpoint_dispatch_controls WHERE project_id=? AND endpoint_id=?",
        Integer.class,
        projectId,
        endpointId);
  }

  /**
   * Whether a separate session could lock the endpoint's control row now ({@code SKIP LOCKED}, so
   * the probe never waits). The probe's own lock ends with its auto-committed statement.
   */
  private boolean controlRowFreeForAnotherSession(UUID projectId, UUID endpointId) {
    JdbcTemplate otherSession =
        new JdbcTemplate(
            new DriverManagerDataSource(
                source.getUrl(), source.getUsername(), source.getPassword()));
    return otherSession.queryForObject(
            """
            SELECT count(*) FROM (
              SELECT 1 FROM endpoint_dispatch_controls
              WHERE project_id=? AND endpoint_id=? FOR UPDATE SKIP LOCKED) probe
            """,
            Integer.class,
            projectId,
            endpointId)
        == 1;
  }

  /**
   * Whether a separate session could take {@code strength} on the endpoint row of {@link #project}
   * now ({@code SKIP LOCKED}, so the probe never waits); its lock ends with its auto-committed
   * statement. {@code strength} is one of the four PostgreSQL row-lock clauses, never input.
   */
  private boolean endpointRowLockableByAnotherSession(String strength) {
    JdbcTemplate otherSession =
        new JdbcTemplate(
            new DriverManagerDataSource(
                source.getUrl(), source.getUsername(), source.getPassword()));
    return otherSession.queryForObject(
            "SELECT count(*) FROM (SELECT 1 FROM endpoints WHERE project_id=? AND id=? "
                + strength
                + " SKIP LOCKED) probe",
            Integer.class,
            project,
            endpoint)
        == 1;
  }

  /**
   * The delivery row of {@link #project} without {@code destination_url} and {@code updated_at}.
   */
  private Map<String, Object> rowWithoutDestination(UUID id) {
    Map<String, Object> row = new HashMap<>(row(id));
    row.remove("destination_url");
    row.remove("updated_at");
    return row;
  }

  // ==================== CLAIM CONTENTION TESTS ====================

  /**
   * Finding F3 (remediation step R5.4b): a claim that runs while another instance's claim holds the
   * control rows of the oldest candidates takes the next oldest instead of coming back empty. The
   * held rows stand for that other claim (a session holding them {@code FOR UPDATE}, as its
   * statement 2 does until commit).
   */
  @Test
  void givenOldestCandidatesHeldByAConcurrentClaim_whenClaimBatch_thenNextOldestEndpointsClaimed()
      throws Exception {
    // Given: eight endpoints with one due delivery each, in due order; another session holds the
    // control rows of the four oldest
    List<UUID> endpoints = endpoints(project, 8);
    List<UUID> due = fanOut(project, endpoints);
    dueInListOrder(due);
    List<Delivery> claimed;
    try (Connection holder = source.getConnection()) {
      holder.setAutoCommit(false);
      for (UUID held : endpoints.subList(0, 4)) {
        lockControlRow(holder, project, held);
      }

      // When: a claim with four free workers, which must skip and not wait
      claimed =
          assertTimeoutPreemptively(
              Duration.ofSeconds(2),
              () -> deliveries.claimBatch("second-node", LEASE, 4, 16, Set.of()));
      holder.commit();
    }

    // Then: the four next oldest, in due order
    assertThat(claimed).extracting(Delivery::id).containsExactlyElementsOf(due.subList(4, 8));
    assertThat(endpointsWithTwoInFlight()).isEmpty();
  }

  /**
   * Finding F3, the slots of statement 2: the four oldest candidates' endpoints go in flight after
   * statement 2 locked their control rows, as when another instance's claim of them committed after
   * statement 2's snapshot and just before it reached the rows. Statement 3 drops all four; the
   * claim then runs statements 2 and 3 again for its four free workers and takes the next four
   * instead of coming back empty.
   */
  @Test
  void
      givenLockedOldestCandidatesGoInFlightBeforeStatementThree_whenClaimBatch_thenNextOldestClaimedInASecondRound() {
    // Given: eight endpoints with one due delivery each, in due order
    List<UUID> endpoints = endpoints(project, 8);
    List<UUID> due = fanOut(project, endpoints);
    dueInListOrder(due);

    // When: after the first statement 2 locked the four oldest control rows, a session that
    // bypasses them commits those four deliveries IN_PROGRESS
    List<Delivery> claimed =
        deliveries.claimBatch(
            "first-node",
            LEASE,
            4,
            16,
            Set.of(),
            () -> {},
            () ->
                CompletableFuture.runAsync(
                        () -> {
                          for (UUID taken : due.subList(0, 4)) {
                            assertThat(
                                    jdbc.update(
                                        """
                                        UPDATE deliveries SET status='IN_PROGRESS', next_attempt_at=NULL,
                                          lease_owner='bypassing-node', lease_token=gen_random_uuid(),
                                          lease_expires_at=now() + interval '1 minute'
                                        WHERE project_id=? AND id=?
                                        """,
                                        project,
                                        taken))
                                .isOne();
                          }
                        })
                    .orTimeout(10, TimeUnit.SECONDS)
                    .join());

    // Then: the four next oldest, in due order, and never two in flight on one endpoint
    assertThat(claimed).extracting(Delivery::id).containsExactlyElementsOf(due.subList(4, 8));
    assertThat(endpointsWithTwoInFlight()).isEmpty();
  }

  /**
   * Finding F3, the widest claim: a claim with one free worker runs while another instance's claim
   * of its whole pool (sixteen workers) holds the control rows of the sixteen oldest candidates.
   * Over-selecting four times the claim's own free workers (four candidates, all held) comes back
   * empty; four times the fleet's widest claim reaches past them.
   */
  @Test
  void
      givenWidestClaimHoldsTheOldestCandidates_whenClaimBatchWithOneFreeWorker_thenNextOldestClaimed()
          throws Exception {
    // Given: twenty endpoints with one due delivery each, in due order; another session holds the
    // control rows of the sixteen oldest, as a concurrent claim of sixteen rows does until commit
    List<UUID> endpoints = endpoints(project, 20);
    List<UUID> due = fanOut(project, endpoints);
    dueInListOrder(due);
    List<Delivery> claimed;
    try (Connection holder = source.getConnection()) {
      holder.setAutoCommit(false);
      for (UUID held : endpoints.subList(0, 16)) {
        lockControlRow(holder, project, held);
      }

      // When: one free worker, in a fleet whose widest claim takes sixteen rows
      claimed =
          assertTimeoutPreemptively(
              Duration.ofSeconds(2),
              () -> deliveries.claimBatch("second-node", LEASE, 1, 20, Set.of(), 16));
      holder.commit();
    }

    // Then: the seventeenth oldest
    assertThat(claimed).extracting(Delivery::id).containsExactly(due.get(16));
    assertThat(endpointsWithTwoInFlight()).isEmpty();
  }

  /**
   * Finding F3: another instance claims and commits the oldest candidates between this claim's
   * statement 1 and statement 2. Statement 2 must pass over those endpoints (now in flight) and
   * lock the next oldest, instead of locking the released control rows and having statement 3 drop
   * every one of them.
   */
  @Test
  void
      givenAnotherInstanceClaimedTheOldestCandidatesAfterStatementOne_whenClaimBatch_thenNextOldestClaimed() {
    // Given: eight endpoints with one due delivery each, in due order, and a second store
    List<UUID> endpoints = endpoints(project, 8);
    List<UUID> due = fanOut(project, endpoints);
    dueInListOrder(due);
    DeliveryStore otherInstance =
        new DeliveryStore(jdbc, tx, retryScheduler, new NoOpDeliveryMutationListener());
    AtomicReference<List<Delivery>> otherClaim = new AtomicReference<>();

    // When: after statement 1 ranked all eight, the other instance claims four on its own
    // connection and commits; then this claim locks and claims
    List<Delivery> claimed =
        deliveries.claimBatch(
            "first-node",
            LEASE,
            4,
            16,
            Set.of(),
            () ->
                otherClaim.set(
                    CompletableFuture.supplyAsync(
                            () -> otherInstance.claimBatch("second-node", LEASE, 4, 16, Set.of()))
                        .orTimeout(10, TimeUnit.SECONDS)
                        .join()));

    // Then: the other instance took the four oldest, this claim the four after them
    assertThat(otherClaim.get())
        .extracting(Delivery::id)
        .containsExactlyElementsOf(due.subList(0, 4));
    assertThat(claimed).extracting(Delivery::id).containsExactlyElementsOf(due.subList(4, 8));
    assertThat(endpointsWithTwoInFlight()).isEmpty();
  }

  @Test
  void
      givenMoreLockableCandidatesThanFree_whenClaimBatch_thenControlRowsOfOnlyFreeCandidatesLocked() {
    // Given: eight endpoints with one due delivery each, in due order
    List<UUID> endpoints = endpoints(project, 8);
    List<UUID> due = fanOut(project, endpoints);
    dueInListOrder(due);
    List<UUID> lockedDuringClaim = new ArrayList<>();

    // When: a claim with three free workers; after its statement 2 another session probes every
    // control row with SKIP LOCKED
    List<Delivery> claimed =
        deliveries.claimBatch(
            "batch-node",
            LEASE,
            3,
            16,
            Set.of(),
            () -> {},
            () ->
                CompletableFuture.runAsync(() ->
                        endpoints.stream()
                            .filter(endpoint -> !controlRowFreeForAnotherSession(project, endpoint))
                            .forEach(lockedDuringClaim::add))
                    .orTimeout(10, TimeUnit.SECONDS)
                    .join());

    // Then: the over-selected candidates were walked in due order and only three rows locked
    assertThat(lockedDuringClaim).containsExactlyElementsOf(endpoints.subList(0, 3));
    assertThat(claimed).extracting(Delivery::id).containsExactlyElementsOf(due.subList(0, 3));
  }

  /**
   * Statement 3's fresh snapshot stays the last line of defence (ADR-017): a delivery of the
   * endpoint that became {@code IN_PROGRESS} after statement 2 locked the control row, here written
   * by a session that bypasses the control row, makes statement 3 claim nothing for the endpoint.
   */
  @Test
  void
      givenInFlightCommittedAfterControlRowLocked_whenClaimBatch_thenStatementThreeSkipsTheEndpoint() {
    // Given: one endpoint with its head and a second due row
    List<UUID> endpoints = endpoints(project, 1);
    UUID second = fanOut(project, endpoints).getFirst();
    UUID head = fanOut(project, endpoints).getFirst();
    jdbc.update(
        "UPDATE deliveries SET next_attempt_at=next_attempt_at-interval '1 minute'"
            + " WHERE project_id=? AND id=?",
        project,
        head);

    // When: between statements 2 and 3 another session commits the second row IN_PROGRESS
    List<Delivery> claimed =
        deliveries.claimBatch(
            "first-node",
            LEASE,
            16,
            16,
            Set.of(),
            () -> {},
            () ->
                CompletableFuture.runAsync(() ->
                        assertThat(
                                jdbc.update(
                                    """
                                    UPDATE deliveries SET status='IN_PROGRESS', next_attempt_at=NULL,
                                      lease_owner='bypassing-node', lease_token=gen_random_uuid(),
                                      lease_expires_at=now() + interval '1 minute'
                                    WHERE project_id=? AND id=?
                                    """,
                                    project,
                                    second))
                            .isOne())
                    .orTimeout(10, TimeUnit.SECONDS)
                    .join());

    // Then
    assertThat(claimed).isEmpty();
    assertThat(deliveries.find(project, head).orElseThrow().status())
        .isEqualTo(DeliveryStatus.PENDING);
    assertThat(endpointsWithTwoInFlight()).isEmpty();
  }

  // ==================== CLAIM COMMIT TESTS ====================

  /**
   * The claim transaction commits without waiting for its WAL flush (ADR-017 amendment of
   * 2026-12-15): {@code synchronous_commit} is {@code off} inside it, set with {@code SET LOCAL}.
   */
  @Test
  void givenDueDelivery_whenClaimBatch_thenClaimTransactionCommitsAsynchronously() {
    // Given
    List<UUID> endpoints = endpoints(project, 1);
    UUID due = fanOut(project, endpoints).getFirst();
    AtomicReference<String> insideClaim = new AtomicReference<>();

    // When: the setting is read inside the claim transaction, after its control rows are locked
    List<Delivery> claimed =
        deliveries.claimBatch(
            "async-node",
            LEASE,
            16,
            16,
            Set.of(),
            () -> {},
            () ->
                insideClaim.set(
                    jdbc.queryForObject(
                        "SELECT current_setting('synchronous_commit')", String.class)));

    // Then
    assertThat(claimed).extracting(Delivery::id).containsExactly(due);
    assertThat(insideClaim.get()).isEqualTo("off");
  }

  /**
   * A claim that joins its caller's transaction leaves that transaction's commit synchronous: only
   * a claim's own transaction may lose its commit in a crash.
   */
  @Test
  void givenClaimInsideCallersTransaction_whenClaimBatch_thenCallersCommitStaysSynchronous() {
    // Given
    List<UUID> endpoints = endpoints(project, 1);
    UUID due = fanOut(project, endpoints).getFirst();

    // When: the claim joins a transaction its caller opened
    String afterClaim =
        tx.execute(status -> {
          assertThat(deliveries.claimBatch("joined-node", LEASE, 16, 16, Set.of()))
              .extracting(Delivery::id)
              .containsExactly(due);
          return jdbc.queryForObject("SELECT current_setting('synchronous_commit')", String.class);
        });

    // Then
    assertThat(afterClaim).isEqualTo("on");
  }

  /**
   * {@code SET LOCAL} ends with the claim transaction, committed or rolled back, so the pooled
   * connection, and the {@code startAttempt} and {@code finishAttempt} transactions that later run
   * on it, keep the session's synchronous commit.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void givenClaimOnOneConnection_whenClaimEnds_thenConnectionKeepsSynchronousCommit(
      boolean commits) {
    // Given: a store whose every statement runs on one connection
    SingleConnectionDataSource connection =
        new SingleConnectionDataSource(
            source.getUrl(), postgres.getUsername(), postgres.getPassword(), true);
    try {
      JdbcTemplate single = new JdbcTemplate(connection);
      DeliveryStore store =
          new DeliveryStore(
              single,
              new TransactionTemplate(new DataSourceTransactionManager(connection)),
              retryScheduler,
              new NoOpDeliveryMutationListener());
      List<UUID> endpoints = endpoints(project, 1);
      fanOut(project, endpoints);
      assertThat(single.queryForObject("SHOW synchronous_commit", String.class)).isEqualTo("on");

      // When: a claim commits, or fails after its control rows are locked and rolls back
      Runnable afterLocks =
          commits
              ? () -> {}
              : () -> {
                throw new IllegalStateException("claim failed after statement 2");
              };
      try {
        store.claimBatch("single-node", LEASE, 16, 16, Set.of(), () -> {}, afterLocks);
      } catch (IllegalStateException expected) {
        assertThat(commits).isFalse();
      }

      // Then
      assertThat(single.queryForObject("SHOW synchronous_commit", String.class)).isEqualTo("on");
      assertThat(
              jdbc.queryForObject(
                  "SELECT count(*) FROM deliveries WHERE status='IN_PROGRESS'", Integer.class))
          .isEqualTo(commits ? 1 : 0);
    } finally {
      connection.destroy();
    }
  }

  // ==================== CLAIM TEST HELPERS ====================

  /** Inserts {@code count} enabled endpoints of {@code projectId}; returns their ids. */
  private List<UUID> endpoints(UUID projectId, int count) {
    List<UUID> ids = new ArrayList<>();
    for (int index = 0; index < count; index++) {
      UUID id = UUID.randomUUID();
      jdbc.update(
          """
          INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,signing_secret_key_version)
          VALUES (?,?,?,'synthetic-ciphertext',?,'v1')
          """,
          id,
          projectId,
          "https://8.8.8.8/claim-" + id,
          new byte[12]);
      ids.add(id);
    }
    return ids;
  }

  /** Fans one new event out to {@code recipients}; returns the delivery ids in recipient order. */
  private List<UUID> fanOut(UUID projectId, List<UUID> recipients) {
    UUID eventId = UUID.randomUUID();
    seedEvent(eventId, projectId);
    fanouts.create(projectId, eventId, recipients, body, policy);
    return recipients.stream()
        .map(recipient ->
            jdbc.queryForObject(
                "SELECT id FROM deliveries WHERE project_id=? AND event_id=? AND endpoint_id=?",
                UUID.class,
                projectId,
                eventId,
                recipient))
        .toList();
  }

  /** Makes the deliveries due one second apart in list order, the first the oldest. */
  private void dueInListOrder(List<UUID> ids) {
    for (int index = 0; index < ids.size(); index++) {
      jdbc.update(
          "UPDATE deliveries SET next_attempt_at = now() - (? * interval '1 second')"
              + " WHERE project_id = ? AND id = ?",
          ids.size() - index,
          project,
          ids.get(index));
    }
  }

  /** Locks one control row {@code FOR UPDATE} in {@code holder}'s open transaction. */
  private static void lockControlRow(Connection holder, UUID projectId, UUID endpointId)
      throws Exception {
    try (PreparedStatement lock =
        holder.prepareStatement(
            "SELECT endpoint_id FROM endpoint_dispatch_controls"
                + " WHERE project_id=? AND endpoint_id=? FOR UPDATE")) {
      lock.setObject(1, projectId);
      lock.setObject(2, endpointId);
      try (ResultSet locked = lock.executeQuery()) {
        assertThat(locked.next()).as("control row of %s locked", endpointId).isTrue();
      }
    }
  }

  /** Completes a claimed delivery successfully, so its endpoint's next row becomes the head. */
  private void deliver(Delivery claimed) {
    var attempt =
        deliveries
            .startAttempt(claimed.projectId(), claimed.id(), claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow();
    assertThat(
            deliveries.finishAttempt(
                claimed.projectId(),
                claimed.id(),
                claimed.leaseToken(),
                attempt.id(),
                AttemptOutcome.SUCCEEDED,
                204,
                1,
                null,
                null))
        .isTrue();
  }

  private Map<UUID, Long> inFlightPerEndpoint() {
    Map<UUID, Long> counts = new HashMap<>();
    jdbc.query(
        "SELECT endpoint_id, count(*) AS n FROM deliveries WHERE status='IN_PROGRESS' GROUP BY endpoint_id",
        rs -> {
          counts.put(rs.getObject("endpoint_id", UUID.class), rs.getLong("n"));
        });
    return counts;
  }

  private List<UUID> endpointsWithTwoInFlight() {
    return jdbc.queryForList(
        "SELECT endpoint_id FROM deliveries WHERE status='IN_PROGRESS' GROUP BY 1 HAVING count(*)>1",
        UUID.class);
  }

  /** Relation locks this session holds on the control tables and on endpoints. */
  private List<Map<String, Object>> heldLocks() {
    return jdbc.queryForList(
        """
        SELECT c.relname, l.mode FROM pg_locks l JOIN pg_class c ON c.oid = l.relation
        WHERE l.pid = pg_backend_pid() AND l.locktype = 'relation'
          AND c.relnamespace = current_schema()::regnamespace
          AND c.relname IN ('project_dispatch_controls','endpoint_dispatch_controls','endpoints')
        """);
  }

  /**
   * Puts a delivery into the state {@code mutation} needs; returns the call (it asserts success).
   */
  private Runnable prepare(Mutation mutation) {
    if (mutation == Mutation.EXPIRE_HORIZON) {
      Delivery queued = create();
      tx.executeWithoutResult(status -> {
        jdbc.update(
            """
            UPDATE deliveries SET cycle_started_at=clock_timestamp()-interval '2 hours',
            cycle_deadline=clock_timestamp()-interval '1 hour',next_attempt_at=clock_timestamp()-interval '90 minutes'
            WHERE project_id=? AND id=?
            """,
            project,
            queued.id());
        jdbc.update(
            """
            UPDATE delivery_cycles SET started_at=clock_timestamp()-interval '2 hours',deadline=clock_timestamp()-interval '1 hour'
            WHERE project_id=? AND delivery_id=?
            """,
            project,
            queued.id());
      });
      return () -> assertThat(deliveries.expireHorizon(project, queued.id())).isTrue();
    }
    if (mutation == Mutation.EXPIRE_HORIZONS_BATCH) {
      Delivery queued = create();
      pastDeadline(queued.id());
      return () -> assertThat(deliveries.expireHorizons(500).rows()).isEqualTo(1);
    }
    if (mutation == Mutation.RETARGET_NON_TERMINAL_DELIVERIES) {
      create();
      return () ->
          assertThat(deliveries.retargetNonTerminalDeliveries(project, endpoint, MOVED_URL))
              .isEqualTo(new DeliveryStore.Retargeted(1, 1));
    }
    if (mutation == Mutation.RECONCILE_STALE_DESTINATIONS_BATCH) {
      create();
      jdbc.update(
          "UPDATE endpoints SET url=?, updated_at=clock_timestamp(), url_changed_at=clock_timestamp()"
              + " WHERE project_id=? AND id=?",
          MOVED_URL,
          project,
          endpoint);
      return () -> assertThat(deliveries.reconcileStaleDestinations(500)).isEqualTo(1);
    }
    if (mutation == Mutation.CANCEL_QUEUED_DELIVERIES_FOR_ENDPOINT) {
      create();
      softDeleteEndpoint(project, endpoint);
      return () ->
          assertThat(
                  deliveries.cancelQueuedDeliveriesForEndpoint(
                      project, endpoint, "ENDPOINT_DELETED", DeliveryStore.MAX_CANCEL_BATCHES))
              .isEqualTo(new DeliveryStore.Cancelled(1, 1));
    }
    if (mutation == Mutation.CANCEL_QUEUED_DELIVERIES_OF_DELETED_ENDPOINTS_BATCH) {
      create();
      softDeleteEndpoint(project, endpoint);
      return () ->
          assertThat(deliveries.cancelQueuedDeliveriesOfDeletedEndpoints(500)).isEqualTo(1);
    }
    Delivery claimed = claim(create().id());
    UUID id = claimed.id();
    UUID token = claimed.leaseToken();
    return switch (mutation) {
      case START_ATTEMPT ->
          () ->
              assertThat(deliveries.startAttempt(project, id, token, Duration.ZERO).attempt())
                  .isPresent();
      case FINISH_ATTEMPT -> {
        UUID attemptId =
            deliveries.startAttempt(project, id, token, Duration.ZERO).attempt().orElseThrow().id();
        yield () ->
            assertThat(
                    deliveries.finishAttempt(
                        project,
                        id,
                        token,
                        attemptId,
                        AttemptOutcome.SUCCEEDED,
                        204,
                        1,
                        null,
                        null))
                .isTrue();
      }
      case RECOVER_EXPIRED -> {
        jdbc.update(
            "UPDATE deliveries SET lease_expires_at=clock_timestamp()-interval '1 second' WHERE project_id=? AND id=?",
            project,
            id);
        yield () -> assertThat(deliveries.recoverExpired(project, id, token)).isTrue();
      }
      case RELEASE_PREFLIGHT_FAILURE ->
          () ->
              assertThat(
                      deliveries.releasePreflightFailure(
                          project, id, token, "SIGNING_UNAVAILABLE", Instant.now().plusSeconds(60)))
                  .isTrue();
      case RELEASE_CLAIM ->
          () ->
              assertThat(deliveries.releaseClaim(project, id, token, "WORKER_SATURATED")).isTrue();
      case CANCEL -> () -> assertThat(deliveries.cancel(project, id, "CANCELLED")).isTrue();
      case RECOVER_EXPIRED_LEASES_BATCH -> {
        deliveries.startAttempt(project, id, token, Duration.ZERO).attempt().orElseThrow();
        expireLease(id);
        yield () -> assertThat(deliveries.recoverExpiredLeases(500).rows()).isEqualTo(1);
      }
      case FINISH_ATTEMPT_OF_DELETED_ENDPOINT -> {
        UUID attemptId =
            deliveries.startAttempt(project, id, token, Duration.ZERO).attempt().orElseThrow().id();
        softDeleteEndpoint(project, endpoint);
        yield () -> {
          assertThat(
                  deliveries.finishAttempt(
                      project,
                      id,
                      token,
                      attemptId,
                      AttemptOutcome.RETRYABLE_FAILURE,
                      503,
                      1,
                      "HTTP_5XX",
                      Instant.now().plusSeconds(60)))
              .isTrue();
          assertThat(deliveries.find(project, id).orElseThrow().status())
              .isEqualTo(DeliveryStatus.CANCELLED);
        };
      }
      case EXPIRE_HORIZON,
          EXPIRE_HORIZONS_BATCH,
          RETARGET_NON_TERMINAL_DELIVERIES,
          RECONCILE_STALE_DESTINATIONS_BATCH,
          CANCEL_QUEUED_DELIVERIES_FOR_ENDPOINT,
          CANCEL_QUEUED_DELIVERIES_OF_DELETED_ENDPOINTS_BATCH ->
          throw new IllegalStateException("handled above");
    };
  }

  private Instant databaseNow() {
    return jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
  }

  /** An HTTPS destination of exactly {@code bytes} UTF-8 bytes. */
  private static String urlOfBytes(int bytes) {
    String prefix = "https://8.8.8.8/";
    return prefix + "a".repeat(bytes - prefix.length());
  }

  private Map<String, Object> row(UUID id) {
    return jdbc.queryForMap("SELECT * FROM deliveries WHERE project_id=? AND id=?", project, id);
  }
}
