package com.hookrelay.retention;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Seeds rows that satisfy every V1 to V21 constraint for the retention tests: events with their
 * outbox row, fan-out, deliveries, cycle 0 and one attempt each, replay audits, endpoints,
 * subscriptions and endpoint audits. Ages are relative to the database clock; all data is
 * synthetic.
 */
final class RetentionFixtures {

  /** The state of an event's outbox row. */
  enum Outbox {
    NONE,
    PENDING,
    IN_FLIGHT,
    PUBLISHED
  }

  /** What a seeded event consists of. */
  record SeededEvent(UUID project, UUID event, UUID outbox, List<UUID> deliveries) {}

  private static final String FINGERPRINT = "a".repeat(64);
  private static final byte[] NONCE = new byte[12];

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;

  RetentionFixtures(JdbcTemplate jdbc, TransactionTemplate tx) {
    this.jdbc = jdbc;
    this.tx = tx;
  }

  /** The database clock minus {@code age}. */
  Timestamp ago(Duration age) {
    return Timestamp.from(
        jdbc.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant().minus(age));
  }

  UUID project(UUID organization) {
    UUID project = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "retention-" + project);
    return project;
  }

  UUID apiKey(UUID project) {
    UUID key = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'retention',?,?)",
        key,
        project,
        "rt" + key.toString().replace("-", "").substring(0, 12),
        "b".repeat(64));
    return key;
  }

  /** An enabled endpoint, or a soft-deleted one when {@code deletedAgo} is not null. */
  UUID endpoint(UUID project, String ciphertext, Duration deletedAgo) {
    UUID endpoint = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
          signing_secret_key_version,enabled,deleted_at)
        VALUES (?,?,?,?,?,'v1',?,?)
        """,
        endpoint,
        project,
        "https://8.8.8.8/retention-" + endpoint,
        ciphertext,
        NONCE,
        deletedAgo == null,
        deletedAgo == null ? null : ago(deletedAgo));
    jdbc.update(
        "INSERT INTO endpoint_dispatch_controls(project_id,endpoint_id) VALUES (?,?)",
        project,
        endpoint);
    return endpoint;
  }

  /** A subscription, soft-deleted {@code deletedAgo} ago when that is not null. */
  UUID subscription(UUID endpoint, String eventType, Duration deletedAgo) {
    UUID subscription = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO endpoint_subscriptions(id,endpoint_id,event_type,deleted_at) VALUES (?,?,?,?)",
        subscription,
        endpoint,
        eventType,
        deletedAgo == null ? null : ago(deletedAgo));
    return subscription;
  }

  UUID endpointAudit(UUID project, UUID endpoint, Duration age) {
    UUID audit = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO endpoint_audit_events(id,project_id,endpoint_id,action,created_at)
        VALUES (?,?,?,'SECRET_ROTATED',?)
        """,
        audit,
        project,
        endpoint,
        ago(age));
    return audit;
  }

  /**
   * An event accepted {@code age} ago with an outbox row in {@code outbox} state (published one
   * second after acceptance), a fan-out row when {@code fanout}, and one delivery per entry of
   * {@code deliveryStatuses}, each with cycle 0 and one attempt: the first to {@code endpoint},
   * each further one to a new live endpoint of the project.
   */
  SeededEvent event(
      UUID project,
      UUID endpoint,
      Duration age,
      Outbox outbox,
      boolean fanout,
      List<String> deliveryStatuses) {
    UUID event = UUID.randomUUID();
    Instant created = ago(age).toInstant();
    jdbc.update(
        """
        INSERT INTO events(id,project_id,event_type,payload,request_fingerprint,created_at)
        VALUES (?,?,'retention.created','{"synthetic":true}',?,?)
        """,
        event,
        project,
        FINGERPRINT,
        Timestamp.from(created));
    UUID outboxId = outbox == Outbox.NONE ? null : outboxRow(project, event, created, outbox);
    if (fanout) {
      jdbc.update(
          """
          INSERT INTO event_fanouts(project_id,event_id,snapshot_at,recipient_count,body_version,body)
          VALUES (?,?,?,?,'v1',?)
          """,
          project,
          event,
          Timestamp.from(created.plusSeconds(2)),
          deliveryStatuses.size(),
          "{\"synthetic\":true}".getBytes());
    }
    List<UUID> deliveries = new ArrayList<>();
    for (String status : deliveryStatuses) {
      // A delivery is unique per (event, endpoint): the first goes to endpoint, the others to
      // endpoints of their own.
      UUID recipient =
          deliveries.isEmpty() ? endpoint : endpoint(project, "recipient-ciphertext", null);
      deliveries.add(delivery(project, event, recipient, created, status));
    }
    return new SeededEvent(project, event, outboxId, deliveries);
  }

  /**
   * A replay of {@code delivery} {@code age} ago: cycle 1 (terminal) and its audit row, as {@code
   * DeliveryStore.replay} writes them.
   */
  UUID replayAudit(UUID project, UUID delivery, UUID apiKey, Duration age) {
    Instant at = ago(age).toInstant();
    jdbc.update(
        """
        INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
          policy_version,max_attempts,terminal_status,terminal_at,replay_key,replay_fingerprint,
          actor_api_key_id,reason)
        VALUES (?,?,1,?,?,'v2',8,'DELIVERED',?,?,?,?,'manual-replay')
        """,
        project,
        delivery,
        Timestamp.from(at),
        Timestamp.from(at.plus(Duration.ofHours(1))),
        Timestamp.from(at.plusSeconds(5)),
        "replay-" + delivery,
        "c".repeat(64),
        apiKey);
    UUID audit = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO delivery_replay_audit_events(id,project_id,delivery_id,previous_cycle_number,
          new_cycle_number,actor_api_key_id,replay_fingerprint,action,created_at)
        VALUES (?,?,?,0,1,?,?,'REPLAYED',?)
        """,
        audit,
        project,
        delivery,
        apiKey,
        "c".repeat(64),
        Timestamp.from(at));
    return audit;
  }

  int count(String table) {
    // The table name is a constant of the calling test, never external input.
    return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
  }

  boolean exists(String table, String column, UUID id) {
    // The table and column are constants of the calling test, never external input.
    return jdbc.queryForObject(
        "SELECT EXISTS (SELECT 1 FROM " + table + " WHERE " + column + " = ?)", Boolean.class, id);
  }

  private UUID outboxRow(UUID project, UUID event, Instant created, Outbox state) {
    UUID outbox = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO outbox_messages(id,project_id,aggregate_id,message_type,payload,status,
          available_at,locked_by,locked_until,created_at,published_at)
        VALUES (?,?,?,'EVENT_INGESTED',?::jsonb,?,?,?,?,?,?)
        """,
        outbox,
        project,
        event,
        "{\"schemaVersion\":2,\"eventId\":\"%s\",\"projectId\":\"%s\",\"outboxId\":\"%s\"}"
            .formatted(event, project, outbox),
        state.name(),
        Timestamp.from(created),
        state == Outbox.IN_FLIGHT ? "retention-test-owner" : null,
        state == Outbox.IN_FLIGHT ? Timestamp.from(Instant.now().plusSeconds(30)) : null,
        Timestamp.from(created),
        state == Outbox.PUBLISHED ? Timestamp.from(created.plusSeconds(1)) : null);
    return outbox;
  }

  /** A delivery with cycle 0 and one attempt; terminal statuses close both. */
  private UUID delivery(UUID project, UUID event, UUID endpoint, Instant created, String status) {
    UUID delivery = UUID.randomUUID();
    boolean terminal = List.of("DELIVERED", "DEAD_LETTERED", "CANCELLED").contains(status);
    boolean queued = List.of("PENDING", "RETRY_SCHEDULED").contains(status);
    boolean inProgress = status.equals("IN_PROGRESS");
    Instant started = created.plusSeconds(2);
    Instant deadline = Instant.now().plus(Duration.ofHours(2));
    Instant terminalAt = created.plusSeconds(3);
    tx.executeWithoutResult(transaction -> {
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,
            cycle_deadline,policy_version,max_attempts,terminal_at,lease_owner,lease_token,
            lease_expires_at,created_at,updated_at)
          VALUES (?,?,?,?,'https://8.8.8.8/retention',?,1,?,0,1,?,?,'v2',8,?,?,?,?,?,?)
          """,
          delivery,
          project,
          event,
          endpoint,
          status,
          queued ? Timestamp.from(Instant.now().plusSeconds(60)) : null,
          Timestamp.from(started),
          Timestamp.from(terminal ? created.plus(Duration.ofDays(1)) : deadline),
          terminal ? Timestamp.from(terminalAt) : null,
          inProgress ? "retention-test-worker" : null,
          inProgress ? UUID.randomUUID() : null,
          inProgress ? Timestamp.from(Instant.now().plusSeconds(60)) : null,
          Timestamp.from(created),
          Timestamp.from(created));
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts,terminal_status,terminal_at)
          VALUES (?,?,0,?,?,'v2',8,?,?)
          """,
          project,
          delivery,
          Timestamp.from(started),
          Timestamp.from(terminal ? created.plus(Duration.ofDays(1)) : deadline),
          terminal ? status : null,
          terminal ? Timestamp.from(terminalAt) : null);
      jdbc.update(
          """
          INSERT INTO delivery_attempts(id,delivery_id,project_id,cycle_number,attempt_number,
            lease_token,started_at,completed_at,outcome,http_status,duration_ms,attempted_at)
          VALUES (?,?,?,0,1,?,?,?,'RETRYABLE_FAILURE',503,5,?)
          """,
          UUID.randomUUID(),
          delivery,
          project,
          UUID.randomUUID(),
          Timestamp.from(started),
          Timestamp.from(started.plusMillis(5)),
          Timestamp.from(started));
    });
    return delivery;
  }
}
