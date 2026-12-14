package com.hookrelay.organization.repository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The recipients and display values of the security notifications ({@code docs/EMAIL_PLAN.md}
 * Sections 8.1 and 8.5, decision D-E14): plain reads in the triggering transaction, each scoped by
 * the authorized organization. A recipient is a user who is {@code ACTIVE}, verified and
 * unconflicted; the address mailed is the stored normalized one, which the send-time check compares
 * again.
 */
public class EmailRecipientRepository {

  private static final String ELIGIBLE =
      "u.status = 'ACTIVE' AND u.email_verified AND NOT u.email_claims_conflicted"
          + " AND u.email_normalized IS NOT NULL";

  /** The security group: owners first, then admins, each by membership age (D-E14). */
  private static final String SECURITY_GROUP =
      """
      SELECT u.id, u.email_normalized
      FROM organization_memberships m
      JOIN users u ON u.id = m.user_id
      WHERE m.organization_id = ? AND m.role IN ('owner', 'admin') AND\s\
      """
          + ELIGIBLE
          + """

          ORDER BY CASE m.role WHEN 'owner' THEN 0 ELSE 1 END, m.created_at, m.user_id
          LIMIT ?
          """;

  private static final String ELIGIBLE_USERS =
      "SELECT u.id, u.email_normalized FROM users u WHERE u.id = ANY (?) AND " + ELIGIBLE;

  /** The stored email of an active user, as the console shows it; null for anyone else. */
  private static final String DISPLAY_EMAIL =
      "SELECT CASE WHEN status = 'ACTIVE' THEN email END FROM users WHERE id = ?";

  /** An API key's name, prefix and creator, scoped by its project and organization. */
  private static final String API_KEY =
      """
      SELECT k.name, k.key_prefix, k.created_by_user_id
      FROM api_keys k
      JOIN projects p ON p.id = k.project_id
      WHERE p.organization_id = ? AND k.project_id = ? AND k.id = ?
      """;

  private final JdbcTemplate jdbc;

  public EmailRecipientRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** The organization's eligible owners and admins, owners first, at most {@code limit}. */
  public List<Recipient> securityGroup(UUID organizationId, int limit) {
    return jdbc.query(
        SECURITY_GROUP,
        (rs, row) ->
            new Recipient(rs.getObject("id", UUID.class), rs.getString("email_normalized")),
        organizationId,
        limit);
  }

  /** The eligible users among {@code userIds}, in the order given; ineligible ones are absent. */
  public List<Recipient> eligibleUsers(Collection<UUID> userIds) {
    if (userIds.isEmpty()) {
      return List.of();
    }
    List<Recipient> found =
        jdbc.query(
            ELIGIBLE_USERS,
            statement ->
                statement.setArray(
                    1, statement.getConnection().createArrayOf("uuid", userIds.toArray())),
            (rs, row) ->
                new Recipient(rs.getObject("id", UUID.class), rs.getString("email_normalized")));
    List<Recipient> ordered = new ArrayList<>();
    for (UUID id : userIds) {
      found.stream()
          .filter(recipient -> recipient.userId().equals(id))
          .findFirst()
          .ifPresent(ordered::add);
    }
    return ordered;
  }

  /** The user's stored email while the user is active, as the console shows it. */
  public Optional<String> displayEmail(UUID userId) {
    if (userId == null) {
      return Optional.empty();
    }
    return jdbc.query(DISPLAY_EMAIL, (rs, row) -> rs.getString(1), userId).stream()
        .filter(email -> email != null)
        .findFirst();
  }

  /** The API key of the organization's project, or empty. */
  public Optional<KeyFacts> apiKey(UUID organizationId, UUID projectId, UUID apiKeyId) {
    return jdbc
        .query(
            API_KEY,
            (rs, row) ->
                new KeyFacts(
                    rs.getString("name"),
                    rs.getString("key_prefix"),
                    rs.getObject("created_by_user_id", UUID.class)),
            organizationId,
            projectId,
            apiKeyId)
        .stream()
        .findFirst();
  }

  /**
   * A recipient of a security notification.
   *
   * @param userId the user
   * @param address the stored normalized email
   */
  public record Recipient(UUID userId, String address) {

    @Override
    public String toString() {
      return "Recipient[userId=" + userId + "]";
    }
  }

  /**
   * What a key notification shows of the key.
   *
   * @param name the key's name
   * @param prefix its public prefix
   * @param createdBy the creating user, or null
   */
  public record KeyFacts(String name, String prefix, UUID createdBy) {}
}
