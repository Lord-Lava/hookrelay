package com.hookrelay.organization.repository;

import com.hookrelay.console.Role;
import com.hookrelay.organization.domain.MemberOrganization;
import com.hookrelay.organization.domain.Organization;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The {@code organizations} table and the per-user lock of organization creation (step A.3 of
 * {@code docs/AUTH_PLAN.md}). Every statement about an organization binds its ID; the two
 * statements keyed by a user ({@link #lockActiveUser}, {@link #activeOrganizationsOf}) bind the
 * caller's own user ID, the root of every authorization. Every statement that serves a console
 * request excludes deactivated organizations ({@code deactivated_at IS NULL}), so a deactivated
 * organization answers exactly like an unknown one.
 *
 * <p>Row locks are {@code FOR NO KEY UPDATE}, never {@code FOR UPDATE}: {@code organizations} and
 * {@code users} rows are referenced by foreign keys on the ingestion and console paths, whose
 * checks take {@code FOR KEY SHARE}, which conflicts only with {@code FOR UPDATE} (Section 5.6
 * "Row-lock mode"). The locking methods require the caller's transaction.
 */
public class OrganizationRepository {

  private static final String COLUMNS = "o.id, o.name, o.created_at";

  /** Lock order step 1 (organization creation): the acting user's row, while it is active. */
  private static final String LOCK_ACTIVE_USER =
      "SELECT id FROM users WHERE id = ? AND status = 'ACTIVE' FOR NO KEY UPDATE";

  /** Lock order step 3: the first lock on tenant data of every console mutation (Section 5.6). */
  private static final String LOCK_ACTIVE =
      "SELECT 1 FROM organizations WHERE id = ? AND deactivated_at IS NULL FOR NO KEY UPDATE";

  private static final String LOCK_ACTIVE_OF_PROJECT =
      """
      SELECT o.id
      FROM projects p
      JOIN organizations o ON o.id = p.organization_id AND o.deactivated_at IS NULL
      WHERE p.id = ?
      FOR NO KEY UPDATE OF o
      """;

  private static final String FIND_ACTIVE =
      "SELECT " + COLUMNS + " FROM organizations o WHERE o.id = ? AND o.deactivated_at IS NULL";

  private static final String INSERT =
      """
      INSERT INTO organizations AS o (id, name, created_by_user_id)
      VALUES (?, ?, ?)
      RETURNING o.id, o.name, o.created_at
      """;

  private static final String RENAME =
      """
      UPDATE organizations AS o SET name = ?, updated_at = now()
      WHERE o.id = ? AND o.deactivated_at IS NULL
      RETURNING o.id, o.name, o.created_at
      """;

  /** The user's memberships of active organizations, by name (idx_memberships_user). */
  private static final String ACTIVE_OF_USER =
      """
      SELECT o.id, o.name, o.created_at, m.role
      FROM organization_memberships m
      JOIN organizations o ON o.id = m.organization_id AND o.deactivated_at IS NULL
      WHERE m.user_id = ?
      ORDER BY o.name, o.id
      LIMIT ?
      """;

  /**
   * Account deletion (step A.7, H.1): the organizations a deletion touches, active or deactivated,
   * locked in ascending ID order (the order of the last-owner trigger, V28).
   */
  private static final String LOCK_ALL_IN_ORDER =
      "SELECT id FROM organizations WHERE id = ANY(?) ORDER BY id FOR NO KEY UPDATE";

  /** Deactivation (step A.7, H.3): only an active organization changes. */
  private static final String DEACTIVATE =
      """
      UPDATE organizations SET deactivated_at = now(), deactivated_by_user_id = ?, updated_at = now()
      WHERE id = ? AND deactivated_at IS NULL
      RETURNING deactivated_at
      """;

  private final JdbcTemplate jdbc;

  public OrganizationRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Locks the user's row {@code FOR NO KEY UPDATE} while it is {@code ACTIVE}, serializing one
   * user's concurrent organization creations without blocking foreign-key checks on the row.
   *
   * @return whether an active row was locked
   */
  public boolean lockActiveUser(UUID userId) {
    return !jdbc.queryForList(LOCK_ACTIVE_USER, UUID.class, userId).isEmpty();
  }

  /**
   * Locks the organization's row {@code FOR NO KEY UPDATE} while it is active.
   *
   * @return whether an active row was locked
   */
  public boolean lockActive(UUID organizationId) {
    return !jdbc.queryForList(LOCK_ACTIVE, Integer.class, organizationId).isEmpty();
  }

  /** Locks the active organization of a project {@code FOR NO KEY UPDATE} and returns its ID. */
  public Optional<UUID> lockActiveOfProject(UUID projectId) {
    return jdbc.queryForList(LOCK_ACTIVE_OF_PROJECT, UUID.class, projectId).stream().findFirst();
  }

  /**
   * Locks the organizations {@code FOR NO KEY UPDATE} in ascending ID order, active or deactivated
   * (step A.7). The caller's transaction holds the deleting user's row already.
   *
   * @return the IDs locked (an unknown ID is skipped)
   */
  public List<UUID> lockAllInOrder(Collection<UUID> organizationIds) {
    if (organizationIds.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        LOCK_ALL_IN_ORDER,
        statement ->
            statement.setArray(
                1, statement.getConnection().createArrayOf("uuid", organizationIds.toArray())),
        (rs, row) -> rs.getObject("id", UUID.class));
  }

  /**
   * Deactivates the active organization, recording {@code deactivatedBy} (step A.7, H.3); the
   * caller holds its row lock.
   *
   * @return when it was deactivated (database clock), or empty when it was not active
   */
  public Optional<Instant> deactivate(UUID organizationId, UUID deactivatedBy) {
    return jdbc
        .query(
            DEACTIVATE, (rs, row) -> instant(rs, "deactivated_at"), deactivatedBy, organizationId)
        .stream()
        .findFirst();
  }

  /** The organization, unless it is unknown or deactivated. */
  public Optional<Organization> findActive(UUID organizationId) {
    return jdbc.query(FIND_ACTIVE, (rs, row) -> organization(rs), organizationId).stream()
        .findFirst();
  }

  /** Inserts an organization created by {@code createdBy} and returns it. */
  public Organization insert(UUID organizationId, String name, UUID createdBy) {
    return jdbc.queryForObject(
        INSERT, (rs, row) -> organization(rs), organizationId, name, createdBy);
  }

  /** Renames the active organization; empty when it is unknown or deactivated. */
  public Optional<Organization> rename(UUID organizationId, String name) {
    return jdbc.query(RENAME, (rs, row) -> organization(rs), name, organizationId).stream()
        .findFirst();
  }

  /** At most {@code limit} active organizations of the user, with the user's role, by name. */
  public List<MemberOrganization> activeOrganizationsOf(UUID userId, int limit) {
    return jdbc.query(
        ACTIVE_OF_USER,
        (rs, row) ->
            new MemberOrganization(organization(rs), Role.fromDatabase(rs.getString("role"))),
        userId,
        limit);
  }

  private static Organization organization(ResultSet rs) throws SQLException {
    return new Organization(
        rs.getObject("id", UUID.class), rs.getString("name"), instant(rs, "created_at"));
  }

  static Instant instant(ResultSet rs, String column) throws SQLException {
    OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
    return value == null ? null : value.toInstant();
  }
}
