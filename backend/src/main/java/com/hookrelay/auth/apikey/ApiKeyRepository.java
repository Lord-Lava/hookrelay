package com.hookrelay.auth.apikey;

import com.hookrelay.auth.apikey.ApiKey.ApiKeyUser;
import com.hookrelay.common.pagination.KeysetCursor.TimeIdPosition;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The {@code api_keys} table for the console ({@code docs/AUTH_PLAN.md} step A.5). Every statement
 * binds the authorized project; no read selects {@code key_hash}. The authentication's own lookup
 * stays in {@code ApiKeyAuthService}.
 */
public class ApiKeyRepository {

  /** H.3: the project row of the authorized organization, after the organization's row lock. */
  private static final String LOCK_PROJECT =
      "SELECT 1 FROM projects WHERE id = ? AND organization_id = ? FOR NO KEY UPDATE";

  private static final String COUNT_ACTIVE =
      "SELECT count(*) FROM api_keys WHERE project_id = ? AND revoked_at IS NULL";

  /** H.3: a taken prefix is no row (the caller draws a new key), never an exception. */
  private static final String INSERT =
      """
      INSERT INTO api_keys (id, project_id, name, key_prefix, key_hash, created_by_user_id)
      VALUES (?, ?, ?, ?, ?, ?)
      ON CONFLICT (key_prefix) DO NOTHING
      RETURNING id
      """;

  private static final String SELECT =
      """
      SELECT k.id, k.name, k.key_prefix, k.created_at, k.last_used_at, k.revoked_at,
             k.created_by_user_id,
             CASE WHEN cu.status = 'ACTIVE' THEN cu.email END AS created_by_email,
             k.revoked_by_user_id,
             CASE WHEN ru.status = 'ACTIVE' THEN ru.email END AS revoked_by_email
      FROM api_keys k
      LEFT JOIN users cu ON cu.id = k.created_by_user_id
      LEFT JOIN users ru ON ru.id = k.revoked_by_user_id
      WHERE k.project_id = ?
      """;

  private static final String BY_ID = " AND k.id = ?";
  private static final String ACTIVE_ONLY = " AND k.revoked_at IS NULL";
  private static final String AFTER_POSITION = " AND (k.created_at, k.id) < (?, ?)";

  /** Newest first; the active list walks idx_api_keys_project_active (V31). */
  private static final String ORDER = " ORDER BY k.created_at DESC, k.id DESC LIMIT ?";

  /** H.4: only an active key of the project changes; the revoker is recorded with it. */
  private static final String REVOKE =
      """
      UPDATE api_keys SET revoked_at = now(), revoked_by_user_id = ?
      WHERE id = ? AND project_id = ? AND revoked_at IS NULL
      """;

  private static final String EXISTS = "SELECT 1 FROM api_keys WHERE id = ? AND project_id = ?";

  /**
   * Organization deactivation (step A.7, H.3): every active key of the organization's projects at
   * once, bounded by projects x the active-key limit plus operator keys.
   */
  private static final String REVOKE_ALL_OF_ORGANIZATION =
      """
      UPDATE api_keys k SET revoked_at = now(), revoked_by_user_id = ?
      FROM projects p
      WHERE k.project_id = p.id AND p.organization_id = ? AND k.revoked_at IS NULL
      """;

  private final JdbcTemplate jdbc;

  public ApiKeyRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Locks the project's row {@code FOR NO KEY UPDATE} (foreign-key checks of ingestion keep
   * working; Section 5.6 "Row-lock mode").
   *
   * @return whether the project of the organization was locked
   */
  public boolean lockProject(UUID organizationId, UUID projectId) {
    return !jdbc.queryForList(LOCK_PROJECT, Integer.class, projectId, organizationId).isEmpty();
  }

  /** The project's unrevoked keys, counted for the limit. */
  public int countActive(UUID projectId) {
    Integer count = jdbc.queryForObject(COUNT_ACTIVE, Integer.class, projectId);
    return count == null ? 0 : count;
  }

  /**
   * Inserts an active key created by {@code createdBy}.
   *
   * @return its ID, or empty when another key has the prefix
   */
  public Optional<UUID> insert(
      UUID id, UUID projectId, String name, String keyPrefix, String keyHash, UUID createdBy) {
    return jdbc
        .queryForList(INSERT, UUID.class, id, projectId, name, keyPrefix, keyHash, createdBy)
        .stream()
        .findFirst();
  }

  /** The key's metadata, unless it is not a key of the project. */
  public Optional<ApiKey> find(UUID projectId, UUID id) {
    return jdbc.query(SELECT + BY_ID, (rs, row) -> apiKey(rs), projectId, id).stream().findFirst();
  }

  /**
   * At most {@code limit} keys of the project, newest first by {@code (created_at, id)}, after
   * {@code before} when it is set; revoked keys only when {@code includeRevoked}.
   */
  public List<ApiKey> page(
      UUID projectId, boolean includeRevoked, TimeIdPosition before, int limit) {
    StringBuilder sql = new StringBuilder(SELECT);
    List<Object> arguments = new ArrayList<>();
    arguments.add(projectId);
    if (!includeRevoked) {
      sql.append(ACTIVE_ONLY);
    }
    if (before != null) {
      sql.append(AFTER_POSITION);
      arguments.add(Timestamp.from(before.createdAt()));
      arguments.add(before.id());
    }
    sql.append(ORDER);
    arguments.add(limit);
    return jdbc.query(sql.toString(), (rs, row) -> apiKey(rs), arguments.toArray());
  }

  /**
   * Revokes the project's active key {@code id}, recording {@code revokedBy}.
   *
   * @return whether a key was revoked (false: unknown, another project's, or revoked already)
   */
  public boolean revoke(UUID projectId, UUID id, UUID revokedBy) {
    return jdbc.update(REVOKE, revokedBy, id, projectId) == 1;
  }

  /**
   * Revokes every active key of the organization's projects, recording {@code revokedBy} (step A.7,
   * H.3); the caller holds the organization's row lock. The per-request {@code revoked_at IS NULL}
   * predicate of {@code ApiKeyAuthService} refuses each key from the next request on.
   *
   * @return how many keys were revoked
   */
  public int revokeAllOfOrganization(UUID organizationId, UUID revokedBy) {
    return jdbc.update(REVOKE_ALL_OF_ORGANIZATION, revokedBy, organizationId);
  }

  /** Whether {@code id} is a key of the project, active or revoked. */
  public boolean exists(UUID projectId, UUID id) {
    return !jdbc.queryForList(EXISTS, Integer.class, id, projectId).isEmpty();
  }

  private static ApiKey apiKey(ResultSet rs) throws SQLException {
    return new ApiKey(
        rs.getObject("id", UUID.class),
        rs.getString("name"),
        rs.getString("key_prefix"),
        instant(rs, "created_at"),
        user(rs, "created_by_user_id", "created_by_email"),
        instant(rs, "last_used_at"),
        instant(rs, "revoked_at"),
        user(rs, "revoked_by_user_id", "revoked_by_email"));
  }

  private static ApiKeyUser user(ResultSet rs, String idColumn, String emailColumn)
      throws SQLException {
    UUID userId = rs.getObject(idColumn, UUID.class);
    return userId == null ? null : new ApiKeyUser(userId, rs.getString(emailColumn));
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
    return value == null ? null : value.toInstant();
  }
}
