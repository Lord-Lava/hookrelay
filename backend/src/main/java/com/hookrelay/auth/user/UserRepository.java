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
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * The {@code users} table (step A.2 of {@code docs/AUTH_PLAN.md}). Every statement is keyed by the
 * user's own subject or ID; users are not tenant-owned data. Each call is one auto-committed
 * statement, so no lock outlives it and no network call ever runs inside a transaction here.
 */
public class UserRepository {

  private static final String COLUMNS =
      "id, subject, email, email_verified, display_name, status, email_claims_iat,"
          + " email_claims_conflicted, deletion_email_confirmed, created_at";

  /** One indexed read by subject; {@code seen_recently} decides the no-write fast path. */
  private static final String FIND_BY_SUBJECT =
      "SELECT "
          + COLUMNS
          + ", coalesce(last_seen_at >= now() - interval '60 seconds', FALSE) AS seen_recently"
          + " FROM users WHERE identity_provider = 'keycloak' AND subject = :subject";

  private static final String FIND_BY_ID = "SELECT " + COLUMNS + " FROM users WHERE id = :id";

  /**
   * The monotonic upsert of A.2 H.3. Claims (email, normalized email, verification flag, name) are
   * taken from the token only when its {@code iat} is newer than the stored watermark, or equal to
   * it and the claims are the live ones ({@code :authoritativeResolved}); an equal {@code iat} with
   * conflicting claims and no live answer keeps the stored email and name, clears the verification
   * flag and marks the conflict. The watermark only moves forward ({@code GREATEST}). A row that is
   * not {@code ACTIVE} is never updated, and then nothing is returned.
   */
  private static final String UPSERT_FROM_TOKEN =
      """
      INSERT INTO users AS u (id, subject, email, email_normalized, email_verified, display_name,
                              last_seen_at, email_claims_iat, email_claims_conflicted)
      VALUES (:id, :subject, :email, lower(CAST(:email AS VARCHAR)), :emailVerified, :displayName,
              now(), :iat, FALSE)
      ON CONFLICT (identity_provider, subject) DO UPDATE SET
          email = CASE
              WHEN u.email_claims_iat IS NULL OR EXCLUDED.email_claims_iat > u.email_claims_iat
                   OR (EXCLUDED.email_claims_iat = u.email_claims_iat AND :authoritativeResolved)
                  THEN EXCLUDED.email
              ELSE u.email END,
          email_normalized = CASE
              WHEN u.email_claims_iat IS NULL OR EXCLUDED.email_claims_iat > u.email_claims_iat
                   OR (EXCLUDED.email_claims_iat = u.email_claims_iat AND :authoritativeResolved)
                  THEN EXCLUDED.email_normalized
              ELSE u.email_normalized END,
          email_verified = CASE
              WHEN u.email_claims_iat IS NULL OR EXCLUDED.email_claims_iat > u.email_claims_iat
                   OR (EXCLUDED.email_claims_iat = u.email_claims_iat AND :authoritativeResolved)
                  THEN EXCLUDED.email_verified
              WHEN EXCLUDED.email_claims_iat = u.email_claims_iat
                   AND (u.email_normalized IS DISTINCT FROM EXCLUDED.email_normalized
                        OR u.email_verified <> EXCLUDED.email_verified)
                  THEN FALSE
              ELSE u.email_verified END,
          display_name = CASE
              WHEN u.email_claims_iat IS NULL OR EXCLUDED.email_claims_iat > u.email_claims_iat
                   OR (EXCLUDED.email_claims_iat = u.email_claims_iat AND :authoritativeResolved)
                  THEN EXCLUDED.display_name
              ELSE u.display_name END,
          email_claims_iat = GREATEST(u.email_claims_iat, EXCLUDED.email_claims_iat),
          email_claims_conflicted = CASE
              WHEN u.email_claims_iat IS NULL OR EXCLUDED.email_claims_iat > u.email_claims_iat
                   OR (EXCLUDED.email_claims_iat = u.email_claims_iat AND :authoritativeResolved)
                  THEN FALSE
              WHEN EXCLUDED.email_claims_iat = u.email_claims_iat
                   AND (u.email_normalized IS DISTINCT FROM EXCLUDED.email_normalized
                        OR u.email_verified <> EXCLUDED.email_verified)
                  THEN TRUE
              ELSE u.email_claims_conflicted END,
          last_seen_at = now()
      WHERE u.status = 'ACTIVE'
      RETURNING id, subject, email, email_verified, display_name, status, email_claims_iat,
                email_claims_conflicted, deletion_email_confirmed, created_at
      """;

  private final NamedParameterJdbcTemplate jdbc;

  public UserRepository(NamedParameterJdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** A stored user and whether it was seen in the last 60 seconds (database clock). */
  public record StoredUser(User user, boolean seenRecently) {}

  public Optional<StoredUser> findBySubject(String subject) {
    List<StoredUser> rows =
        jdbc.query(
            FIND_BY_SUBJECT,
            new MapSqlParameterSource("subject", subject),
            (rs, row) -> new StoredUser(user(rs), rs.getBoolean("seen_recently")));
    return rows.stream().findFirst();
  }

  public Optional<User> findById(UUID id) {
    List<User> rows =
        jdbc.query(FIND_BY_ID, new MapSqlParameterSource("id", id), (rs, row) -> user(rs));
    return rows.stream().findFirst();
  }

  /**
   * Creates the subject's row or merges the claims into it (see {@link #UPSERT_FROM_TOKEN}).
   *
   * @param newId the ID of the row if this call creates it
   * @param claims the claims to merge: the token's, or the live ones when {@code
   *     authoritativeResolved}
   * @param issuedAt the token's {@code iat}
   * @param authoritativeResolved whether {@code claims} are the identity provider's live values for
   *     a token whose {@code iat} equals the stored watermark
   * @return the row after the statement, or empty when the stored row is not {@code ACTIVE}
   */
  public Optional<User> upsertFromToken(
      UUID newId,
      String subject,
      AuthoritativeClaims claims,
      Instant issuedAt,
      boolean authoritativeResolved) {
    MapSqlParameterSource parameters =
        new MapSqlParameterSource()
            .addValue("id", newId)
            .addValue("subject", subject, Types.VARCHAR)
            .addValue("email", claims.email(), Types.VARCHAR)
            .addValue("emailVerified", claims.emailVerified(), Types.BOOLEAN)
            .addValue("displayName", claims.displayName(), Types.VARCHAR)
            .addValue(
                "iat",
                OffsetDateTime.ofInstant(issuedAt, ZoneOffset.UTC),
                Types.TIMESTAMP_WITH_TIMEZONE)
            .addValue("authoritativeResolved", authoritativeResolved, Types.BOOLEAN);
    List<User> rows = jdbc.query(UPSERT_FROM_TOKEN, parameters, (rs, row) -> user(rs));
    return rows.stream().findFirst();
  }

  private static User user(ResultSet rs) throws SQLException {
    return new User(
        rs.getObject("id", UUID.class),
        rs.getString("subject"),
        rs.getString("email"),
        rs.getBoolean("email_verified"),
        rs.getString("display_name"),
        UserStatus.valueOf(rs.getString("status")),
        instant(rs, "email_claims_iat"),
        rs.getBoolean("email_claims_conflicted"),
        rs.getBoolean("deletion_email_confirmed"),
        instant(rs, "created_at"));
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
    return value == null ? null : value.toInstant();
  }
}
