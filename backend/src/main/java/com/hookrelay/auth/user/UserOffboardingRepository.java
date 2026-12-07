package com.hookrelay.auth.user;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The statements of account deletion on {@code users} ({@code docs/AUTH_PLAN.md} step A.7, H.1;
 * ADR-032). Every statement is keyed by the deleting user's own ID; the locking and updating
 * methods require the caller's transaction ({@link UserOffboardingService}), whose first lock is
 * the user's row {@code FOR NO KEY UPDATE} (Section 5.6 "Row-lock mode": rows referenced by foreign
 * keys are never locked {@code FOR UPDATE}). Only {@link #pendingDeletions} runs on its own, as one
 * short read without a lock.
 *
 * <p>The row moves {@code ACTIVE -> DELETION_PENDING -> DELETED}, each update guarded by the state
 * it leaves, so two transactions racing over one user change it once; {@code ck_users_deletion}
 * (V26) refuses any other combination.
 */
public class UserOffboardingRepository {

  /** Lock order step 2: the user's row and the columns the deletion phases decide on. */
  private static final String LOCK =
      """
      SELECT status, email_normalized, email_verified, deletion_email_confirmed
      FROM users WHERE id = ?
      FOR NO KEY UPDATE
      """;

  /**
   * Transaction 1: the live Keycloak address replaces the stored one (the row is still {@code
   * ACTIVE}); PostgreSQL lower-cases it as the provisioning upsert does.
   */
  private static final String SYNC_LIVE_ADDRESS =
      """
      UPDATE users SET email = ?, email_normalized = lower(CAST(? AS VARCHAR)), email_verified = ?
      WHERE id = ? AND status = 'ACTIVE'
      RETURNING email_normalized, email_verified
      """;

  /**
   * Transaction 1's last statement. Confirmed live: the flag is set and the synchronized
   * verification stays. Not confirmed (Keycloak answered 404 or not at all): the address is no
   * longer treated as verified, so the pending deletion blocks no invitation to it.
   */
  private static final String MARK_DELETION_PENDING =
      """
      UPDATE users SET status = 'DELETION_PENDING', deletion_requested_at = now(),
          deletion_email_confirmed = ?, email_verified = email_verified AND ?
      WHERE id = ? AND status = 'ACTIVE'
      """;

  /** The job's pre-delete confirmation: the live address of a deletion left unconfirmed. */
  private static final String CONFIRM_PENDING_ADDRESS =
      """
      UPDATE users SET email = ?, email_normalized = lower(CAST(? AS VARCHAR)), email_verified = ?,
          deletion_email_confirmed = TRUE
      WHERE id = ? AND status = 'DELETION_PENDING' AND NOT deletion_email_confirmed
      RETURNING email_normalized, email_verified
      """;

  /** Transaction 2: the anonymised row that keeps audit references valid. */
  private static final String FINALIZE =
      """
      UPDATE users SET status = 'DELETED', deleted_at = now(), email = NULL, email_normalized = NULL,
          email_verified = FALSE, email_claims_iat = NULL, email_claims_conflicted = FALSE,
          deletion_email_confirmed = FALSE, display_name = NULL
      WHERE id = ? AND status = 'DELETION_PENDING'
      """;

  private static final String PENDING_COLUMNS =
      """
      SELECT id, subject, deletion_email_confirmed, deletion_requested_at,
             deletion_requested_at <= now() - interval '7 days' AS stuck
      FROM users
      WHERE status = 'DELETION_PENDING'
      """;

  private static final String PENDING_ORDER = " ORDER BY deletion_requested_at, id LIMIT ?";

  private static final String PENDING_FIRST = PENDING_COLUMNS + PENDING_ORDER;

  private static final String PENDING_AFTER =
      PENDING_COLUMNS + " AND (deletion_requested_at, id) > (?, ?)" + PENDING_ORDER;

  private final JdbcTemplate jdbc;

  public UserOffboardingRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** Locks the user's row {@code FOR NO KEY UPDATE}; empty when there is no such user. */
  public Optional<LockedUser> lock(UUID userId) {
    return jdbc
        .query(
            LOCK,
            (rs, row) ->
                new LockedUser(
                    UserStatus.valueOf(rs.getString("status")),
                    rs.getString("email_normalized"),
                    rs.getBoolean("email_verified"),
                    rs.getBoolean("deletion_email_confirmed")),
            userId)
        .stream()
        .findFirst();
  }

  /**
   * Stores the live address of an active user whose row the caller holds locked.
   *
   * @param email the live email, or null
   * @return the stored normalized address and verification flag
   */
  public StoredAddress syncLiveAddress(UUID userId, String email, boolean emailVerified) {
    return requireOne(
        jdbc.query(
            SYNC_LIVE_ADDRESS,
            statement -> {
              statement.setObject(1, email, Types.VARCHAR);
              statement.setObject(2, email, Types.VARCHAR);
              statement.setBoolean(3, emailVerified);
              statement.setObject(4, userId);
            },
            (rs, row) -> address(rs)));
  }

  /**
   * Moves the locked active user to {@code DELETION_PENDING}.
   *
   * @param emailConfirmed whether live Keycloak confirmed the address in this transaction
   */
  public void markDeletionPending(UUID userId, boolean emailConfirmed) {
    if (jdbc.update(MARK_DELETION_PENDING, emailConfirmed, emailConfirmed, userId) != 1) {
      throw new IllegalStateException("A locked active user was not moved to DELETION_PENDING");
    }
  }

  /**
   * Stores the live address of a pending deletion that was left unconfirmed and confirms it.
   *
   * @return the stored normalized address and verification flag, or empty when the deletion was
   *     confirmed or finalized meanwhile
   */
  public Optional<StoredAddress> confirmPendingAddress(
      UUID userId, String email, boolean emailVerified) {
    return jdbc
        .query(
            CONFIRM_PENDING_ADDRESS,
            statement -> {
              statement.setObject(1, email, Types.VARCHAR);
              statement.setObject(2, email, Types.VARCHAR);
              statement.setBoolean(3, emailVerified);
              statement.setObject(4, userId);
            },
            (rs, row) -> address(rs))
        .stream()
        .findFirst();
  }

  /**
   * Anonymises a pending deletion.
   *
   * @return whether this statement finalized it (false: another transaction did)
   */
  public boolean finalizeDeletion(UUID userId) {
    return jdbc.update(FINALIZE, userId) == 1;
  }

  /**
   * At most {@code limit} pending deletions by request time, then ID, after {@code after} (the
   * previous batch's last), or from the oldest when it is null. One short read without a lock.
   */
  public List<PendingDeletion> pendingDeletions(PendingDeletion after, int limit) {
    if (after == null) {
      return jdbc.query(PENDING_FIRST, (rs, row) -> pending(rs), limit);
    }
    return jdbc.query(
        PENDING_AFTER,
        statement -> {
          statement.setObject(
              1,
              OffsetDateTime.ofInstant(after.requestedAt(), ZoneOffset.UTC),
              Types.TIMESTAMP_WITH_TIMEZONE);
          statement.setObject(2, after.id());
          statement.setInt(3, limit);
        },
        (rs, row) -> pending(rs));
  }

  private static StoredAddress address(ResultSet rs) throws SQLException {
    return new StoredAddress(rs.getString("email_normalized"), rs.getBoolean("email_verified"));
  }

  private static PendingDeletion pending(ResultSet rs) throws SQLException {
    return new PendingDeletion(
        rs.getObject("id", UUID.class),
        rs.getString("subject"),
        rs.getBoolean("deletion_email_confirmed"),
        rs.getObject("deletion_requested_at", OffsetDateTime.class).toInstant(),
        rs.getBoolean("stuck"));
  }

  private static StoredAddress requireOne(List<StoredAddress> rows) {
    if (rows.size() != 1) {
      throw new IllegalStateException("A locked active user's address changed " + rows.size());
    }
    return rows.getFirst();
  }

  /**
   * The deleting user's row under its lock.
   *
   * @param status the lifecycle state
   * @param emailNormalized the stored normalized address, or null
   * @param emailVerified whether it is verified
   * @param deletionEmailConfirmed whether live Keycloak confirmed it for this deletion
   */
  public record LockedUser(
      UserStatus status,
      String emailNormalized,
      boolean emailVerified,
      boolean deletionEmailConfirmed) {

    /**
     * The address whose open invitations the deletion revokes: confirmed live, verified and set;
     * null otherwise.
     */
    public String confirmedAddress() {
      return deletionEmailConfirmed && emailVerified ? emailNormalized : null;
    }
  }

  /**
   * An address as the row stores it after an update.
   *
   * @param normalized the normalized email, or null
   * @param verified whether it is verified
   */
  public record StoredAddress(String normalized, boolean verified) {

    /** The normalized address when it is verified, else null. */
    public String verifiedAddress() {
      return verified ? normalized : null;
    }
  }

  /**
   * A deletion waiting for the job.
   *
   * @param id the user
   * @param subject the Keycloak user ID
   * @param deletionEmailConfirmed whether live Keycloak confirmed the address already
   * @param requestedAt when the deletion was requested
   * @param stuck whether that was seven days ago or more (database clock)
   */
  public record PendingDeletion(
      UUID id,
      String subject,
      boolean deletionEmailConfirmed,
      Instant requestedAt,
      boolean stuck) {}
}
