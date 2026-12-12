package com.hookrelay.resilience;

import com.hookrelay.event.api.CreateEventRequest;
import com.hookrelay.event.application.EventIngestionService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Seeding and probing shared by the failure-injection tests of {@code com.hookrelay.resilience}
 * (remediation step R9.1). Every scenario seeds its own organization and project with random IDs
 * and asserts on that project's rows. That alone does not isolate the tests of a class (one
 * context, one database): the outbox publisher claims due rows of every project, so a row a test
 * leaves unpublished would be published by the next test's poll and change its counts and its
 * queue. {@link #reset()} therefore deletes every unpublished outbox row and purges queue and DLQ;
 * the classes call it before and after each test, so the order JUnit runs them in does not matter.
 */
final class ResilienceFixtures {

  static final String EXCHANGE = "hookrelay.events";
  static final String ROUTING_KEY = "events.ingested";
  static final String QUEUE = "hookrelay.events.ingested.v1";
  static final String DLQ = "hookrelay.events.ingested.dlq";
  static final String EVENT_TYPE = "resilience.checked";

  private final JdbcTemplate jdbc;
  private final EventIngestionService ingestion;
  private final ObjectMapper mapper;
  private final RabbitTemplate rabbit;
  private final RabbitAdmin admin;

  ResilienceFixtures(
      JdbcTemplate jdbc,
      EventIngestionService ingestion,
      ObjectMapper mapper,
      RabbitTemplate rabbit) {
    this.jdbc = jdbc;
    this.ingestion = ingestion;
    this.mapper = mapper;
    this.rabbit = rabbit;
    this.admin = new RabbitAdmin(rabbit);
  }

  /**
   * Deletes every unpublished ({@code PENDING} or {@code IN_FLIGHT}) outbox row of the context's
   * database and empties queue and DLQ. No table references {@code outbox_messages}, and a
   * published row is never claimed again, so the remaining rows cannot reach a later test's poll.
   *
   * <p>The purge relies on the topology the context declares: the admin here is created outside
   * Spring and declares nothing itself, but opening its connection runs the Spring-managed {@code
   * RabbitAdmin}'s connection listener, which declares the context's exchanges and queues first.
   */
  void reset() {
    jdbc.update("DELETE FROM outbox_messages WHERE status <> 'PUBLISHED'");
    admin.purgeQueue(QUEUE);
    admin.purgeQueue(DLQ);
  }

  /** A new organization with one project; returns the project ID. */
  UUID project(String label) {
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations (id, name) VALUES (?, ?)", organization, label);
    jdbc.update(
        "INSERT INTO projects (id, organization_id, name, environment)"
            + " VALUES (?, ?, ?, 'development')",
        project,
        organization,
        label + "-" + project);
    return project;
  }

  /**
   * An enabled endpoint of {@code project} subscribed to {@link #EVENT_TYPE}, inserted directly:
   * its destination is never called, because these contexts run no dispatcher.
   */
  UUID subscribedEndpoint(UUID project) {
    UUID endpoint = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO endpoints (id, project_id, url, signing_secret_ciphertext,
            signing_secret_nonce, signing_secret_key_version, enabled)
        VALUES (?, ?, ?, 'synthetic', ?, 'v1', true)
        """,
        endpoint,
        project,
        "https://8.8.8.8/" + endpoint,
        new byte[12]);
    jdbc.update(
        "INSERT INTO endpoint_subscriptions (id, endpoint_id, event_type) VALUES (?, ?, ?)",
        UUID.randomUUID(),
        endpoint,
        EVENT_TYPE);
    return endpoint;
  }

  /** Ingests one event through the production ingestion service (event and outbox row). */
  UUID event(UUID project) {
    return ingestion
        .accept(
            project,
            new CreateEventRequest(EVENT_TYPE, mapper.readTree("{\"synthetic\":true}")),
            null)
        .eventId();
  }

  /** The outbox row IDs of {@code project}, oldest first. */
  List<UUID> outboxIds(UUID project) {
    return jdbc.queryForList(
        "SELECT id FROM outbox_messages WHERE project_id = ? ORDER BY created_at, id",
        UUID.class,
        project);
  }

  /**
   * Rows of {@code table} (a table with a {@code project_id} column) that belong to the project.
   */
  long rows(String table, UUID project) {
    // The table name is one of this package's literals, never external input.
    return jdbc.queryForObject(
        "SELECT count(*) FROM " + table + " WHERE project_id = ?", Long.class, project);
  }

  /** Outbox rows of the project in {@code status}. */
  long outboxRows(UUID project, String status) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM outbox_messages WHERE project_id = ? AND status = ?",
        Long.class,
        project,
        status);
  }

  /** Ready (not unacknowledged) messages of {@code queue}. */
  int ready(String queue) {
    QueueInformation information = admin.getQueueInfo(queue);
    return information == null ? 0 : Math.toIntExact(information.getMessageCount());
  }

  /** Consumers of {@code queue}. */
  int consumers(String queue) {
    QueueInformation information = admin.getQueueInfo(queue);
    return information == null ? 0 : information.getConsumerCount();
  }

  /**
   * The {@code message-id} of every ready message of {@code queue}, in queue order, without
   * consuming them: each message is fetched unacknowledged on one channel and all of them are
   * returned to the queue ({@code basic.nack} with requeue) before the channel is released. Call it
   * only while no consumer listens to the queue.
   */
  List<String> browse(String queue) {
    return rabbit.execute(channel -> {
      List<String> ids = new ArrayList<>();
      long lastTag = -1;
      for (var message = channel.basicGet(queue, false);
          message != null;
          message = channel.basicGet(queue, false)) {
        ids.add(message.getProps().getMessageId());
        lastTag = message.getEnvelope().getDeliveryTag();
      }
      if (lastTag >= 0) {
        channel.basicNack(lastTag, true, true);
      }
      return ids;
    });
  }

  /** The count of {@code hookrelay.fanout.messages} with {@code outcome}, 0 when absent. */
  static double fanoutOutcome(MeterRegistry registry, String outcome) {
    Counter counter = registry.find("hookrelay.fanout.messages").tag("outcome", outcome).counter();
    return counter == null ? 0 : counter.count();
  }
}
