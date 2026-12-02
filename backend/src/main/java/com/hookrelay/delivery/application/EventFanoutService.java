package com.hookrelay.delivery.application;

import com.hookrelay.common.FanoutBodyCodec;
import com.hookrelay.delivery.repository.FanoutStore;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Service
public class EventFanoutService {
  public enum Result {
    CREATED,
    DUPLICATE
  }

  private final JdbcTemplate jdbc;
  private final ObjectMapper mapper;
  private final FanoutStore fanouts;
  private final FanoutProperties properties;
  private final DeliveryPolicyProvider policies;
  private final TransactionTemplate transactions;

  public EventFanoutService(
      JdbcTemplate jdbc,
      ObjectMapper mapper,
      FanoutStore fanouts,
      PlatformTransactionManager manager,
      FanoutProperties properties,
      DeliveryPolicyProvider policies) {
    this.jdbc = jdbc;
    this.mapper = mapper;
    this.fanouts = fanouts;
    this.properties = properties;
    this.policies = policies;
    transactions = new TransactionTemplate(manager);
    // The method must return only after its own commit, even if called with an ambient transaction.
    transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transactions.setTimeout(10);
  }

  public Result process(EventNotification notification) {
    return transactions.execute(tx -> {
      jdbc.execute("SET LOCAL lock_timeout = '2s'");
      jdbc.execute("SET LOCAL statement_timeout = '10s'");
      Integer matched =
          jdbc.queryForObject(
              """
              SELECT count(*) FROM outbox_messages WHERE project_id=? AND id=?
                AND aggregate_id=? AND message_type='EVENT_INGESTED'
              """,
              Integer.class,
              notification.projectId(),
              notification.outboxId(),
              notification.eventId());
      if (matched != 1) {
        if (isCompletedFanoutOfPurgedOutboxRow(notification)) return Result.DUPLICATE;
        throw new RejectedNotification(RejectedNotification.Reason.UNKNOWN_IDENTITY);
      }
      var events =
          jdbc.query(
              """
              SELECT event_type,payload::text,created_at FROM events WHERE project_id=? AND id=? FOR UPDATE
              """,
              (rs, row) ->
                  new StoredEvent(
                      rs.getString("event_type"),
                      rs.getString("payload"),
                      rs.getTimestamp("created_at").toInstant()),
              notification.projectId(),
              notification.eventId());
      if (events.isEmpty())
        throw new RejectedNotification(RejectedNotification.Reason.UNKNOWN_IDENTITY);
      var event = events.getFirst();
      // A version 2 (thin) envelope carries identity only; the matched outbox row above is the
      // authoritative check, and type and time come from the database below in every case.
      if (notification.carriesMetadata()
          && (!event.type().equals(notification.eventType())
              || !event.createdAt().equals(notification.createdAt())))
        throw new RejectedNotification(RejectedNotification.Reason.METADATA_MISMATCH);
      if (fanouts.find(notification.projectId(), notification.eventId()).isPresent())
        return Result.DUPLICATE;
      if (properties.acceptEventsFrom() == null
          || event.createdAt().isBefore(properties.acceptEventsFrom()))
        throw new RejectedNotification(RejectedNotification.Reason.HISTORICAL_EVENT);
      // The same codec ingestion used to refuse bodies over the cap (remediation step R5.5)
      byte[] body =
          FanoutBodyCodec.encode(
              mapper, notification.eventId(), event.type(), event.createdAt(), event.payload());
      fanouts.createSubscribed(
          notification.projectId(), notification.eventId(), event.type(), body, policies.current());
      return Result.CREATED;
    });
  }

  /**
   * A late redelivery after retention rule R1 purged the PUBLISHED outbox row of a fanned-out
   * event: the project has no outbox row with the notification's ID any more, and the event it
   * names has a committed fan-out. That is completed work, so it is acknowledged as a duplicate
   * instead of being rejected as {@code UNKNOWN_IDENTITY}; nothing is written. Both probes are
   * scoped to the notification's project (primary-key probes), so a notification naming another
   * tenant's IDs still finds neither and is rejected. An outbox row with this ID that names a
   * different event is a mismatch, not a purge, and stays {@code UNKNOWN_IDENTITY}.
   */
  private boolean isCompletedFanoutOfPurgedOutboxRow(EventNotification notification) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            """
            SELECT NOT EXISTS (SELECT 1 FROM outbox_messages WHERE project_id=? AND id=?)
              AND EXISTS (SELECT 1 FROM event_fanouts WHERE project_id=? AND event_id=?)
            """,
            Boolean.class,
            notification.projectId(),
            notification.outboxId(),
            notification.projectId(),
            notification.eventId()));
  }

  private record StoredEvent(String type, String payload, Instant createdAt) {}
}
