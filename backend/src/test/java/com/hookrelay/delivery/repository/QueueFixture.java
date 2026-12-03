package com.hookrelay.delivery.repository;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Seeds the delivery queue for the queue-statistics tests (remediation step R6.1): endpoints in a
 * chosen state and deliveries in any status, each with its own event and cycle 0, satisfying every
 * delivery and cycle constraint. Times are relative to the database clock; the cycle starts a day
 * before and ends a day after the given time, so any offset is valid.
 */
public final class QueueFixture {

  private static final String INSERT_DELIVERIES =
      """
      WITH ev AS (
        INSERT INTO events(id,project_id,event_type,payload,request_fingerprint)
        SELECT gen_random_uuid(), ?, 'queue.sampled', '{}', repeat('a', 64)
        FROM generate_series(1, ?)
        RETURNING id, project_id
      ), s AS (
        SELECT ?::varchar AS status, clock_timestamp() + ?::interval AS at
      ), d AS (
        INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
          attempt_count,next_attempt_at,lease_owner,lease_token,lease_expires_at,cycle_number,
          cycle_attempt_count,cycle_started_at,cycle_deadline,policy_version,max_attempts,
          terminal_at,last_error_code)
        SELECT gen_random_uuid(), ev.project_id, ev.id, ?, 'https://8.8.8.8/queue', s.status,
          CASE WHEN s.status IN ('PENDING','RETRY_SCHEDULED') THEN 0 ELSE 1 END,
          CASE WHEN s.status IN ('PENDING','RETRY_SCHEDULED') THEN s.at END,
          CASE WHEN s.status = 'IN_PROGRESS' THEN 'queue-fixture' END,
          CASE WHEN s.status = 'IN_PROGRESS' THEN gen_random_uuid() END,
          CASE WHEN s.status = 'IN_PROGRESS' THEN clock_timestamp() + interval '1 minute' END,
          0,
          CASE WHEN s.status IN ('PENDING','RETRY_SCHEDULED') THEN 0 ELSE 1 END,
          LEAST(s.at, clock_timestamp()) - interval '1 day',
          GREATEST(s.at, clock_timestamp()) + interval '1 day', 'v1', 8,
          CASE WHEN s.status IN ('DELIVERED','DEAD_LETTERED','CANCELLED') THEN s.at END,
          CASE WHEN s.status = 'DEAD_LETTERED' THEN 'HTTP_4XX' END
        FROM ev CROSS JOIN s
        RETURNING project_id, id, status, cycle_started_at, cycle_deadline, policy_version,
          max_attempts, terminal_at
      )
      INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
        policy_version,max_attempts,terminal_status,terminal_at)
      SELECT project_id, id, 0, cycle_started_at, cycle_deadline, policy_version, max_attempts,
        CASE WHEN terminal_at IS NOT NULL THEN status END, terminal_at
      FROM d
      """;

  private QueueFixture() {}

  /**
   * Inserts an endpoint of {@code project}.
   *
   * @param enabled whether the endpoint is enabled
   * @param deleted whether the endpoint is soft-deleted (an hour ago)
   * @return the endpoint id
   */
  public static UUID endpoint(JdbcTemplate jdbc, UUID project, boolean enabled, boolean deleted) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
          signing_secret_key_version,enabled,deleted_at)
        VALUES (?,?,?,'synthetic-ciphertext',decode(repeat('00', 12), 'hex'),'v1',?,
          CASE WHEN ? THEN clock_timestamp() - interval '1 hour' END)
        """,
        id,
        project,
        "https://8.8.8.8/queue-" + id,
        enabled,
        deleted);
    return id;
  }

  /**
   * Inserts {@code count} deliveries of {@code endpoint} in {@code status}, each with its own
   * event.
   *
   * @param offset a PostgreSQL interval relative to now: the next attempt time of a queued delivery
   *     ({@code -10 minutes} is due) or the terminal time of a terminal one; ignored otherwise
   */
  public static void deliveries(
      JdbcTemplate jdbc, UUID project, UUID endpoint, String status, int count, String offset) {
    jdbc.update(INSERT_DELIVERIES, project, count, status, offset, endpoint);
  }
}
