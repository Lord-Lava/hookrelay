package com.hookrelay.organization.repository;

import com.hookrelay.auth.user.UserStatus;
import com.hookrelay.common.pagination.KeysetCursor.TimeIdPosition;
import com.hookrelay.console.Role;
import com.hookrelay.organization.domain.Invitation;
import com.hookrelay.organization.domain.InvitationStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The {@code organization_invitations} table (step A.4 of {@code docs/AUTH_PLAN.md}, ADR-030
 * amendment), and the reads of {@code users} that invitations need (the address checks of creation
 * and the locked user row of acceptance). Every statement about invitations binds the organization
 * ID first, except the token lookup of acceptance, whose only input is the SHA-256 of a 256-bit
 * secret (an equality lookup through {@code uq_invitation_token}).
 *
 * <p>"Open" means neither accepted nor revoked; an open invitation past {@code expires_at} is
 * expired, which every statement decides with the database clock ({@code now()}, the transaction's
 * start). Revoked and accepted rows are never returned to a client. Invitation rows are locked
 * {@code FOR UPDATE} (nothing references them); the user row of acceptance {@code FOR NO KEY
 * UPDATE} (Section 5.6 "Row-lock mode"). The locking methods require the caller's transaction. A
 * creator's email is returned only while the creator is {@code ACTIVE}: never a deleting or deleted
 * user's (step A.7).
 */
public class InvitationRepository {

  /** The address serialization of H.1: held until the transaction ends. */
  private static final String LOCK_ADDRESS = "SELECT pg_advisory_xact_lock(?)";

  /**
   * H.1: a user whose verified address, confirmed by a deletion (step A.7), is the invited one and
   * who is being deleted. An unverified or unconfirmed account does not count.
   */
  private static final String DELETION_PENDING_ADDRESS =
      """
      SELECT EXISTS (
          SELECT 1 FROM users
          WHERE email_normalized = ? AND email_verified AND deletion_email_confirmed
            AND status = 'DELETION_PENDING')
      """;

  /** H.1: an active user with the invited address is a member of the organization. */
  private static final String ACTIVE_MEMBER_WITH_ADDRESS =
      """
      SELECT EXISTS (
          SELECT 1
          FROM organization_memberships m
          JOIN users u ON u.id = m.user_id
          WHERE m.organization_id = ? AND u.email_normalized = ? AND u.status = 'ACTIVE')
      """;

  /** H.1: the open invitation of the address (pending or expired), locked for replacement. */
  private static final String LOCK_OPEN_FOR_ADDRESS =
      """
      SELECT id, role
      FROM organization_invitations
      WHERE organization_id = ? AND email_normalized = ? AND accepted_at IS NULL
        AND revoked_at IS NULL
      FOR UPDATE
      """;

  /** H.2: the open invitation with this ID, locked for revocation. */
  private static final String LOCK_OPEN_BY_ID =
      """
      SELECT id, role
      FROM organization_invitations
      WHERE organization_id = ? AND id = ? AND accepted_at IS NULL AND revoked_at IS NULL
      FOR UPDATE
      """;

  private static final String REVOKE =
      """
      UPDATE organization_invitations SET revoked_at = now(), revoked_by_user_id = ?
      WHERE organization_id = ? AND id = ? AND accepted_at IS NULL AND revoked_at IS NULL
      """;

  /** Open and unexpired invitations (uq_invitation_open_email); an expired one does not count. */
  private static final String COUNT_PENDING =
      """
      SELECT count(*)
      FROM organization_invitations
      WHERE organization_id = ? AND accepted_at IS NULL AND revoked_at IS NULL
        AND expires_at > now()
      """;

  private static final String INSERT =
      """
      WITH inserted AS (
          INSERT INTO organization_invitations (id, organization_id, email_normalized, role,
              token_hash, created_by_user_id, expires_at)
          VALUES (?, ?, ?, ?, ?, ?, now() + (? * interval '1 second'))
          RETURNING id, organization_id, email_normalized, role, created_at, expires_at,
              created_by_user_id
      )
      SELECT i.id, i.organization_id, i.email_normalized, i.role, i.created_at, i.expires_at,
             i.created_by_user_id, CASE WHEN u.status = 'ACTIVE' THEN u.email END AS created_by_email,
             i.expires_at <= now() AS expired
      FROM inserted i
      LEFT JOIN users u ON u.id = i.created_by_user_id
      """;

