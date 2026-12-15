package com.hookrelay.project.repository;

import com.hookrelay.project.domain.Environment;
import com.hookrelay.project.domain.Project;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The {@code projects} table for the console ({@code docs/AUTH_PLAN.md} step A.5). Every statement
 * binds the organization the membership lookup authorized as well as the project, so a project of
 * another organization is never read or changed (AGENTS.md section 7.1).
 */
public class ProjectRepository {

  private static final String COLUMNS =
      "p.id, p.organization_id, p.name, p.environment, p.created_at";

  private static final String COUNT = "SELECT count(*) FROM projects WHERE organization_id = ?";

  /** H.1: an existing (organization, name, environment) is no row, not an exception. */
  private static final String INSERT =
      "INSERT INTO projects AS p (id, organization_id, name, environment, created_by_user_id)"
          + " VALUES (?, ?, ?, ?, ?)"
          + " ON CONFLICT (organization_id, name, environment) DO NOTHING"
          + " RETURNING "
          + COLUMNS;

  /** By name, then environment and ID (idx_projects_organization serves the predicate). */
  private static final String LIST =
      "SELECT "
          + COLUMNS
          + " FROM projects p WHERE p.organization_id = ?"
          + " ORDER BY p.name, p.environment, p.id LIMIT ?";

  private static final String FIND =
      "SELECT " + COLUMNS + " FROM projects p WHERE p.id = ? AND p.organization_id = ?";

  /**
   * A changed name only: the same name again matches no row, so it takes no row lock. Changing
   * {@code name}, a column of V1's unique index, takes {@code FOR UPDATE} on the row implicitly
   * (Section 5.6) until the rename commits.
   */
  private static final String RENAME =
      "UPDATE projects AS p SET name = ?, updated_at = now()"
          + " WHERE p.id = ? AND p.organization_id = ? AND p.name <> ?"
          + " RETURNING "
          + COLUMNS;

  /** The lock a foreign-key check on the row takes; conflicts only with {@code FOR UPDATE}. */
  private static final String LOCK_KEY_SHARE =
      "SELECT 1 FROM projects WHERE id = ? AND organization_id = ? FOR KEY SHARE";

  private final JdbcTemplate jdbc;

  public ProjectRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Locks the project's row {@code FOR KEY SHARE} until the caller's transaction ends (step A.6):
   * the lock that the foreign-key check of an audit row of the project takes, taken early, so that
   * a console change that writes such a row later never waits for it while holding other rows. It
   * conflicts only with {@code FOR UPDATE} (a project rename), never with the key-share locks of
   * ingestion, nor with endpoint creation's {@code FOR NO KEY UPDATE} (second ADR-019 amendment of
   * 2026-12-15).
   *
   * @return whether the project of the organization exists
   */
  public boolean lockKeyShare(UUID organizationId, UUID projectId) {
    return !jdbc.queryForList(LOCK_KEY_SHARE, Integer.class, projectId, organizationId).isEmpty();
  }

  /** The organization's projects, counted for the limit. */
  public int count(UUID organizationId) {
    Integer count = jdbc.queryForObject(COUNT, Integer.class, organizationId);
    return count == null ? 0 : count;
  }

  /**
   * Inserts a project created by {@code createdBy}.
   *
   * @return the project, or empty when the organization has one of that name and environment
   */
  public Optional<Project> insert(
      UUID projectId, UUID organizationId, String name, Environment environment, UUID createdBy) {
    return jdbc
        .query(
            INSERT,
            (rs, row) -> project(rs),
            projectId,
            organizationId,
            name,
            environment.databaseValue(),
            createdBy)
        .stream()
        .findFirst();
  }

  /** At most {@code limit} projects of the organization, by name, environment and ID. */
  public List<Project> list(UUID organizationId, int limit) {
    return jdbc.query(LIST, (rs, row) -> project(rs), organizationId, limit);
  }

  /** The project, unless it is unknown or of another organization. */
  public Optional<Project> find(UUID organizationId, UUID projectId) {
    return jdbc.query(FIND, (rs, row) -> project(rs), projectId, organizationId).stream()
        .findFirst();
  }

  /**
   * Renames the project.
   *
   * @return the renamed project; empty when it is unknown, of another organization or already has
   *     {@code name}
   * @throws org.springframework.dao.DuplicateKeyException when the organization has another project
   *     of that name in the project's environment
   */
  public Optional<Project> rename(UUID organizationId, UUID projectId, String name) {
    return jdbc
        .query(RENAME, (rs, row) -> project(rs), name, projectId, organizationId, name)
        .stream()
        .findFirst();
  }

  private static Project project(ResultSet rs) throws SQLException {
    return new Project(
        rs.getObject("id", UUID.class),
        rs.getObject("organization_id", UUID.class),
        rs.getString("name"),
        Environment.fromDatabase(rs.getString("environment")),
        rs.getObject("created_at", OffsetDateTime.class).toInstant());
  }
}
