package com.hookrelay.event.application;

import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Reads one accepted event of the authenticated project (ADR-023): the only read that returns event
 * data. The statement binds the project first, so another project's event is not found rather than
 * read and refused.
 *
 * <p>{@code data} is PostgreSQL's rendering of the stored {@code jsonb} payload ({@code
 * payload::text}) read back with the application's mapper, exactly as {@code FanoutBodyCodec}
 * builds the {@code data} member of the delivered webhook body.
 */
@Service
public class EventQueryService {

  private static final String FIND_EVENT =
      """
      SELECT id, project_id, event_type, payload::text AS payload, idempotency_key, created_at
      FROM events WHERE project_id = ? AND id = ?
      """;

  private final JdbcTemplate jdbc;
  private final ObjectMapper mapper;

  public EventQueryService(JdbcTemplate jdbc, ObjectMapper mapper) {
    this.jdbc = jdbc;
    this.mapper = mapper;
  }

  /**
   * @throws EventNotFoundException when the project has no event with this id
   */
  public StoredEvent find(UUID projectId, UUID eventId) {
    return jdbc
        .query(
            FIND_EVENT,
            (rs, row) ->
                new StoredEvent(
                    rs.getObject("id", UUID.class),
                    rs.getObject("project_id", UUID.class),
                    rs.getString("event_type"),
                    rs.getString("idempotency_key"),
                    mapper.readTree(rs.getString("payload")),
                    rs.getTimestamp("created_at").toInstant()),
            projectId,
            eventId)
        .stream()
        .findFirst()
        .orElseThrow(EventNotFoundException::new);
  }

  /**
   * An accepted event as stored.
   *
   * @param idempotencyKey the key the client sent, or {@code null}
   * @param data the stored event data, a JSON object
   */
  public record StoredEvent(
      UUID id,
      UUID projectId,
      String eventType,
      String idempotencyKey,
      JsonNode data,
      Instant createdAt) {

    /** Never renders the event data, which may hold customer payload. */
    @Override
    public String toString() {
      return "StoredEvent[id=" + id + "]";
    }
  }
}
