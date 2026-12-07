package com.hookrelay.testsupport.console;

import com.hookrelay.testsupport.oidc.TestOidcProvider;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Synthetic console data for the organization tests (step A.3 of {@code docs/AUTH_PLAN.md}): users
 * as provisioning would store them, organizations with members, invitations (step A.4), and tokens
 * of those users from {@link TestOidcProvider}. Rows are written with plain SQL, so the fixture
 * depends on no production class; roles are the lower-case database values. Invitation tokens and
 * their hashes are made here independently of the production code: {@code hri_} and the unpadded
 * base64url of 32 random bytes, stored as the lowercase hex SHA-256 of the whole token.
 */
public final class ConsoleFixtures {

  /** Every fixture user's display name, in the row and in its tokens. */
  public static final String DISPLAY_NAME = "Dev Example";

  /**
   * Step A.7's move to {@code DELETION_PENDING}; parameters: {@code deletion_email_confirmed}, the
   * user ID. Public for a test's own transaction.
   */
  public static final String DELETION_PENDING_UPDATE =
      "UPDATE users SET status = 'DELETION_PENDING', deletion_requested_at = now(),"
          + " deletion_email_confirmed = ? WHERE id = ?";

  /** Step A.7's finalization: {@code DELETED}, address and claims cleared; parameter: user ID. */
  public static final String DELETED_UPDATE =
      "UPDATE users SET status = 'DELETED', deletion_requested_at = coalesce(deletion_requested_at,"
          + " now()), deleted_at = now(), email = NULL, email_normalized = NULL, email_verified ="
          + " FALSE, email_claims_iat = NULL, email_claims_conflicted = FALSE,"
          + " deletion_email_confirmed = FALSE, display_name = NULL WHERE id = ?";

  private static final SecureRandom RANDOM = new SecureRandom();

  /** The per-user request windows of the console limiter (step A.8, V35). */
  public static final String REQUEST_WINDOWS = "console_request_limits";

  private static final int TRUNCATE_ATTEMPTS = 5;

  private final JdbcTemplate jdbc;
  private final TestOidcProvider oidc;

  public ConsoleFixtures(JdbcTemplate jdbc, TestOidcProvider oidc) {
    this.jdbc = jdbc;
    this.oidc = oidc;
  }

  /**
   * A dashboard user.
   *
   * @param id {@code users.id}
   * @param subject the Keycloak subject of its tokens
   * @param email its email
   * @param emailVerified whether its email is verified
   */
  public record ConsoleUser(UUID id, String subject, String email, boolean emailVerified) {}

  /** An active user with a verified email. */
  public ConsoleUser user(String label) {
    return user(label, true);
  }

  /**
   * An active user. The row has no claim watermark yet, so the first token provisions it exactly as
   * it carries its claims.
   */
  public ConsoleUser user(String label, boolean emailVerified) {
    UUID id = UUID.randomUUID();
    String subject = UUID.randomUUID().toString();
    String email = label + "-" + subject.substring(0, 8) + "@example.com";
    jdbc.update(
        "INSERT INTO users (id, subject, email, email_normalized, email_verified, display_name)"
            + " VALUES (?, ?, ?, lower(?), ?, ?)",
        id,
        subject,
        email,
        email,
        emailVerified,
        DISPLAY_NAME);
    return new ConsoleUser(id, subject, email, emailVerified);
  }

  /** A valid access token of {@code user}. */
  public String token(ConsoleUser user) {
    return oidc.token()
        .subject(user.subject())
        .email(user.email())
        .emailVerified(user.emailVerified())
        .name(DISPLAY_NAME)
        .sign();
  }

  /**
   * An active organization with members, each with its lower-case role, joined in iteration order
   * (one microsecond apart, so the member list's order is deterministic).
   */
  public UUID organization(String name, Map<ConsoleUser, String> members) {
    UUID organization = UUID.randomUUID();
    UUID creator = members.isEmpty() ? null : members.keySet().iterator().next().id();
    jdbc.update(
        "INSERT INTO organizations (id, name, created_by_user_id) VALUES (?, ?, ?)",
        organization,
        name,
        creator);
    int offset = 0;
    for (Map.Entry<ConsoleUser, String> member : members.entrySet()) {
      jdbc.update(
          "INSERT INTO organization_memberships (organization_id, user_id, role, created_at,"
              + " created_by_user_id) VALUES (?, ?, ?, now() + ? * interval '1 microsecond', ?)",
          organization,
          member.getKey().id(),
          member.getValue(),
          offset++,
          creator);
    }
    return organization;
  }

