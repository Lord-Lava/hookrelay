package com.hookrelay.organization.repository;

import com.hookrelay.common.pagination.KeysetCursor.TimeIdPosition;
import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditActor;
import com.hookrelay.organization.domain.AuditEvent;
import com.hookrelay.organization.domain.AuditTargetType;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * The append-only {@code organization_audit_events} table (step A.3 of {@code docs/AUTH_PLAN.md},
 * ADR-031). Rows are only inserted here; the table's trigger refuses UPDATE and DELETE except in
 * the retention purge's transaction. Every read binds {@code organization_id} first; a project
 * filter narrows the organization's rows and can never reach another organization's. The composite
 * foreign key {@code (organization_id, project_id)} refuses a project of another organization.
 */
public class OrganizationAuditRepository {

  private static final TypeReference<Map<String, Object>> DETAILS = new TypeReference<>() {};

  private static final String INSERT =
      """
      INSERT INTO organization_audit_events (id, organization_id, project_id, actor_type,
          actor_user_id, action, target_type, target_id, details, request_id)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?)
      """;

  /**
   * Newest first by (created_at, id) (idx_org_audit_org_created); the actor's stored email while
   * the actor is active, never a deleting or deleted user's (step A.7).
   */
  private static final String SELECT =
      """
      SELECT a.id, a.project_id, a.actor_type, a.actor_user_id,
             CASE WHEN u.status = 'ACTIVE' THEN u.email END AS actor_email, a.action,
             a.target_type, a.target_id, a.details::text AS details, a.request_id, a.created_at
      FROM organization_audit_events a
      LEFT JOIN users u ON u.id = a.actor_user_id
      WHERE a.organization_id = ?
      """;

  private static final String PROJECT_FILTER = " AND a.project_id = ?";
  private static final String AFTER_POSITION = " AND (a.created_at, a.id) < (?, ?)";
  private static final String ORDER = " ORDER BY a.created_at DESC, a.id DESC LIMIT ?";

  private final JdbcTemplate jdbc;
  private final ObjectMapper mapper;

  public OrganizationAuditRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
    this.jdbc = jdbc;
    this.mapper = mapper;
  }

  /**
   * Inserts one audit row in the caller's transaction.
   *
   * @param detailsJson the allowlisted details as a JSON object text
   */
  public void insert(
      UUID id,
      UUID organizationId,
      UUID projectId,
      AuditActor actor,
      AuditAction action,
      AuditTargetType targetType,
      UUID targetId,
      String detailsJson,
      String requestId) {
    jdbc.update(
        INSERT,
        statement -> {
          statement.setObject(1, id);
          statement.setObject(2, organizationId);
          setUuid(statement, 3, projectId);
          statement.setString(4, actor.type().name());
          setUuid(statement, 5, actor.userId());
          statement.setString(6, action.name());
          statement.setString(7, targetType.name());
          setUuid(statement, 8, targetId);
          statement.setString(9, detailsJson);
          if (requestId == null) {
            statement.setNull(10, Types.VARCHAR);
          } else {
            statement.setString(10, requestId);
          }
        });
  }

  /**
   * At most {@code fetch} rows of the organization, newest first, before {@code before} (the
   * position of the previous page's last row) or from the newest when it is null, narrowed to one
   * project when {@code projectId} is not null.
   */
  public List<AuditEvent> page(
      UUID organizationId, UUID projectId, TimeIdPosition before, int fetch) {
    String sql =
        SELECT
            + (projectId == null ? "" : PROJECT_FILTER)
            + (before == null ? "" : AFTER_POSITION)
            + ORDER;
    return jdbc.query(
        sql,
        statement -> {
          int index = 1;
          statement.setObject(index++, organizationId);
          if (projectId != null) {
            statement.setObject(index++, projectId);
          }
          if (before != null) {
            statement.setObject(
                index++,
                OffsetDateTime.ofInstant(before.createdAt(), ZoneOffset.UTC),
                Types.TIMESTAMP_WITH_TIMEZONE);
            statement.setObject(index++, before.id());
          }
          statement.setInt(index, fetch);
        },
        (rs, row) -> event(rs));
  }

  private AuditEvent event(ResultSet rs) throws SQLException {
    return new AuditEvent(
        rs.getObject("id", UUID.class),
        rs.getObject("project_id", UUID.class),
        rs.getString("actor_type"),
        rs.getObject("actor_user_id", UUID.class),
        rs.getString("actor_email"),
        rs.getString("action"),
        rs.getString("target_type"),
        rs.getObject("target_id", UUID.class),
        mapper.readValue(rs.getString("details"), DETAILS),
        rs.getString("request_id"),
        OrganizationRepository.instant(rs, "created_at"));
  }

  private static void setUuid(PreparedStatement statement, int index, UUID value)
      throws SQLException {
    if (value == null) {
      statement.setNull(index, Types.OTHER);
    } else {
      statement.setObject(index, value);
    }
  }
}
