package com.hookrelay.delivery.repository;

import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryAttempt;
import com.hookrelay.delivery.domain.DeliveryCycle;
import com.hookrelay.delivery.domain.DeliveryStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * Row mappers for {@code deliveries}, {@code delivery_attempts} and {@code delivery_cycles}, moved
 * out of {@link DeliveryStore} unchanged (remediation step R7.1) so that it and the read-only
 * {@link DeliveryQueryRepository} read a row the same way.
 *
 * <p>The mappers read every column the domain records carry, lease columns included; what an API
 * response may show is decided by its DTO, never here.
 */
final class DeliveryRowMappers {

  private DeliveryRowMappers() {}

  static Delivery delivery(ResultSet rs) throws SQLException {
    return Delivery.builder()
        .id(rs.getObject("id", UUID.class))
        .projectId(rs.getObject("project_id", UUID.class))
        .eventId(rs.getObject("event_id", UUID.class))
        .endpointId(rs.getObject("endpoint_id", UUID.class))
        .destinationUrl(rs.getString("destination_url"))
        .status(DeliveryStatus.valueOf(rs.getString("status")))
        .attemptCount(rs.getInt("attempt_count"))
        .cycleNumber(rs.getInt("cycle_number"))
        .cycleAttemptCount(rs.getInt("cycle_attempt_count"))
        .nextAttemptAt(instant(rs, "next_attempt_at"))
        .leaseOwner(rs.getString("lease_owner"))
        .leaseToken(rs.getObject("lease_token", UUID.class))
        .leaseExpiresAt(instant(rs, "lease_expires_at"))
        .cycleStartedAt(instant(rs, "cycle_started_at"))
        .cycleDeadline(instant(rs, "cycle_deadline"))
        .policyVersion(rs.getString("policy_version"))
        .maxAttempts(rs.getInt("max_attempts"))
        .terminalAt(instant(rs, "terminal_at"))
        .lastErrorCode(rs.getString("last_error_code"))
        .createdAt(instant(rs, "created_at"))
        .updatedAt(instant(rs, "updated_at"))
        .build();
  }

  static DeliveryAttempt attempt(ResultSet rs) throws SQLException {
    return DeliveryAttempt.builder()
        .id(rs.getObject("id", UUID.class))
        .projectId(rs.getObject("project_id", UUID.class))
        .deliveryId(rs.getObject("delivery_id", UUID.class))
        .attemptNumber(rs.getInt("attempt_number"))
        .cycleNumber(rs.getInt("cycle_number"))
        .leaseToken(rs.getObject("lease_token", UUID.class))
        .startedAt(instant(rs, "started_at"))
        .completedAt(instant(rs, "completed_at"))
        .outcome(AttemptOutcome.valueOf(rs.getString("outcome")))
        .httpStatus(rs.getObject("http_status", Integer.class))
        .durationMs(rs.getObject("duration_ms", Long.class))
        .errorCode(rs.getString("error_code"))
        .build();
  }

  /**
   * A {@code delivery_cycles} row. The replay columns ({@code replay_key}, {@code
   * replay_fingerprint}, {@code actor_api_key_id}, {@code reason}) are not read.
   */
  static DeliveryCycle cycle(ResultSet rs) throws SQLException {
    String terminalStatus = rs.getString("terminal_status");
    return DeliveryCycle.builder()
        .deliveryId(rs.getObject("delivery_id", UUID.class))
        .number(rs.getInt("cycle_number"))
        .startedAt(instant(rs, "started_at"))
        .deadline(instant(rs, "deadline"))
        .policyVersion(rs.getString("policy_version"))
        .maxAttempts(rs.getInt("max_attempts"))
        .terminalStatus(terminalStatus == null ? null : DeliveryStatus.valueOf(terminalStatus))
        .terminalAt(instant(rs, "terminal_at"))
        .build();
  }

  static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }
}
