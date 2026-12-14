package com.hookrelay.organization.repository;

import com.hookrelay.auth.user.UserStatus;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The reads of the send-time check ({@code docs/EMAIL_PLAN.md} Section 8.2, {@code
 * OrganizationEmailSendPolicy}): one statement per question, without a lock, outside any
 * transaction. Every statement is scoped by the identifiers stored on the message.
 */
public class EmailEligibilityRepository {

  private static final String OPEN_INVITATION =
      """
      SELECT i.token_hash = ? AS same_token
      FROM organization_invitations i
      JOIN organizations o ON o.id = i.organization_id AND o.deactivated_at IS NULL
      WHERE i.id = ? AND i.organization_id = ? AND i.accepted_at IS NULL
        AND i.revoked_at IS NULL AND i.expires_at > ?
      """;

  private static final String RECIPIENT =
      """
      SELECT status, email_verified, email_claims_conflicted, email_normalized
      FROM users WHERE id = ?
      """;

  private static final String ACTIVE_ORGANIZATION =
      "SELECT EXISTS (SELECT 1 FROM organizations WHERE id = ? AND deactivated_at IS NULL)";

  private static final String MEMBER =
      "SELECT EXISTS (SELECT 1 FROM organization_memberships"
          + " WHERE organization_id = ? AND user_id = ?)";

  private final JdbcTemplate jdbc;

  public EmailEligibilityRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * The open invitation's token check: empty when the invitation is no longer open (accepted,
   * revoked, expired at {@code now}, or its organization deactivated), else whether its stored
   * token hash is {@code fingerprint}.
   */
  public Optional<Boolean> openInvitationHasToken(
      UUID organizationId, UUID invitationId, String fingerprint, Instant now) {
    List<Boolean> rows =
        jdbc.query(
            OPEN_INVITATION,
            (rs, row) -> rs.getBoolean("same_token"),
            fingerprint,
            invitationId,
            organizationId,
            Timestamp.from(now));
    return rows.stream().findFirst();
  }

  /** The recipient user's status and address, or empty when no such user exists. */
  public Optional<Recipient> recipient(UUID userId) {
    return jdbc
        .query(
            RECIPIENT,
            (rs, row) ->
                new Recipient(
                    UserStatus.valueOf(rs.getString("status")),
                    rs.getBoolean("email_verified"),
                    rs.getBoolean("email_claims_conflicted"),
                    rs.getString("email_normalized")),
            userId)
        .stream()
        .findFirst();
  }

  /** Whether the organization exists and is not deactivated. */
  public boolean organizationActive(UUID organizationId) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(ACTIVE_ORGANIZATION, Boolean.class, organizationId));
  }

  /** Whether {@code userId} is a member of the organization. */
  public boolean member(UUID organizationId, UUID userId) {
    return Boolean.TRUE.equals(jdbc.queryForObject(MEMBER, Boolean.class, organizationId, userId));
  }

  /**
   * A recipient user as the check reads it.
   *
   * @param status the account status
   * @param emailVerified whether the stored address is verified
   * @param emailClaimsConflicted whether the identity provider's claims conflict
   * @param emailNormalized the stored normalized address, or null (a deleted user)
   */
  public record Recipient(
      UserStatus status,
      boolean emailVerified,
      boolean emailClaimsConflicted,
      String emailNormalized) {

    @Override
    public String toString() {
      return "Recipient[status=" + status + "]";
    }
  }
}