  /** An organization with one member of each given role, in the order given. */
  public static Map<ConsoleUser, String> members(Object... userAndRole) {
    Map<ConsoleUser, String> members = new LinkedHashMap<>();
    for (int index = 0; index < userAndRole.length; index += 2) {
      members.put((ConsoleUser) userAndRole[index], (String) userAndRole[index + 1]);
    }
    return members;
  }

  /** A project of {@code organization}. */
  public UUID project(UUID organization, String name) {
    UUID project = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO projects (id, organization_id, name, environment) VALUES (?, ?, ?,"
            + " 'development')",
        project,
        organization,
        name);
    return project;
  }

  /** Deactivates {@code organization} in its own, committed statement. */
  public void deactivate(UUID organization) {
    jdbc.update("UPDATE organizations SET deactivated_at = now() WHERE id = ?", organization);
  }

  /** The user's role in the organization, or null when not a member. */
  public String role(UUID organization, UUID user) {
    return jdbc
        .queryForList(
            "SELECT role FROM organization_memberships WHERE organization_id = ? AND user_id = ?",
            String.class,
            organization,
            user)
        .stream()
        .findFirst()
        .orElse(null);
  }

  /** The organization's audit rows, oldest first: action, actor and details text. */
  public List<Map<String, Object>> auditRows(UUID organization) {
    return jdbc.queryForList(
        "SELECT action, target_type, target_id, actor_type, actor_user_id, details::text AS"
            + " details, request_id FROM organization_audit_events WHERE organization_id = ?"
            + " ORDER BY created_at, id",
        organization);
  }

  /**
   * The number of rows of every table of the context's schema, except {@value #REQUEST_WINDOWS}:
   * every console request, admitted or refused, is charged to its user's request window (step A.8),
   * so a user's first request adds that row whatever the route then decides. Tests of the window
   * assert on it directly.
   */
  public Map<String, Integer> rowCounts() {
    Map<String, Integer> counts = new TreeMap<>();
    for (String table :
        jdbc.queryForList(
            "SELECT table_name FROM information_schema.tables"
                + " WHERE table_schema = current_schema() AND table_type = 'BASE TABLE'"
                + " AND table_name <> '"
                + REQUEST_WINDOWS
                + "'",
            String.class)) {
      // The name comes from the catalog, never from input.
      counts.put(
          table, jdbc.queryForObject("SELECT count(*) FROM \"" + table + "\"", Integer.class));
    }
    return counts;
  }

  // ==================== INVITATIONS (STEP A.4) ====================

  /**
   * An invitation stored with plain SQL, and the token whose hash it holds.
   *
   * @param id the invitation ID
   * @param token the token, {@code hri_} and 43 base64url characters
   */
  public record StoredInvitation(UUID id, String token) {}

  /** An open invitation created {@code createdAgo} ago that expires {@code expiresIn} from now. */
  public StoredInvitation invitation(
      UUID organization,
      String email,
      String role,
      UUID createdBy,
      Duration createdAgo,
      Duration expiresIn) {
    UUID id = UUID.randomUUID();
    String token = newToken();
    jdbc.update(
        "INSERT INTO organization_invitations (id, organization_id, email_normalized, role,"
            + " token_hash, created_by_user_id, created_at, expires_at) VALUES (?, ?, lower(?), ?,"
            + " ?, ?, now() - ? * interval '1 microsecond', now() + ? * interval '1 microsecond')",
        id,
        organization,
        email,
        role,
        tokenHash(token),
        createdBy,
        createdAgo.toNanos() / 1000,
        expiresIn.toNanos() / 1000);
    return new StoredInvitation(id, token);
  }

  /** A pending invitation created now that expires in seven days. */
  public StoredInvitation invitation(UUID organization, String email, String role, UUID createdBy) {
    return invitation(organization, email, role, createdBy, Duration.ZERO, Duration.ofDays(7));
  }

  /** An invitation created eight days ago that expired yesterday (open: not revoked). */
  public StoredInvitation expiredInvitation(
      UUID organization, String email, String role, UUID createdBy) {
    return invitation(
        organization, email, role, createdBy, Duration.ofDays(8), Duration.ofDays(-1));
  }

  /** Revokes an invitation in its own, committed statement. */
  public void revokeInvitation(UUID invitation, UUID revokedBy) {
    jdbc.update(
        "UPDATE organization_invitations SET revoked_at = now(), revoked_by_user_id = ?"
            + " WHERE id = ?",
        revokedBy,
        invitation);
  }

  /** The invitation row: role, outcome columns and the stored hash. */
  public Map<String, Object> invitationRow(UUID invitation) {
    return jdbc.queryForMap(
        "SELECT id, organization_id, email_normalized, role, token_hash, created_by_user_id,"
            + " created_at, expires_at, accepted_at, accepted_by_user_id, revoked_at,"
            + " revoked_by_user_id FROM organization_invitations WHERE id = ?",
        invitation);
  }

