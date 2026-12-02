package com.hookrelay.delivery.application;

import com.hookrelay.common.FanoutBodyCodec;
import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.delivery.repository.FanoutStore;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Materialises the deliveries of one event notification in one transaction (ADR-013): matches the
 * outbox row, locks the event, freezes the body and creates one delivery per subscribed endpoint.
 * After a fan-out commits, its recipient count is recorded in {@code hookrelay.fanout.recipients}
 * (ADR-022); a duplicate or rejected notification records nothing.
 */
@Service
public class EventFanoutService {
  public enum Result {
    CREATED,
    DUPLICATE
  }

  /**
   * The youngest age at which retention rule R1 can have deleted an event's outbox row: the
   * smallest {@code hookrelay.retention.outbox-published-age} startup accepts ({@code
   * RetentionProperties.MIN_OUTBOX_PUBLISHED_AGE_HOURS}). The minimum rather than the configured
   * value, because it holds for every valid configuration and keeps this package free of a
   * dependency on {@code retention}, which already depends on {@code delivery}; {@code
   * EventFanoutServiceTest} pins the two together.
   */
  static final Duration MIN_PURGEABLE_OUTBOX_AGE = Duration.ofHours(1);

  private final JdbcTemplate jdbc;
  private final ObjectMapper mapper;
  private final FanoutStore fanouts;
  private final FanoutProperties properties;
  private final DeliveryPolicyProvider policies;
  private final TransactionTemplate transactions;
  private final DistributionSummary recipients;

  public EventFanoutService(
      JdbcTemplate jdbc,
      ObjectMapper mapper,
      FanoutStore fanouts,
      PlatformTransactionManager manager,
      FanoutProperties properties,
      DeliveryPolicyProvider policies,
      MeterRegistry meterRegistry) {
    this.jdbc = jdbc;
    this.mapper = mapper;
    this.fanouts = fanouts;
    this.properties = properties;
    this.policies = policies;
    recipients =
        DistributionSummary.builder(HookRelayMeters.FANOUT_RECIPIENTS)
            .description("Recipients of each committed fan-out")
            .register(meterRegistry);
    transactions = new TransactionTemplate(manager);
    // The method must return only after its own commit, even if called with an ambient transaction.
    transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transactions.setTimeout(10);
  }

  public Result process(EventNotification notification) {
    Outcome outcome = fanOut(notification);
    if (outcome.result() == Result.CREATED) {
      recipients.record(outcome.recipients());
    }
    return outcome.result();
  }

  private Outcome fanOut(EventNotification notification) {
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
        if (isCompletedFanoutOfPurgedOutboxRow(notification))
          return new Outcome(Result.DUPLICATE, 0);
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
        return new Outcome(Result.DUPLICATE, 0);
      if (properties.acceptEventsFrom() == null
          || event.createdAt().isBefore(properties.acceptEventsFrom()))
        throw new RejectedNotification(RejectedNotification.Reason.HISTORICAL_EVENT);
      // The same codec ingestion used to refuse bodies over the cap (remediation step R5.5)
      byte[] body =
          FanoutBodyCodec.encode(
              mapper, notification.eventId(), event.type(), event.createdAt(), event.payload());
      int recipientCount =
          fanouts
              .createSubscribed(
                  notification.projectId(),
                  notification.eventId(),
                  event.type(),
                  body,
                  policies.current())
              .recipientCount();
      return new Outcome(Result.CREATED, recipientCount);
    });
  }

  /**
   * A late redelivery after retention rule R1 purged the PUBLISHED outbox row of a fanned-out
   * event. It is acknowledged as a duplicate, writing nothing, only when all three hold:
   *
   * <ul>
   *   <li>no outbox row with the notification's ID exists in any project: an ID that exists
   *       anywhere (naming another event, or under another project) is an identity mismatch, not a
   *       purge. The probe is a primary-key lookup without a project predicate; it reveals nothing
   *       to the sender, because every outcome but the purge case is a reject;
   *   <li>the named event, in the notification's project, has a committed fan-out;
   *   <li>the event is older than {@link #MIN_PURGEABLE_OUTBOX_AGE}: R1 deletes only rows published
   *       longer than {@code hookrelay.retention.outbox-published-age} ago, which startup validates
   *       to be at least that long, and a row is published after its event was created, so a
   *       younger event's outbox row cannot have been purged.
   * </ul>
   *
   * Anything else (a fabricated or corrupted ID, an ID for a brand-new event) stays {@code
   * UNKNOWN_IDENTITY}. Times are compared on the database clock.
   */
  private boolean isCompletedFanoutOfPurgedOutboxRow(EventNotification notification) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            """
            SELECT NOT EXISTS (SELECT 1 FROM outbox_messages o WHERE o.id = ?)
              AND EXISTS (
                  SELECT 1 FROM event_fanouts f
                  JOIN events e ON e.project_id = f.project_id AND e.id = f.event_id
                  WHERE f.project_id = ? AND f.event_id = ?
                    AND e.created_at < statement_timestamp() - (? * interval '1 second'))
            """,
            Boolean.class,
            notification.outboxId(),
            notification.projectId(),
            notification.eventId(),
            MIN_PURGEABLE_OUTBOX_AGE.toSeconds()));
  }

  private record StoredEvent(String type, String payload, Instant createdAt) {}

  /** What one committed fan-out transaction did. */
  private record Outcome(Result result, int recipients) {}
}