  /** Open invitations newest first by (created_at, id) (idx_invitations_org_created). */
  private static final String PAGE_COLUMNS =
      """
      SELECT i.id, i.organization_id, i.email_normalized, i.role, i.created_at, i.expires_at,
             i.created_by_user_id, CASE WHEN u.status = 'ACTIVE' THEN u.email END AS created_by_email,
             i.expires_at <= now() AS expired
      FROM organization_invitations i
      LEFT JOIN users u ON u.id = i.created_by_user_id
      WHERE i.organization_id = ? AND i.accepted_at IS NULL AND i.revoked_at IS NULL
      """;

  private static final String FIRST_PAGE =
      PAGE_COLUMNS + " ORDER BY i.created_at DESC, i.id DESC LIMIT ?";

  private static final String NEXT_PAGE =
      PAGE_COLUMNS
          + " AND (i.created_at, i.id) < (?, ?) ORDER BY i.created_at DESC, i.id DESC LIMIT ?";

  /** H.3 step 2: the token's organization, without a lock. */
  private static final String ORGANIZATION_OF_TOKEN =
      "SELECT organization_id FROM organization_invitations WHERE token_hash = ?";

  /** H.3 step 4: the token's invitation in every state, locked after the organization. */
  private static final String LOCK_BY_TOKEN =
      """
      SELECT id, email_normalized, role, created_by_user_id, accepted_by_user_id,
             revoked_at IS NOT NULL AS revoked, expires_at <= now() AS expired
      FROM organization_invitations
      WHERE organization_id = ? AND token_hash = ?
      FOR UPDATE
      """;

  private static final String MARK_ACCEPTED =
      """
      UPDATE organization_invitations SET accepted_at = now(), accepted_by_user_id = ?
      WHERE organization_id = ? AND id = ? AND accepted_at IS NULL AND revoked_at IS NULL
      """;

  /** H.3 step 1: the accepting user's row, locked first, with its status and verified address. */
  private static final String LOCK_USER =
      "SELECT status, email_normalized, email_verified FROM users WHERE id = ? FOR NO KEY UPDATE";

  /**
   * Account deletion (step A.7, H.1): the organizations holding an open invitation (pending or
   * expired) to a confirmed verified address (idx_invitations_open_address).
   */
  private static final String ORGANIZATIONS_INVITING_ADDRESS =
      """
      SELECT DISTINCT organization_id
      FROM organization_invitations
      WHERE email_normalized = ? AND accepted_at IS NULL AND revoked_at IS NULL
      """;

  /**
   * Account deletion: every open invitation to the address in the organizations the caller locked;
   * the stored address stays (NOT NULL and its CHECK), closed rows age out with rule R9.
   */
  private static final String REVOKE_OPEN_FOR_ADDRESS =
      """
      UPDATE organization_invitations SET revoked_at = now(), revoked_by_user_id = ?
      WHERE email_normalized = ? AND organization_id = ANY(?) AND accepted_at IS NULL
        AND revoked_at IS NULL
      RETURNING id, organization_id, role
      """;

  /**
   * A creator's loss of authority (removal, a lowered role, account deletion): the open invitations
   * (pending or expired) the creator made in the locked organizations, of the roles given. Bound by
   * organization first (idx_invitations_org_created).
   */
  private static final String REVOKE_OPEN_CREATED_BY =
      """
      UPDATE organization_invitations SET revoked_at = now(), revoked_by_user_id = ?
      WHERE organization_id = ANY(?) AND created_by_user_id = ? AND role = ANY(?)
        AND accepted_at IS NULL AND revoked_at IS NULL
      RETURNING id, organization_id, role
      """;

  /** Deactivation (step A.7, H.3): every open invitation of the organization. */
  private static final String REVOKE_ALL_OPEN =
      """
      UPDATE organization_invitations SET revoked_at = now(), revoked_by_user_id = ?
      WHERE organization_id = ? AND accepted_at IS NULL AND revoked_at IS NULL
      RETURNING id
      """;

  private final JdbcTemplate jdbc;

  public InvitationRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Takes the transaction-scoped advisory lock {@code key}, waiting while another transaction holds
   * it. It is released when the caller's transaction ends.
   */
  public void lockAddress(long key) {
    jdbc.queryForList(LOCK_ADDRESS, key);
  }

  /**
   * Whether a user whose verified, deletion-confirmed address is {@code email} is in {@code
   * DELETION_PENDING}. Run under the address lock, as its own statement, so under READ COMMITTED it
   * sees every deletion that committed before the lock was granted.
   */
  public boolean deletionPendingFor(String email) {
    return Boolean.TRUE.equals(jdbc.queryForObject(DELETION_PENDING_ADDRESS, Boolean.class, email));
  }