  /** The organization's open (not accepted, not revoked) invitations, pending or expired. */
  public int openInvitations(UUID organization) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM organization_invitations WHERE organization_id = ?"
            + " AND accepted_at IS NULL AND revoked_at IS NULL",
        Integer.class,
        organization);
  }

  /** A new token of the documented shape. */
  public static String newToken() {
    byte[] secret = new byte[32];
    RANDOM.nextBytes(secret);
    return "hri_" + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
  }

  /** The lowercase hex SHA-256 of a token's UTF-8 bytes, as the table stores it. */
  public static String tokenHash(String token) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException missing) {
      throw new IllegalStateException(missing);
    }
  }

  // ==================== PROJECTS AND API KEYS (STEP A.5) ====================

  /**
   * An API key stored with plain SQL as an operator creates one (no creating user), and the raw key
   * whose hash it holds.
   *
   * @param id the key ID
   * @param prefix its prefix
   * @param rawKey the whole key, {@code hr_live_<prefix>_<secret>}
   */
  public record StoredApiKey(UUID id, String prefix, String rawKey) {}

  /** A project of {@code organization} in {@code environment} (lower case). */
  public UUID project(UUID organization, String name, String environment) {
    UUID project = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO projects (id, organization_id, name, environment) VALUES (?, ?, ?, ?)",
        project,
        organization,
        name,
        environment);
    return project;
  }

  /**
   * An active key of {@code project} created {@code createdAgo} ago, of the documented form, made
   * independently of the production code: {@code hr_live_}, 12 letters or digits, an underscore and
   * the unpadded base64url form of 32 random bytes; stored as the lowercase hex SHA-256 of the
   * whole key.
   */
  public StoredApiKey apiKey(UUID project, String name, Duration createdAgo) {
    UUID id = UUID.randomUUID();
    String prefix = randomPrefix();
    byte[] secret = new byte[32];
    RANDOM.nextBytes(secret);
    String rawKey =
        "hr_live_" + prefix + "_" + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    jdbc.update(
        "INSERT INTO api_keys (id, project_id, name, key_prefix, key_hash, created_at)"
            + " VALUES (?, ?, ?, ?, ?, now() - ? * interval '1 microsecond')",
        id,
        project,
        name,
        prefix,
        tokenHash(rawKey),
        createdAgo.toNanos() / 1000);
    return new StoredApiKey(id, prefix, rawKey);
  }

  /** An active key of {@code project} created now. */
  public StoredApiKey apiKey(UUID project, String name) {
    return apiKey(project, name, Duration.ZERO);
  }

  /** The key row's columns except the hash: name, prefix, creator, revocation, project. */
  public Map<String, Object> apiKeyRow(UUID apiKey) {
    return jdbc.queryForMap(
        "SELECT id, project_id, name, key_prefix, created_by_user_id, revoked_at,"
            + " revoked_by_user_id FROM api_keys WHERE id = ?",
        apiKey);
  }

  /** The number of active (unrevoked) keys of {@code project}. */
  public int activeApiKeys(UUID project) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM api_keys WHERE project_id = ? AND revoked_at IS NULL",
        Integer.class,
        project);
  }

  private static String randomPrefix() {
    String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    StringBuilder prefix = new StringBuilder();
    for (int index = 0; index < 12; index++) {
      prefix.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
    }
    return prefix.toString();
  }

  // ==================== ACCOUNT DELETION STATES (STEP A.7'S, BY SQL) ====================

  /**
   * Moves {@code user} to {@code DELETION_PENDING} in its own statement, as step A.7's first
   * transaction leaves it: {@code deletion_email_confirmed} when the address was confirmed live (a
   * verified address), otherwise not.
   */
  public void markDeletionPending(ConsoleUser user, boolean emailConfirmed) {
    jdbc.update(DELETION_PENDING_UPDATE, emailConfirmed, user.id());
  }

  /** Finalizes {@code user}'s deletion in its own statement. */
  public void markDeleted(ConsoleUser user) {
    jdbc.update(DELETED_UPDATE, user.id());
  }

  /**
   * Removes every console row and every tenant row (organizations cascade to projects). A context
   * with the delivery dispatcher enabled polls deliveries and their endpoints every 100 ms, locking
   * them in the opposite order to the cascade, so PostgreSQL may pick the TRUNCATE as a deadlock
   * victim; it is then retried a bounded number of times.
   */
  public void truncate() {
    for (int attempt = 1; ; attempt++) {
      try {
        jdbc.execute("TRUNCATE users, organizations, console_action_limits CASCADE");
        return;
      } catch (PessimisticLockingFailureException deadlock) {
        if (attempt == TRUNCATE_ATTEMPTS) {
          throw deadlock;
        }
      }
    }
  }
}
