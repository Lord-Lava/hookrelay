package com.hookrelay.organization.repository;

import com.hookrelay.common.pagination.KeysetCursor.TimeIdPosition;
import com.hookrelay.console.Role;
import com.hookrelay.organization.domain.Member;
import com.hookrelay.organization.domain.Membership;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The {@code organization_memberships} table (step A.3 of {@code docs/AUTH_PLAN.md}). Every
 * statement binds the organization ID first, except the per-user counts of organization creation,
 * which bind the caller's own user ID. The access lookups are the one SQL path of authorization
 * (Section 5.6, decision D-A09): a selector from the path is honoured only through a membership of
 * the token's user, and deactivated organizations never match.
 */
public class MembershipRepository {

  /** Organization access: the member's role, in an active organization only. */
  private static final String ACTIVE_ROLE =
      """
      SELECT m.role
      FROM organization_memberships m
      JOIN organizations o ON o.id = m.organization_id AND o.deactivated_at IS NULL
      WHERE m.organization_id = ? AND m.user_id = ?
      """;

  /** Project access (Section 5.6): the project's organization and the member's role in it. */
  private static final String PROJECT_ACCESS =
      """
      SELECT p.organization_id, p.id AS project_id, m.role
      FROM projects p
      JOIN organizations o ON o.id = p.organization_id AND o.deactivated_at IS NULL
      JOIN organization_memberships m ON m.organization_id = p.organization_id AND m.user_id = ?
      WHERE p.id = ?
      """;

  private static final String ROLE =
      "SELECT role FROM organization_memberships WHERE organization_id = ? AND user_id = ?";

  /** Lock order step 4: a membership row the mutation changes or deletes. */
  private static final String LOCK =
      """
      SELECT organization_id, user_id, role, created_at
      FROM organization_memberships
      WHERE organization_id = ? AND user_id = ?
      FOR UPDATE
      """;

  private static final String COUNT_OWNERS =
      "SELECT count(*) FROM organization_memberships WHERE organization_id = ? AND role = 'owner'";

  private static final String COUNT_OWNED_ACTIVE =
      """
      SELECT count(*)
      FROM organization_memberships m
      JOIN organizations o ON o.id = m.organization_id
      WHERE m.user_id = ? AND m.role = 'owner' AND o.deactivated_at IS NULL
      """;

  private static final String COUNT_ACTIVE =
      """
      SELECT count(*)
      FROM organization_memberships m
      JOIN organizations o ON o.id = m.organization_id
      WHERE m.user_id = ? AND o.deactivated_at IS NULL
      """;

  private static final String INSERT =
      """
      INSERT INTO organization_memberships (organization_id, user_id, role, created_by_user_id)
      VALUES (?, ?, ?, ?)
      """;

  private static final String UPDATE_ROLE =
      """
      UPDATE organization_memberships SET role = ?, updated_at = now()
      WHERE organization_id = ? AND user_id = ?
      """;

  private static final String DELETE =
      "DELETE FROM organization_memberships WHERE organization_id = ? AND user_id = ?";

  private static final String MEMBER_COLUMNS =
      """
      SELECT m.user_id, CASE WHEN u.status = 'ACTIVE' THEN u.email END AS email,
             CASE WHEN u.status = 'ACTIVE' THEN u.display_name END AS display_name, m.role,
             m.created_at
      FROM organization_memberships m
      JOIN users u ON u.id = m.user_id
      """;

  private static final String FIND_MEMBER =
      MEMBER_COLUMNS + "WHERE m.organization_id = ? AND m.user_id = ?";

  /** A members page by joinedAt, then userId (idx_memberships_org_created). */
  private static final String FIRST_PAGE =
      MEMBER_COLUMNS + "WHERE m.organization_id = ? ORDER BY m.created_at, m.user_id LIMIT ?";

  private static final String NEXT_PAGE =
      MEMBER_COLUMNS
          + "WHERE m.organization_id = ? AND (m.created_at, m.user_id) > (?, ?)"
          + " ORDER BY m.created_at, m.user_id LIMIT ?";

  /**
   * Account deletion (step A.7): the organizations the user is a member of (idx_memberships_user).
   */
  private static final String ORGANIZATIONS_OF_USER =
      "SELECT organization_id FROM organization_memberships WHERE user_id = ?";

  /**
   * Account deletion (step A.7), under the organization locks: each membership of the user with
   * whether its organization is active and how many owners it has.
   */
  private static final String MEMBERSHIPS_OF_USER =
      """
      SELECT m.organization_id, m.role, o.deactivated_at IS NULL AS active,
             (SELECT count(*) FROM organization_memberships owners
              WHERE owners.organization_id = m.organization_id AND owners.role = 'owner') AS owners
      FROM organization_memberships m
      JOIN organizations o ON o.id = m.organization_id
      WHERE m.user_id = ?
      ORDER BY m.organization_id
      """;

  private final JdbcTemplate jdbc;

  public MembershipRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** The user's role in the organization, when it is active and the user is a member. */
  public Optional<Role> findActiveRole(UUID organizationId, UUID userId) {
    return jdbc.queryForList(ACTIVE_ROLE, String.class, organizationId, userId).stream()
        .findFirst()
        .map(Role::fromDatabase);
  }

