package com.hookrelay.endpoint.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.hookrelay.delivery.application.EventFanoutService;
import com.hookrelay.delivery.application.EventFanoutService.Result;
import com.hookrelay.delivery.application.FanoutProperties;
import com.hookrelay.delivery.messaging.EventNotificationParser;
import com.hookrelay.delivery.messaging.FanoutConsumer;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.domain.WebhookEndpoint;
import com.hookrelay.endpoint.repository.WebhookEndpointRepository;
import com.hookrelay.event.api.CreateEventRequest;
import com.hookrelay.event.application.EventIngestionService;
import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Endpoint mutations against concurrent fan-out on real PostgreSQL and RabbitMQ (staging game day
 * 2, defect R9.2-GD2-ISOLATION; ADR-019 amendment of 2026-12-15). Every endpoint mutation locks the
 * endpoint's row {@code FOR NO KEY UPDATE}: it still excludes other mutations, replay and
 * reconciliation, but no longer the {@code FOR KEY SHARE} that the foreign-key check of a fan-out
 * insert takes, so a long URL change (game day 2's phase-c mode switch retargeted about 9,000
 * deliveries in its transaction) no longer stalls the endpoint's fan-out, nor the two fan-out
 * consumers every tenant shares.
 *
 * <p>Endpoint creation locks the project's row {@code FOR NO KEY UPDATE} for its count check
 * (second ADR-019 amendment of 2026-12-15, a follow-up of R9.2-GD2-ISOLATION): creations of a
 * project still serialize, so the endpoint limit holds, but the project's ingestion and fan-out no
 * longer wait for a creation.
 *
 * <p>Each mutation runs through the real service inside a transaction on its own thread that stays
 * open, with every lock the mutation took, until the test releases it.
 */
class EndpointMutationFanoutConcurrencyIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final Logger LOG =
      LoggerFactory.getLogger(EndpointMutationFanoutConcurrencyIntegrationTest.class);
  private static final String QUEUE = "hookrelay.events.ingested.v1";
  private static final String DLQ = "hookrelay.events.ingested.dlq";
  private static final String EVENT_TYPE = "isolation.created";
  private static final String LOCK_NOT_AVAILABLE = "55P03";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    // The tests start their own fan-out consumer; the context's stays off.
    registry.add("hookrelay.fanout.enabled", () -> "false");
    registry.add("hookrelay.fanout.accept-events-from", () -> "2000-01-01T00:00:00Z");
  }

  @Autowired private JdbcTemplate jdbc;
  @Autowired private DataSource dataSource;
  @Autowired private TransactionTemplate transactions;
  @Autowired private ObjectMapper mapper;
  @Autowired private EndpointService endpointService;
  @Autowired private EndpointSubscriptionService subscriptionService;
  @Autowired private WebhookEndpointRepository endpointRepository;
  @Autowired private EventIngestionService ingestion;
  @Autowired private EventNotificationParser parser;
  @Autowired private EventFanoutService fanoutService;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private FanoutProperties fanoutProperties;
  @Autowired private DeliveryStore deliveryStore;
  @Autowired private ConnectionFactory connections;
  @Autowired private RabbitTemplate rabbitTemplate;

  private RabbitAdmin admin;
  private FanoutConsumer consumer;
  private SimpleMeterRegistry metrics;
  private UUID project;
  private UUID otherProject;

  @BeforeEach
  void seedTenantsAndBroker() {
    admin = new RabbitAdmin(connections);
    admin.initialize();
    admin.purgeQueue(QUEUE);
    admin.purgeQueue(DLQ);
    metrics = new SimpleMeterRegistry();
    UUID organization = UUID.randomUUID();
    project = UUID.randomUUID();
    otherProject = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?,'isolation')", organization);
    for (UUID id : List.of(project, otherProject)) {
      jdbc.update(
          "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
          id,
          organization,
          "isolation-" + id);
    }
  }

  @AfterEach
  void removeTenantsAndBrokerMessages() {
    try {
      if (consumer != null) {
        consumer.stop();
        consumer.destroy();
      }
    } finally {
      admin.purgeQueue(QUEUE);
      admin.purgeQueue(DLQ);
      metrics.close();
      jdbc.execute("TRUNCATE organizations CASCADE");
    }
  }

  // ==================== LOCK MODE TESTS ====================

  /** Every endpoint mutation that locks the {@code endpoints} row. */
  enum RowLockingMutation {
    URL_CHANGE,
    DESCRIPTION_CHANGE,
    DISABLE,
    ENABLE,
    SECRET_ROTATION,
    SUBSCRIBE,
    UNSUBSCRIBE,
    DELETE
  }

  @ParameterizedTest
  @EnumSource(RowLockingMutation.class)
  void givenEndpointMutationHoldingItsLocks_whenOtherSessionsLockTheRow_thenOnlyKeyShareIsGranted(
      RowLockingMutation mutation) throws Exception {
    // Given: an endpoint in the state the mutation needs
    UUID endpoint = subscribedEndpoint(project, "https://8.8.4.40/lock-mode");
    if (mutation == RowLockingMutation.ENABLE) {
      endpointService.disableEndpoint(endpoint, project);
    }

    // When: the mutation has run and its transaction is still open
    try (HeldTransaction held = new HeldTransaction(() -> mutate(mutation, endpoint))) {
      // Then: a foreign-key check (FOR KEY SHARE) is granted at once; replay's FOR SHARE and
      // another mutation's FOR NO KEY UPDATE are not, so endpoint mutations stay serialized
      assertThat(lockable(endpoint, "FOR KEY SHARE")).as("FOR KEY SHARE").isTrue();
      assertThat(lockable(endpoint, "FOR SHARE")).as("FOR SHARE").isFalse();
      assertThat(lockable(endpoint, "FOR NO KEY UPDATE")).as("FOR NO KEY UPDATE").isFalse();
      held.commit();
    }
  }

  // ==================== FAN-OUT DURING A MUTATION TESTS ====================

  @ParameterizedTest
  @EnumSource(
      value = RowLockingMutation.class,
      names = {
        "URL_CHANGE",
        "DESCRIPTION_CHANGE",
        "DISABLE",
        "SECRET_ROTATION",
        "SUBSCRIBE",
        "UNSUBSCRIBE"
      })
  void
      givenEndpointMutationHoldingItsLocks_whenEventOfThatEndpointFansOut_thenCommitsWithoutLockTimeout(
          RowLockingMutation mutation) throws Exception {
    // Given: a subscribed endpoint with traffic (a queued delivery, so its dispatch control row
    // exists), and a new event for it
    UUID endpoint = subscribedEndpoint(project, "https://8.8.4.41/fanout-during-mutation");
    withTraffic(project);
    UUID event = event(project);

    try (HeldTransaction held = new HeldTransaction(() -> mutate(mutation, endpoint))) {
      // When: the event fans out with production's 2 s lock_timeout while the mutation is open
      long started = System.nanoTime();
      Result result = fanOut(project, event);
      Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

      // Then: it committed without waiting for the mutation (before: CannotAcquireLockException
      // after 2 s, and the notification was requeued)
      assertThat(result).isEqualTo(Result.CREATED);
      assertThat(deliveries(project, event, endpoint)).isEqualTo(1);
      LOG.info("R9.2-GD2-ISOLATION fan-out during {} took {} ms", mutation, elapsed.toMillis());
      held.commit();
    }
  }

  @Test
  void givenUrlChangeHoldingItsLocks_whenEventFansOutMeanwhile_thenReconciliationRetargetsIt()
      throws Exception {
    // Given: a subscribed endpoint with traffic and a new event for it
    String oldUrl = "https://8.8.4.42/old";
    String newUrl = "https://8.8.4.42/new";
    UUID endpoint = subscribedEndpoint(project, oldUrl);
    withTraffic(project);
    UUID event = event(project);

    // When: the event fans out while a URL change is open, then the change commits
    try (HeldTransaction held =
        new HeldTransaction(
            () -> endpointService.updateEndpoint(endpoint, project, newUrl, null, null))) {
      assertThat(fanOut(project, event)).isEqualTo(Result.CREATED);
      held.commit();
    }

    // Then: the racing delivery read the committed (old) URL, as before; reconciliation gives it
    // the new one (ADR-019 decision 5)
    assertThat(destination(project, event)).isEqualTo(oldUrl);
    assertThat(deliveryStore.reconcileStaleDestinations(500)).isEqualTo(1);
    assertThat(destination(project, event)).isEqualTo(newUrl);
  }

  @Test
  void givenDeletionHoldingItsLocks_whenEventFansOutMeanwhile_thenSweepCancelsTheDelivery()
      throws Exception {
    // Given: a subscribed endpoint with traffic and a new event for it
    UUID endpoint = subscribedEndpoint(project, "https://8.8.4.43/deleted");
    withTraffic(project);
    UUID event = event(project);

    // When: the event fans out while the deletion is open, then the deletion commits
    try (HeldTransaction held =
        new HeldTransaction(() -> endpointService.deleteEndpoint(endpoint, project))) {
      assertThat(fanOut(project, event)).isEqualTo(Result.CREATED);
      held.commit();
    }

    // Then: the delivery of the racing fan-out is cancelled by the deleted-endpoint sweep
    // (ADR-019 decision 11), as one whose recipient snapshot predated the deletion always was
    assertThat(deliveryStore.cancelQueuedDeliveriesOfDeletedEndpoints(500)).isEqualTo(1);
    assertThat(
            jdbc.queryForMap(
                "SELECT status, last_error_code FROM deliveries WHERE project_id=? AND event_id=?",
                project,
                event))
        .containsEntry("status", "CANCELLED")
        .containsEntry("last_error_code", "ENDPOINT_DELETED");
  }

  // ==================== SHARED CONSUMER TESTS ====================

  /**
   * The game-day mechanism: the fan-out consumers are shared by every tenant, so while tenant A's
   * URL change held A's endpoint row {@code FOR UPDATE}, each A notification held a consumer for
   * the 2 s lock timeout and was requeued, and tenant B's notifications queued behind them.
   */
  @Test
  void
      givenOneTenantsUrlChangeHoldingItsLocks_whenBothTenantsNotified_thenAllFanOutWithoutContention()
          throws Exception {
    // Given: tenant A's endpoint with four new events and tenant B's with twenty, both with
    // traffic before; the shared consumers
    UUID endpointA = subscribedEndpoint(project, "https://8.8.4.44/tenant-a");
    UUID endpointB = subscribedEndpoint(otherProject, "https://8.8.4.45/tenant-b");
    withTraffic(project);
    withTraffic(otherProject);
    List<UUID> eventsA = events(project, 4);
    List<UUID> eventsB = events(otherProject, 20);
    consumer =
        new FanoutConsumer(
            connections, parser, fanoutService, fanoutStore, fanoutProperties, metrics, QUEUE);
    consumer.start();
    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() ->
            assertThat(admin.getQueueInfo(QUEUE).getConsumerCount())
                .isEqualTo(fanoutProperties.concurrency()));

    try (HeldTransaction held =
        new HeldTransaction(() ->
            endpointService.updateEndpoint(
                endpointA, project, "https://8.8.4.44/tenant-a-moved", null, null))) {
      // When: A's notifications are queued ahead of B's
      long started = System.nanoTime();
      eventsA.forEach(event -> send(notification(project, event)));
      eventsB.forEach(event -> send(notification(otherProject, event)));

      // Then: every event of both tenants fans out while A's URL change is still open, and no
      // notification waited for a lock
      await()
          .atMost(Duration.ofSeconds(20))
          .untilAsserted(() -> assertThat(outcome("created")).isEqualTo(24.0));
      Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
      assertThat(outcome("contention_requeued")).isZero();
      assertThat(endpointDeliveries(project, endpointA)).isEqualTo(1 + 4);
      assertThat(endpointDeliveries(otherProject, endpointB)).isEqualTo(1 + 20);
      LOG.info(
          "R9.2-GD2-ISOLATION 24 notifications of two tenants fanned out in {} ms",
          elapsed.toMillis());
      held.commit();
    }
  }

  // ==================== SERIALIZATION GUARD TESTS ====================

  @Test
  void givenUrlChangeHoldingTheEndpointRow_whenDescriptionChanged_thenItWaitsAndBothChangesKept()
      throws Exception {
    // Given: an endpoint
    UUID endpoint = subscribedEndpoint(project, "https://8.8.4.46/serialized");
    String newUrl = "https://8.8.4.46/serialized-new";
    ExecutorService second = Executors.newSingleThreadExecutor();
    Future<WebhookEndpoint> rename = null;
    try {
      try (HeldTransaction held =
          new HeldTransaction(
              () -> endpointService.updateEndpoint(endpoint, project, newUrl, null, null))) {
        // When: a description change starts while the URL change is open
        rename =
            second.submit(
                () -> endpointService.updateEndpoint(endpoint, project, null, "renamed", null));
        Poll.until(
            Duration.ofSeconds(5),
            "the description change waits for the endpoint row",
            () -> waitingOn("%FROM endpoints%FOR NO KEY UPDATE%"));
        assertThat(rename).isNotDone();
        held.commit();
      }

      // Then: it ran after the URL change committed and kept it: no lost update
      assertThat(rename.get(5, TimeUnit.SECONDS).url()).isEqualTo(newUrl);
    } finally {
      BoundedShutdown.stopOrFail(second, Duration.ofSeconds(5), rename);
    }
    WebhookEndpoint stored = endpointService.getEndpoint(endpoint, project);
    assertThat(stored.url()).isEqualTo(newUrl);
    assertThat(stored.description()).isEqualTo("renamed");
  }

  @Test
  void givenOtherTenantsProject_whenEndpointRowLocked_thenNothingFoundAndOwnersRowNotLocked()
      throws Exception {
    // Given: tenant A's endpoint
    UUID endpoint = subscribedEndpoint(project, "https://8.8.4.47/tenant-scoped");

    // When: the mutation lock is requested with tenant B's project
    try (HeldTransaction held =
        new HeldTransaction(() ->
            assertThat(endpointRepository.findForUpdateAndProject(endpoint, otherProject))
                .isEmpty())) {
      // Then: nothing was found, and no lock of A's row was taken
      assertThat(lockable(endpoint, "FOR NO KEY UPDATE")).isTrue();
      held.commit();
    }
  }

  // ==================== ENDPOINT CREATION TESTS ====================

  /**
   * Endpoint creation locks the project's row for its count check (second ADR-019 amendment of
   * 2026-12-15). The lock excludes another creation of the project, so the endpoint limit holds,
   * but no longer the {@code FOR KEY SHARE} that the foreign-key checks of the project's ingestion
   * and fan-out take.
   */
  @Test
  void
      givenEndpointCreationHoldingItsLocks_whenOtherSessionsLockTheProjectRow_thenOnlyKeyShareIsGranted()
          throws Exception {
    // When: an endpoint creation has run and its transaction is still open
    try (HeldTransaction held =
        new HeldTransaction(
            () -> endpointService.createEndpoint(project, "https://8.8.4.49/created", null))) {
      // Then: a foreign-key check (FOR KEY SHARE) is granted at once; FOR SHARE and another
      // creation's FOR NO KEY UPDATE are not, so creations of the project stay serialized
      assertThat(projectLockable("FOR KEY SHARE")).as("FOR KEY SHARE").isTrue();
      assertThat(projectLockable("FOR SHARE")).as("FOR SHARE").isFalse();
      assertThat(projectLockable("FOR NO KEY UPDATE")).as("FOR NO KEY UPDATE").isFalse();
      held.commit();
    }
  }

  @Test
  void
      givenEndpointCreationHoldingItsLocks_whenEventOfTheProjectIngested_thenAcceptedWithoutWaiting()
          throws Exception {
    // Given: the project has an endpoint
    subscribedEndpoint(project, "https://8.8.4.50/existing");
    ExecutorService ingestionThread = Executors.newSingleThreadExecutor();
    Future<UUID> accepted = null;
    try {
      // When: an event of the project is ingested while another endpoint's creation is open
      try (HeldTransaction held =
          new HeldTransaction(
              () -> endpointService.createEndpoint(project, "https://8.8.4.50/created", null))) {
        accepted = ingestionThread.submit(() -> event(project));

        // Then: the event and its outbox row commit without waiting for the creation (before:
        // the events insert's foreign-key check waited for the project row until the creation
        // ended)
        UUID event = accepted.get(5, TimeUnit.SECONDS);
        assertThat(storedEvents(project, event)).isEqualTo(1);
        held.commit();
      }
    } finally {
      BoundedShutdown.stopOrFail(ingestionThread, Duration.ofSeconds(10), accepted);
    }
    assertThat(endpointRepository.countByProject(project)).isEqualTo(2);
  }

  @Test
  void
      givenEndpointCreationHoldingItsLocks_whenEventOfTheProjectFansOut_thenCommitsWithoutLockTimeout()
          throws Exception {
    // Given: a subscribed endpoint with traffic, and a new event for it
    UUID endpoint = subscribedEndpoint(project, "https://8.8.4.51/existing");
    withTraffic(project);
    UUID event = event(project);

    // When: the event fans out with production's 2 s lock_timeout while another endpoint's
    // creation is open
    try (HeldTransaction held =
        new HeldTransaction(
            () -> endpointService.createEndpoint(project, "https://8.8.4.51/created", null))) {
      long started = System.nanoTime();
      Result result = fanOut(project, event);
      Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

      // Then: it committed without waiting for the creation (before: CannotAcquireLockException
      // after 2 s, and the notification was requeued)
      assertThat(result).isEqualTo(Result.CREATED);
      assertThat(deliveries(project, event, endpoint)).isEqualTo(1);
      LOG.info(
          "R9.2-GD2-ISOLATION fan-out during an endpoint creation took {} ms", elapsed.toMillis());
      held.commit();
    }
  }

  /**
   * The race the project row lock exists for: two creations of a project with 999 endpoints. The
   * second waits for the first's project row lock and then counts the first's endpoint, so the
   * project ends at the limit, never above it.
   */
  @Test
  void
      givenProjectOneBelowLimitAndCreationHoldingItsLocks_whenSecondCreationStarts_thenItWaitsAndIsRefused()
          throws Exception {
    // Given: 999 endpoints
    jdbc.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,enabled)
        SELECT gen_random_uuid(),?,'https://8.8.8.8/capacity/' || n,'',false
        FROM generate_series(1,999) n
        """,
        project);
    ExecutorService second = Executors.newSingleThreadExecutor();
    Future<?> secondCreation = null;
    try {
      try (HeldTransaction held =
          new HeldTransaction(
              () -> endpointService.createEndpoint(project, "https://8.8.4.52/first", null))) {
        // When: a second creation starts while the first, the 1,000th endpoint, is open
        secondCreation =
            second.submit(
                () -> endpointService.createEndpoint(project, "https://8.8.4.52/second", null));
        Poll.until(
            Duration.ofSeconds(5),
            "the second creation waits for the project row",
            () -> waitingOn("%FROM projects%"));
        assertThat(secondCreation).isNotDone();
        held.commit();
      }

      // Then: after the first committed, the second counted 1,000 endpoints and was refused
      Future<?> refused = secondCreation;
      assertThatThrownBy(() -> refused.get(5, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(EndpointCapacityException.class);
    } finally {
      BoundedShutdown.stopOrFail(second, Duration.ofSeconds(5), secondCreation);
    }
    assertThat(endpointRepository.countByProject(project))
        .isEqualTo(EndpointService.MAX_ENDPOINTS_PER_PROJECT);
  }

  /**
   * The long case of that amendment: a creation whose insert waits on the active-URL unique index
   * behind a URL change to the same URL holds the project row lock for as long as that URL change
   * runs (game day 2's mode switch retargeted about 9,000 deliveries in its transaction).
   */
  @Test
  void
      givenCreationWaitingBehindUrlChangeToItsUrl_whenProjectEventIngestedAndFannedOut_thenBothCommit()
          throws Exception {
    // Given: a subscribed endpoint with traffic, whose URL change to a new URL is open, and a
    // creation of an endpoint with that URL waiting for the change on the unique index
    String newUrl = "https://8.8.4.53/contended";
    UUID endpoint = subscribedEndpoint(project, "https://8.8.4.53/old");
    withTraffic(project);
    ExecutorService creationThread = Executors.newSingleThreadExecutor();
    ExecutorService ingestionThread = Executors.newSingleThreadExecutor();
    Future<?> creation = null;
    Future<UUID> accepted = null;
    try {
      try (HeldTransaction held =
          new HeldTransaction(
              () -> endpointService.updateEndpoint(endpoint, project, newUrl, null, null))) {
        creation =
            creationThread.submit(() -> endpointService.createEndpoint(project, newUrl, null));
        Poll.until(
            Duration.ofSeconds(5),
            "the creation waits on the active-URL unique index",
            () -> waitingOn("%INSERT INTO endpoints%"));

        // When: an event of the project is ingested and fans out meanwhile
        accepted = ingestionThread.submit(() -> event(project));
        UUID event = accepted.get(5, TimeUnit.SECONDS);
        Result result = fanOut(project, event);

        // Then: both committed while the creation still waits (before: the ingestion waited for
        // the creation's project row lock, and so for the URL change)
        assertThat(result).isEqualTo(Result.CREATED);
        assertThat(deliveries(project, event, endpoint)).isEqualTo(1);
        assertThat(creation).isNotDone();
        held.commit();
      }

      // Then: once the URL change committed, the creation was refused as a duplicate URL
      Future<?> duplicate = creation;
      assertThatThrownBy(() -> duplicate.get(5, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(EndpointAlreadyExistsException.class);
    } finally {
      BoundedShutdown.stopOrFail(ingestionThread, Duration.ofSeconds(10), accepted);
      BoundedShutdown.stopOrFail(creationThread, Duration.ofSeconds(10), creation);
    }
    assertThat(endpointRepository.countByProject(project)).isEqualTo(1);
  }

  // ==================== HELPERS ====================

  private void mutate(RowLockingMutation mutation, UUID endpoint) {
    switch (mutation) {
      case URL_CHANGE ->
          endpointService.updateEndpoint(
              endpoint, project, "https://8.8.4.48/" + endpoint + "/moved", null, null);
      case DESCRIPTION_CHANGE ->
          endpointService.updateEndpoint(endpoint, project, null, "renamed", null);
      case DISABLE -> endpointService.disableEndpoint(endpoint, project);
      case ENABLE -> endpointService.enableEndpoint(endpoint, project);
      case SECRET_ROTATION -> endpointService.rotateSigningSecret(endpoint, project);
      case SUBSCRIBE ->
          subscriptionService.createOrUpdateSubscription(project, endpoint, "isolation.other");
      case UNSUBSCRIBE -> subscriptionService.deleteSubscription(project, endpoint, EVENT_TYPE);
      case DELETE -> endpointService.deleteEndpoint(endpoint, project);
    }
  }

  /**
   * Fans one event of {@code owner} out to its endpoint, as earlier traffic did: the endpoint then
   * has its dispatch control row (fan-out creates it), as every endpoint with queued deliveries
   * has. A mutation of an endpoint that never had traffic creates that row itself, uncommitted, and
   * a concurrent first fan-out waits for that insert (ADR-019 amendment of 2026-12-15, "Limits").
   */
  private void withTraffic(UUID owner) {
    assertThat(fanOut(owner, event(owner))).isEqualTo(Result.CREATED);
  }

  /** An endpoint of {@code owner} created through the service, subscribed to the test's type. */
  private UUID subscribedEndpoint(UUID owner, String url) {
    UUID endpoint = endpointService.createEndpoint(owner, url, "isolation").endpoint().id();
    subscriptionService.createOrUpdateSubscription(owner, endpoint, EVENT_TYPE);
    return endpoint;
  }

  private UUID event(UUID owner) {
    return ingestion
        .accept(owner, new CreateEventRequest(EVENT_TYPE, mapper.readTree("{\"n\":1}")), null)
        .eventId();
  }

  private List<UUID> events(UUID owner, int count) {
    List<UUID> events = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      events.add(event(owner));
    }
    return events;
  }

  /** The broker message the outbox publisher would send for the event. */
  private Message notification(UUID owner, UUID event) {
    return jdbc.queryForObject(
        "SELECT id, payload::text FROM outbox_messages WHERE project_id=? AND aggregate_id=?",
        (rs, row) -> {
          MessageProperties properties = new MessageProperties();
          properties.setContentType("application/json");
          properties.setMessageId(rs.getString("id"));
          return new Message(rs.getString("payload").getBytes(StandardCharsets.UTF_8), properties);
        },
        owner,
        event);
  }

  /** Fans the event out as the consumer does: its own transaction, lock_timeout 2 s. */
  private Result fanOut(UUID owner, UUID event) {
    return fanoutService.process(parser.parse(notification(owner, event)));
  }

  private void send(Message message) {
    rabbitTemplate.send("hookrelay.events", "events.ingested", message);
  }

  private double outcome(String outcome) {
    Counter counter = metrics.find("hookrelay.fanout.messages").tag("outcome", outcome).counter();
    return counter == null ? 0 : counter.count();
  }

  private int deliveries(UUID owner, UUID event, UUID endpoint) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM deliveries WHERE project_id=? AND event_id=? AND endpoint_id=?",
        Integer.class,
        owner,
        event,
        endpoint);
  }

  private int endpointDeliveries(UUID owner, UUID endpoint) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM deliveries WHERE project_id=? AND endpoint_id=?",
        Integer.class,
        owner,
        endpoint);
  }

  private String destination(UUID owner, UUID event) {
    return jdbc.queryForObject(
        "SELECT destination_url FROM deliveries WHERE project_id=? AND event_id=?",
        String.class,
        owner,
        event);
  }

  /** Whether a separate session can lock the endpoint's row in {@code mode} at once. */
  private boolean lockable(UUID endpoint, String mode) {
    return lockableAtOnce(
        "SELECT 1 FROM endpoints WHERE project_id=? AND id=? " + mode + " NOWAIT",
        project,
        endpoint);
  }

  /**
   * Whether a separate session gets the row lock of {@code sql} (a {@code NOWAIT} lock of one row)
   * at once; the probe's own auto-committed statement ends its lock.
   */
  private boolean lockableAtOnce(String sql, Object... parameters) {
    try (Connection probe = dataSource.getConnection();
        PreparedStatement lock = probe.prepareStatement(sql)) {
      probe.setAutoCommit(true);
      for (int index = 0; index < parameters.length; index++) {
        lock.setObject(index + 1, parameters[index]);
      }
      try (ResultSet locked = lock.executeQuery()) {
        assertThat(locked.next()).as("the row exists").isTrue();
      }
      return true;
    } catch (SQLException failure) {
      if (LOCK_NOT_AVAILABLE.equals(failure.getSQLState())) {
        return false;
      }
      throw new IllegalStateException("Lock probe failed", failure);
    }
  }

  /** Whether a separate session can lock the test project's row in {@code mode} at once. */
  private boolean projectLockable(String mode) {
    return lockableAtOnce("SELECT 1 FROM projects WHERE id=? " + mode + " NOWAIT", project);
  }

  private int storedEvents(UUID owner, UUID event) {
    return jdbc.queryForObject(
        """
        SELECT count(*) FROM events e JOIN outbox_messages o
          ON o.project_id = e.project_id AND o.aggregate_id = e.id
        WHERE e.project_id=? AND e.id=?
        """,
        Integer.class,
        owner,
        event);
  }

  /** True when exactly one other backend of this database waits for a lock in a matching query. */
  private boolean waitingOn(String queryPattern) {
    return jdbc.queryForObject(
            """
            SELECT count(*) FROM pg_stat_activity
            WHERE datname = current_database() AND pid <> pg_backend_pid()
              AND wait_event_type = 'Lock' AND query LIKE ?
            """,
            Integer.class,
            queryPattern)
        == 1;
  }

  /**
   * A transaction on a thread of its own that runs {@code work} and then stays open, holding every
   * lock {@code work} took, until {@link #commit()} or {@link #close()}. Services called by {@code
   * work} join it (their propagation is REQUIRED). A failure of {@code work} is thrown by the
   * constructor.
   */
  private final class HeldTransaction implements AutoCloseable {

    private static final Duration MAX_HOLD = Duration.ofSeconds(60);

    private final ExecutorService thread =
        Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory());
    private final CountDownLatch ran = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final Future<?> transaction;

    HeldTransaction(Runnable work) throws Exception {
      transaction =
          thread.submit(() ->
              transactions.executeWithoutResult(status -> {
                work.run();
                ran.countDown();
                awaitRelease();
              }));
      long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
      while (!ran.await(50, TimeUnit.MILLISECONDS)) {
        if (transaction.isDone()) {
          // The work failed: stop the thread, then report the failure
          close();
          transaction.get();
          throw new IllegalStateException("The held transaction ended before its work ran");
        }
        if (System.nanoTime() > deadline) {
          close();
          throw new IllegalStateException("The held transaction's work did not finish in 10 s");
        }
      }
    }

    /** Lets the transaction commit and waits for it. */
    void commit() throws Exception {
      release.countDown();
      transaction.get(10, TimeUnit.SECONDS);
    }

    @Override
    public void close() {
      release.countDown();
      BoundedShutdown.stopOrFail(thread, Duration.ofSeconds(10), transaction);
    }

    private void awaitRelease() {
      try {
        if (!release.await(MAX_HOLD.toSeconds(), TimeUnit.SECONDS)) {
          throw new IllegalStateException("The held transaction was not released in time");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted while holding the transaction", interrupted);
      }
    }
  }
}
