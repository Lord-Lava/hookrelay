package com.hookrelay.testsupport.email;

import com.hookrelay.security.EmailContentCipher;
import com.hookrelay.security.EmailContentCipher.EncryptedContent;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads what an invitee would find in their mailbox from the email outbox ({@code
 * docs/EMAIL_PLAN.md} E3): the stored, encrypted envelope of an invitation's {@code INVITATION} or
 * {@code INVITATION_REMINDER} message, decrypted with the context's cipher. Since E3 the accept
 * link reaches the invitee by email only, so HTTP tests that accept an invitation they created read
 * its token here; the context must have email enabled (a cancelled message holds no content).
 */
public final class InvitationMailbox {

  private static final Pattern TOKEN = Pattern.compile("#token=(hri_[A-Za-z0-9_-]{43})");
  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private final JdbcTemplate jdbc;
  private final EmailContentCipher cipher;

  public InvitationMailbox(JdbcTemplate jdbc, EmailContentCipher cipher) {
    this.jdbc = jdbc;
    this.cipher = cipher;
  }

  /** The stored envelope of the invitation's message of {@code kind}, as its JSON document. */
  public JsonNode envelope(UUID invitationId, String kind) {
    List<Map<String, Object>> rows =
        jdbc.queryForList(
            "SELECT id, content_ciphertext, content_nonce, content_key_version FROM email_messages"
                + " WHERE subject_type = 'INVITATION' AND subject_id = ? AND kind = ?"
                + " ORDER BY created_at DESC LIMIT 1",
            invitationId,
            kind);
    if (rows.isEmpty() || rows.getFirst().get("content_ciphertext") == null) {
      throw new IllegalStateException("No stored " + kind + " email for the invitation");
    }
    Map<String, Object> row = rows.getFirst();
    byte[] plaintext =
        cipher.decrypt(
            (UUID) row.get("id"),
            new EncryptedContent(
                (byte[]) row.get("content_ciphertext"),
                (byte[]) row.get("content_nonce"),
                (String) row.get("content_key_version")));
    return MAPPER.readTree(plaintext);
  }

  /** The accept token of the invitation's email (the text part's link). */
  public String token(UUID invitationId) {
    return tokenIn(envelope(invitationId, "INVITATION").path("text").asString());
  }

  /** The accept token in {@code text}. */
  public static String tokenIn(String text) {
    Matcher matcher = TOKEN.matcher(text);
    if (!matcher.find()) {
      throw new IllegalStateException("No accept link in the email");
    }
    return matcher.group(1);
  }
}