  /**
   * The project's organization and the user's role in it, when the project exists, its organization
   * is active and the user is a member.
   */
  public Optional<ProjectMembership> findProjectAccess(UUID projectId, UUID userId) {
    return jdbc
        .query(
            PROJECT_ACCESS,
            (rs, row) ->
                new ProjectMembership(
                    rs.getObject("organization_id", UUID.class),
                    rs.getObject("project_id", UUID.class),
                    Role.fromDatabase(rs.getString("role"))),
            userId,
            projectId)
        .stream()
        .findFirst();
  }

  /** The user's role in the organization (read under the organization lock), or empty. */
  public Optional<Role> findRole(UUID organizationId, UUID userId) {
    return jdbc.queryForList(ROLE, String.class, organizationId, userId).stream()
        .findFirst()
        .map(Role::fromDatabase);
  }

  /** Locks the membership row {@code FOR UPDATE} and returns it, or empty when there is none. */
  public Optional<Membership> lock(UUID organizationId, UUID userId) {
    return jdbc
        .query(
            LOCK,
            (rs, row) ->
                new Membership(
                    rs.getObject("organization_id", UUID.class),
                    rs.getObject("user_id", UUID.class),
                    Role.fromDatabase(rs.getString("role")),
                    OrganizationRepository.instant(rs, "created_at")),
            organizationId,
            userId)
        .stream()
        .findFirst();
  }

  /** How many owners the organization has. */
  public int countOwners(UUID organizationId) {
    return jdbc.queryForObject(COUNT_OWNERS, Integer.class, organizationId);
  }

  /** How many active organizations the user owns. */
  public int countOwnedActive(UUID userId) {
    return jdbc.queryForObject(COUNT_OWNED_ACTIVE, Integer.class, userId);
  }

  /** How many memberships of active organizations the user holds. */
  public int countActive(UUID userId) {
    return jdbc.queryForObject(COUNT_ACTIVE, Integer.class, userId);
  }

  /** Inserts a membership granted by {@code createdBy}. */
  public void insert(UUID organizationId, UUID userId, Role role, UUID createdBy) {
    jdbc.update(INSERT, organizationId, userId, role.databaseValue(), createdBy);
  }

  /** Sets the membership's role; the caller holds its row lock. */
  public void updateRole(UUID organizationId, UUID userId, Role role) {
    requireOneRow(jdbc.update(UPDATE_ROLE, role.databaseValue(), organizationId, userId));
  }

  /** Deletes the membership; the caller holds its row lock. */
  public void delete(UUID organizationId, UUID userId) {
    requireOneRow(jdbc.update(DELETE, organizationId, userId));
  }

  /**
   * The organizations the user is a member of, active or deactivated, without a lock (step A.7).
   */
  public List<UUID> organizationsOf(UUID userId) {
    return jdbc.queryForList(ORGANIZATIONS_OF_USER, UUID.class, userId);
  }

  /**
   * The user's memberships with their organization's state, read under the organization locks the
   * caller holds (step A.7), by organization ID.
   */
  public List<UserMembership> membershipsOf(UUID userId) {
    return jdbc.query(
        MEMBERSHIPS_OF_USER,
        (rs, row) ->
            new UserMembership(
                rs.getObject("organization_id", UUID.class),
                Role.fromDatabase(rs.getString("role")),
                rs.getBoolean("active"),
                rs.getInt("owners")),
        userId);
  }

  /** The member with the user's stored profile, or empty. */
  public Optional<Member> findMember(UUID organizationId, UUID userId) {
    return jdbc.query(FIND_MEMBER, (rs, row) -> member(rs), organizationId, userId).stream()
        .findFirst();
  }

  /**
   * At most {@code fetch} members ordered by joinedAt, then userId, after {@code after} (the
   * position of the previous page's last member), or from the first when it is null.
   */
  public List<Member> page(UUID organizationId, TimeIdPosition after, int fetch) {
    if (after == null) {
      return jdbc.query(FIRST_PAGE, (rs, row) -> member(rs), organizationId, fetch);
    }
    return jdbc.query(
        NEXT_PAGE,
        statement -> {
          statement.setObject(1, organizationId);
          statement.setObject(
              2,
              OffsetDateTime.ofInstant(after.createdAt(), ZoneOffset.UTC),
              Types.TIMESTAMP_WITH_TIMEZONE);
          statement.setObject(3, after.id());
          statement.setInt(4, fetch);
        },
        (rs, row) -> member(rs));
  }

  private static Member member(ResultSet rs) throws SQLException {
    return new Member(
        rs.getObject("user_id", UUID.class),
        rs.getString("email"),
        rs.getString("display_name"),
        Role.fromDatabase(rs.getString("role")),
        OrganizationRepository.instant(rs, "created_at"));
  }

  private static void requireOneRow(int rows) {
    if (rows != 1) {
      throw new IllegalStateException("A locked membership row changed " + rows + " rows");
    }
  }

  /**
   * A membership of a deleting user (step A.7).
   *
   * @param organizationId the organization
   * @param role the user's role in it
   * @param organizationActive whether the organization is active
   * @param owners how many owners it has, the user included
   */
  public record UserMembership(
      UUID organizationId, Role role, boolean organizationActive, int owners) {

    /** Whether the user is the only owner of an active organization (H.1's 409). */
    public boolean soleOwnerOfActiveOrganization() {
      return organizationActive && role == Role.OWNER && owners == 1;
    }
  }

  /**
   * The result of the project access lookup.
   *
   * @param organizationId the project's organization
   * @param projectId the project
   * @param role the user's role in the organization
   */
  public record ProjectMembership(UUID organizationId, UUID projectId, Role role) {}
}
