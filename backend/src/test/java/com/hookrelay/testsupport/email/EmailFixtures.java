package com.hookrelay.testsupport.email;

import com.hookrelay.notification.application.EmailNotificationService.QueuedEmail;
import com.hookrelay.notification.domain.EmailEnvelope;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Rows and requests of the email outbox integration tests ({@code docs/EMAIL_PLAN.md} Section 18,
 * E5): the organization and the users a message refers to, queued emails, seeded rows and snapshots
 * of {@code email_messages}. Every address is a synthetic {@code example.com} address.
 */
public final class EmailFixtures {

  /** The sender of every test envelope. */
  public static final String FROM = "notifications@notify.example.com";

  /** A lower-case SHA-256 hex value standing in for an invitation token's hash. */
  public static final String FINGERPRINT = "f".repeat(64);

  private final JdbcTemplate jdbc;

  public EmailFixtures(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** Removes every user and organization, and with them every email row. */
  public void truncate() {
    jdbc.execute("TRUNCATE users, organizations CASCADE");
  }

  /** An active user with a verified address {@code <label>-<id>@example.com}. */
  public Recipient user(String label) {
    UUID id = UUID.randomUUID();
    String address = label + "-" + id.toString().substring(0, 8) + "@example.com";
    jdbc.update(
        "INSERT INTO users (id, subject, email, email_normalized, email_verified)"
            + " VALUES (?, ?, ?, ?, true)",
        id,
        id.toString(),
        address,
        address);
    return new Recipient(id, address);
  }

  /**
   * An active user who is an owner of {@code organization}: the send-time check mails an
   * organization's security notifications to its members only.
   */
  public Recipient member(UUID organization, String label) {
    Recipient recipient = user(label);
    jdbc.update(
        "INSERT INTO organization_memberships (organization_id, user_id, role, created_at)"
            + " VALUES (?, ?, 'owner', now())",
        organization,
        recipient.id());
    return recipient;
  }

  /** Finalizes {@code user}'s account deletion as offboarding does (address cleared). */
  public void markDeleted(UUID user) {
    jdbc.update(ConsoleFixtures.DELETED_UPDATE, user);
  }

  /** An active organization. */
  public UUID organization(String name) {
    UUID id = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations (id, name) VALUES (?, ?)", id, name);
    return id;
  }

  /** A security notification of {@code kind} to {@code recipient}, due now. */
  public static QueuedEmail security(EmailKind kind, UUID organization, Recipient recipient) {
    return new QueuedEmail(
        kind,
        organization,
        recipient.id(),
        UUID.randomUUID(),
        null,
        kind.name() + ":" + UUID.randomUUID() + ":" + recipient.id(),
        envelope(recipient.address()),
        null,
        null);
  }

  /** An invitation email to {@code address} for {@code invitation}, valid until {@code expiry}. */
  public static QueuedEmail invitation(
      UUID organization, UUID invitation, String address, Instant expiry) {
    return new QueuedEmail(
        EmailKind.INVITATION,
        organization,
        null,
        invitation,
        FINGERPRINT,
        EmailKind.INVITATION.name() + ":" + invitation,
        envelope(address),
        null,
        expiry);
  }

  /** A rendered test envelope to {@code to}. */
  public static EmailEnvelope envelope(String to) {
    return new EmailEnvelope(
        FROM,
        "HookRelay",
        null,
        to,
        "HookRelay: a test notification",
        "A test notification.",
        "<p>A test notification.</p>",
        List.of());
  }

  /**
   * Inserts {@code count} rows that were {@code SENT} at {@code sentAt}, as the budget counts them
   * (Section 7.5).
   */
  public void sentRows(int count, UUID organization, Recipient recipient, Instant sentAt) {
    Timestamp sent = Timestamp.from(sentAt);
    for (int index = 0; index < count; index++) {
      jdbc.update(
          """
          INSERT INTO email_messages (id, kind, template_version, organization_id,
              recipient_user_id, recipient_address, subject_type, subject_id, dedupe_key, priority,
              state, available_at, expires_at, provider, provider_message_id, created_at, sent_at,
              terminal_at)
          VALUES (?, 'API_KEY_CREATED', 1, ?, ?, ?, 'API_KEY', ?, ?, 1, 'SENT', ?,
              ?::timestamptz + interval '23 hours', 'resend', ?, ?, ?, ?)
          """,
          UUID.randomUUID(),
          organization,
          recipient.id(),
          recipient.address(),
          UUID.randomUUID(),
          "API_KEY_CREATED:" + UUID.randomUUID() + ":" + recipient.id(),
          sent,
          sent,
          UUID.randomUUID().toString(),
          sent,
          sent,
          sent);
    }
  }

  /** The row of {@code id}, every column. */
  public Map<String, Object> row(UUID id) {
    return jdbc.queryForMap("SELECT * FROM email_messages WHERE id = ?", id);
  }

  /**
   * The row of {@code id} as one JSON text ({@code bytea} as hex), for whole-row comparisons that
   * {@code byte[]} identity would defeat.
   */
  public String snapshot(UUID id) {
    return jdbc.queryForObject(
        "SELECT to_jsonb(m)::text FROM email_messages m WHERE m.id = ?", String.class, id);
  }

  /** The state of {@code id}. */
  public String state(UUID id) {
    return jdbc.queryForObject("SELECT state FROM email_messages WHERE id = ?", String.class, id);
  }

  /** The number of rows in {@code state}. */
  public int count(String state) {
    Integer count =
        jdbc.queryForObject(
            "SELECT count(*) FROM email_messages WHERE state = ?", Integer.class, state);
    return count == null ? 0 : count;
  }

  /** The number of email rows. */
  public int count() {
    Integer count = jdbc.queryForObject("SELECT count(*) FROM email_messages", Integer.class);
    return count == null ? 0 : count;
  }

  /** A user who can receive mail: its ID and address. */
  public record Recipient(UUID id, String address) {}
}