  /** Whether an active user with the address {@code email} is a member of the organization. */
  public boolean activeMemberWithAddress(UUID organizationId, String email) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(ACTIVE_MEMBER_WITH_ADDRESS, Boolean.class, organizationId, email));
  }

  /** Locks the open invitation of {@code email} in the organization, pending or expired. */
  public Optional<OpenInvitation> lockOpenForAddress(UUID organizationId, String email) {
    return jdbc.query(LOCK_OPEN_FOR_ADDRESS, (rs, row) -> open(rs), organizationId, email).stream()
        .findFirst();
  }

  /** Locks the organization's open invitation {@code invitationId}. */
  public Optional<OpenInvitation> lockOpen(UUID organizationId, UUID invitationId) {
    return jdbc.query(LOCK_OPEN_BY_ID, (rs, row) -> open(rs), organizationId, invitationId).stream()
        .findFirst();
  }

  /**
   * Revokes the open invitation; the caller holds its row lock.
   *
   * @return whether a row was revoked (0 when it is no longer open)
   */
  public boolean revoke(UUID organizationId, UUID invitationId, UUID revokedBy) {
    return jdbc.update(REVOKE, revokedBy, organizationId, invitationId) == 1;
  }

  /** How many open, unexpired invitations the organization holds. */
  public int countPending(UUID organizationId) {
    return jdbc.queryForObject(COUNT_PENDING, Integer.class, organizationId);
  }

  /**
   * Inserts an invitation that expires {@code ttl} after the database's {@code now()}.
   *
   * @param tokenHash the token's lowercase hex SHA-256, never the token
   */
  public Invitation insert(
      UUID id,
      UUID organizationId,
      String email,
      Role role,
      String tokenHash,
      UUID createdBy,
      Duration ttl) {
    return jdbc.queryForObject(
        INSERT,
        (rs, row) -> invitation(rs),
        id,
        organizationId,
        email,
        role.databaseValue(),
        tokenHash,
        createdBy,
        ttl.toSeconds());
  }

  /**
   * At most {@code fetch} open invitations newest first, before {@code before} (the position of the
   * previous page's last invitation), or from the newest when it is null.
   */
  public List<Invitation> page(UUID organizationId, TimeIdPosition before, int fetch) {
    if (before == null) {
      return jdbc.query(FIRST_PAGE, (rs, row) -> invitation(rs), organizationId, fetch);
    }
    return jdbc.query(
        NEXT_PAGE,
        statement -> {
          statement.setObject(1, organizationId);
          statement.setObject(
              2,
              OffsetDateTime.ofInstant(before.createdAt(), ZoneOffset.UTC),
              Types.TIMESTAMP_WITH_TIMEZONE);
          statement.setObject(3, before.id());
          statement.setInt(4, fetch);
        },
        (rs, row) -> invitation(rs));
  }

  /** The organization of the invitation whose token hash is {@code tokenHash}, without a lock. */
  public Optional<UUID> organizationOfToken(String tokenHash) {
    return jdbc.queryForList(ORGANIZATION_OF_TOKEN, UUID.class, tokenHash).stream().findFirst();
  }

  /** Locks the invitation of {@code tokenHash} in the organization, whatever its state. */
  public Optional<TokenInvitation> lockByToken(UUID organizationId, String tokenHash) {
    return jdbc
        .query(
            LOCK_BY_TOKEN,
            (rs, row) ->
                new TokenInvitation(
                    rs.getObject("id", UUID.class),
                    rs.getString("email_normalized"),
                    Role.fromDatabase(rs.getString("role")),
                    rs.getObject("created_by_user_id", UUID.class),
                    rs.getObject("accepted_by_user_id", UUID.class),
                    rs.getBoolean("revoked"),
                    rs.getBoolean("expired")),
            organizationId,
            tokenHash)
        .stream()
        .findFirst();
  }

  /** Marks the open invitation accepted by {@code userId}; the caller holds its row lock. */
  public void markAccepted(UUID organizationId, UUID invitationId, UUID userId) {
    int rows = jdbc.update(MARK_ACCEPTED, userId, organizationId, invitationId);
    if (rows != 1) {
      throw new IllegalStateException("A locked open invitation changed " + rows + " rows");
    }
  }

  /** The organizations holding an open invitation to {@code email}, without a lock (step A.7). */
  public List<UUID> organizationsInviting(String email) {
    return jdbc.queryForList(ORGANIZATIONS_INVITING_ADDRESS, UUID.class, email);
  }

  /**
   * Revokes every open invitation to {@code email} in {@code organizationIds}, whose rows the
   * caller holds locked, recording {@code revokedBy} (step A.7).
   *
   * @return the revoked invitations
   */
  public List<RevokedInvitation> revokeOpenFor(
      String email, Collection<UUID> organizationIds, UUID revokedBy) {
    if (organizationIds.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        REVOKE_OPEN_FOR_ADDRESS,
        statement -> {
          statement.setObject(1, revokedBy);
          statement.setString(2, email);
          statement.setArray(
              3, statement.getConnection().createArrayOf("uuid", organizationIds.toArray()));
        },
        (rs, row) -> revoked(rs));
  }

  /**
   * Revokes every open invitation that {@code creatorId} created in {@code organizationIds}, whose
   * rows the caller holds locked, and that offers one of {@code roles}, recording {@code
   * revokedBy}: the invitations a creator who was removed, lowered or deleted may no longer grant.
   *
   * @return the revoked invitations
   */
  public List<RevokedInvitation> revokeOpenCreatedBy(
      Collection<UUID> organizationIds, UUID creatorId, Collection<Role> roles, UUID revokedBy) {
    if (organizationIds.isEmpty() || roles.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        REVOKE_OPEN_CREATED_BY,
        statement -> {
          statement.setObject(1, revokedBy);
          statement.setArray(
              2, statement.getConnection().createArrayOf("uuid", organizationIds.toArray()));
          statement.setObject(3, creatorId);
          statement.setArray(
              4,
              statement
                  .getConnection()
                  .createArrayOf(
                      "varchar", roles.stream().map(Role::databaseValue).toArray(String[]::new)));
        },
        (rs, row) -> revoked(rs));
  }

  /**
   * Revokes every open invitation of the organization, whose row the caller holds locked (step A.7,
   * H.3).
   *
   * @return the revoked invitations' IDs, whose waiting mails the caller cancels
   *     (docs/EMAIL_PLAN.md Section 8.4)
   */
  public List<UUID> revokeAllOpen(UUID organizationId, UUID revokedBy) {
    return jdbc.query(
        REVOKE_ALL_OPEN, (rs, row) -> rs.getObject("id", UUID.class), revokedBy, organizationId);
  }

  /** Locks the user's row {@code FOR NO KEY UPDATE} and returns its status and address. */
  public Optional<LockedUser> lockUser(UUID userId) {
    return jdbc
        .query(
            LOCK_USER,
            (rs, row) ->
                new LockedUser(
                    UserStatus.valueOf(rs.getString("status")),
                    rs.getString("email_normalized"),
                    rs.getBoolean("email_verified")),
            userId)
        .stream()
        .findFirst();
  }

  private static RevokedInvitation revoked(ResultSet rs) throws SQLException {
    return new RevokedInvitation(
        rs.getObject("id", UUID.class),
        rs.getObject("organization_id", UUID.class),
        Role.fromDatabase(rs.getString("role")));
  }

  private static OpenInvitation open(ResultSet rs) throws SQLException {
    return new OpenInvitation(
        rs.getObject("id", UUID.class), Role.fromDatabase(rs.getString("role")));
  }

  private static Invitation invitation(ResultSet rs) throws SQLException {
    return new Invitation(
        rs.getObject("id", UUID.class),
        rs.getObject("organization_id", UUID.class),
        rs.getString("email_normalized"),
        Role.fromDatabase(rs.getString("role")),
        rs.getBoolean("expired") ? InvitationStatus.EXPIRED : InvitationStatus.PENDING,
        OrganizationRepository.instant(rs, "created_at"),
        OrganizationRepository.instant(rs, "expires_at"),
        rs.getObject("created_by_user_id", UUID.class),
        rs.getString("created_by_email"));
  }

  /**
   * An invitation revoked by an account deletion (step A.7) or by its creator's loss of authority.
   *
   * @param id the invitation
   * @param organizationId its organization
   * @param role the role it offered
   */
  public record RevokedInvitation(UUID id, UUID organizationId, Role role) {}

  /**
   * An open invitation under its row lock.
   *
   * @param id the invitation
   * @param role the role it grants
   */
  public record OpenInvitation(UUID id, Role role) {}

  /**
   * The invitation of a token under its row lock, in whatever state it is.
   *
   * @param id the invitation
   * @param email the invited address, normalized
   * @param role the role it grants
   * @param createdByUserId the inviting user, who becomes the membership's creator
   * @param acceptedByUserId the user who accepted it, or null
   * @param revoked whether it was revoked
   * @param expired whether {@code expires_at} is not after the database's {@code now()}
   */
  public record TokenInvitation(
      UUID id,
      String email,
      Role role,
      UUID createdByUserId,
      UUID acceptedByUserId,
      boolean revoked,
      boolean expired) {}

  /**
   * The accepting user's row under its lock.
   *
   * @param status the user's lifecycle state
   * @param emailNormalized the stored normalized address, or null
   * @param emailVerified whether the stored address is verified
   */
  public record LockedUser(UserStatus status, String emailNormalized, boolean emailVerified) {}
}
