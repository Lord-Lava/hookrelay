package com.hookrelay.testsupport.console;

import com.hookrelay.testsupport.oidc.TestOidcProvider;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Synthetic console data for the organization tests (step A.3 of {@code docs/AUTH_PLAN.md}): users
 * as provisioning would store them, organizations with members, and tokens of those users from
 * {@link TestOidcProvider}. Rows are written with plain SQL, so the fixture depends on no
 * production class; roles are the lower-case database values.
 */
public final class ConsoleFixtures {

  /** Every fixture user's display name, in the row and in its tokens. */
  public static final String DISPLAY_NAME = "Dev Example";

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

  /** The number of rows of every table of the context's schema. */
  public Map<String, Integer> rowCounts() {
    Map<String, Integer> counts = new TreeMap<>();
    for (String table :
        jdbc.queryForList(
            "SELECT table_name FROM information_schema.tables"
                + " WHERE table_schema = current_schema() AND table_type = 'BASE TABLE'",
            String.class)) {
      // The name comes from the catalog, never from input.
      counts.put(
          table, jdbc.queryForObject("SELECT count(*) FROM \"" + table + "\"", Integer.class));
    }
    return counts;
  }

  /** Removes every console row and every tenant row (organizations cascade to projects). */
  public void truncate() {
    jdbc.execute("TRUNCATE users, organizations CASCADE");
  }
}
