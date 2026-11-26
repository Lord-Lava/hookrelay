package com.hookrelay.endpoint.application;

import com.hookrelay.security.SigningSecretService;
import com.hookrelay.security.SigningSecretService.EncryptedSecret;
import com.hookrelay.security.SigningSecretService.SecretBinding;
import com.hookrelay.security.SigningUnavailableException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Re-encrypts endpoint signing secrets that are not in the current format under the current key:
 * legacy format-1 rows (no additional authenticated data) and rows under a retired key version
 * (audit M-20, M-21; ADR-010).
 *
 * <p>The job walks nondeleted endpoints in id order (keyset pagination) and commits one short
 * transaction per batch. Each batch locks its rows with {@code FOR UPDATE SKIP LOCKED}, so it never
 * waits: a row that a concurrent rotation holds is skipped and picked up by the next run. Each row
 * is decrypted with its stored key version and format, encrypted again with the current key in the
 * current format bound to (project id, endpoint id), and written back with a project-scoped {@code
 * UPDATE}. The plaintext secret does not change, so no audit row is written. The transaction does
 * no network I/O and locks only {@code endpoints} rows, which is compatible with the canonical lock
 * order ({@code endpoint_dispatch_controls}, then {@code endpoints}, then {@code deliveries}).
 *
 * <p>A row that cannot be decrypted (unknown key version, failed tag check, malformed values) is
 * counted, logged with its endpoint id and key version only, and left unchanged; the cursor moves
 * past it, so the loop always ends. The job is idempotent and resumable: a second run finds nothing
 * to do, and a run interrupted after some batches resumes where the committed batches left off.
 */
@Service
public class SigningSecretReencryptionService {

  public static final int DEFAULT_BATCH_SIZE = 100;
  public static final int MAX_BATCH_SIZE = 500;

  /** Most undecryptable endpoint ids a report lists; the count is always exact. */
  public static final int MAX_REPORTED_IDS = 100;

  private static final Logger log = LoggerFactory.getLogger(SigningSecretReencryptionService.class);

  /**
   * Start of the keyset cursor. Endpoint ids are random (version 4) UUIDs, which are never the nil
   * UUID, so {@code id > nil} selects every row.
   */
  private static final UUID CURSOR_START = new UUID(0L, 0L);

  private static final Pattern LOGGABLE_KEY_VERSION = Pattern.compile("[A-Za-z0-9_-]{1,32}");

  // Fleet-wide on purpose (operator job); every UPDATE below carries the row's project_id.
  private static final String SELECT_PENDING =
      """
      SELECT id, project_id, signing_secret_ciphertext, signing_secret_nonce,
             signing_secret_key_version, signing_secret_format
      FROM endpoints
      WHERE deleted_at IS NULL AND signing_secret_nonce IS NOT NULL
        AND (signing_secret_format <> ? OR signing_secret_key_version <> ?)
        AND id > ?
      ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED
      """;

  private static final String UPDATE_CIPHERTEXT =
      """
      UPDATE endpoints SET signing_secret_ciphertext = ?, signing_secret_nonce = ?,
        signing_secret_key_version = ?, signing_secret_format = ?, updated_at = now()
      WHERE id = ? AND project_id = ?
      """;

  private final JdbcTemplate jdbcTemplate;
  private final TransactionTemplate transactions;
  private final SigningSecretService signingSecretService;

  public SigningSecretReencryptionService(
      JdbcTemplate jdbcTemplate,
      TransactionTemplate transactions,
      SigningSecretService signingSecretService) {
    this.jdbcTemplate = jdbcTemplate;
    this.transactions = transactions;
    this.signingSecretService = signingSecretService;
  }

  /** Runs {@link #reencryptPending(int)} with {@value #DEFAULT_BATCH_SIZE} rows per batch. */
  public Report reencryptPending() {
    return reencryptPending(DEFAULT_BATCH_SIZE);
  }

  /**
   * Re-encrypts every pending row, one transaction per batch of at most {@code batchSize} rows.
   *
   * @param batchSize rows per batch, 1 to {@value #MAX_BATCH_SIZE}
   * @throws IllegalArgumentException when {@code batchSize} is out of range
   * @throws IllegalStateException when called inside a transaction
   * @throws SigningUnavailableException when no encryption key is configured
   */
  public Report reencryptPending(int batchSize) {
    if (batchSize < 1 || batchSize > MAX_BATCH_SIZE) {
      throw new IllegalArgumentException("batchSize must be between 1 and " + MAX_BATCH_SIZE);
    }
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "Re-encryption commits per batch and must not join a caller's transaction");
    }
    if (!signingSecretService.isConfigured()) {
      throw new SigningUnavailableException();
    }
    Target target =
        new Target(signingSecretService.currentFormat(), signingSecretService.currentKeyVersion());
    int scanned = 0;
    int reencrypted = 0;
    List<UUID> undecryptable = new ArrayList<>();
    UUID cursor = CURSOR_START;
    while (true) {
      UUID after = cursor;
      BatchResult batch = transactions.execute(status -> reencryptBatch(target, after, batchSize));
      scanned += batch.scanned();
      reencrypted += batch.reencrypted();
      undecryptable.addAll(batch.undecryptable());
      if (batch.scanned() < batchSize) {
        break;
      }
      cursor = batch.lastId();
    }
    List<UUID> reported =
        undecryptable.subList(0, Math.min(undecryptable.size(), MAX_REPORTED_IDS));
    return new Report(scanned, reencrypted, undecryptable.size(), reported);
  }

  private BatchResult reencryptBatch(Target target, UUID after, int batchSize) {
    List<PendingRow> rows =
        jdbcTemplate.query(
            SELECT_PENDING,
            (rs, rowNum) ->
                new PendingRow(
                    rs.getObject("id", UUID.class),
                    rs.getObject("project_id", UUID.class),
                    new EncryptedSecret(
                        rs.getString("signing_secret_ciphertext"),
                        rs.getBytes("signing_secret_nonce"),
                        rs.getString("signing_secret_key_version"),
                        rs.getInt("signing_secret_format"))),
            target.format(),
            target.keyVersion(),
            after,
            batchSize);
    int reencrypted = 0;
    List<UUID> undecryptable = new ArrayList<>();
    for (PendingRow row : rows) {
      SecretBinding binding = new SecretBinding(row.projectId(), row.id());
      String plaintext;
      try {
        plaintext = signingSecretService.decrypt(row.stored(), binding);
      } catch (IllegalStateException | IllegalArgumentException exception) {
        // Never log the exception: messages of decoding failures are not guaranteed free of
        // ciphertext. The endpoint id and key version identify the row for the operator.
        log.warn(
            "Signing secret of endpoint {} (key version {}) cannot be decrypted; row left unchanged",
            row.id(),
            loggableKeyVersion(row.stored().keyVersion()));
        undecryptable.add(row.id());
        continue;
      }
      EncryptedSecret fresh = signingSecretService.encrypt(plaintext, binding);
      int updated =
          jdbcTemplate.update(
              UPDATE_CIPHERTEXT,
              fresh.ciphertext(),
              fresh.nonce(),
              fresh.keyVersion(),
              fresh.format(),
              row.id(),
              row.projectId());
      if (updated != 1) {
        // The row is locked by this transaction, so it cannot vanish; roll the batch back.
        throw new IllegalStateException("Locked endpoint row was not updated: " + row.id());
      }
      reencrypted++;
    }
    UUID lastId = rows.isEmpty() ? after : rows.getLast().id();
    return new BatchResult(rows.size(), reencrypted, undecryptable, lastId);
  }

  /** Key versions come from the database; log only well-formed ones. */
  private static String loggableKeyVersion(String keyVersion) {
    return keyVersion != null && LOGGABLE_KEY_VERSION.matcher(keyVersion).matches()
        ? keyVersion
        : "<malformed>";
  }

  /**
   * Outcome of one run.
   *
   * @param scanned pending rows read (re-encrypted plus undecryptable)
   * @param reencrypted rows written in the current format under the current key
   * @param undecryptable rows left unchanged because they could not be decrypted
   * @param undecryptableEndpointIds ids of the first {@value #MAX_REPORTED_IDS} undecryptable rows
   */
  public record Report(
      int scanned, int reencrypted, int undecryptable, List<UUID> undecryptableEndpointIds) {
    public Report {
      undecryptableEndpointIds = List.copyOf(undecryptableEndpointIds);
    }
  }

  private record Target(int format, String keyVersion) {}

  private record PendingRow(UUID id, UUID projectId, EncryptedSecret stored) {}

  private record BatchResult(int scanned, int reencrypted, List<UUID> undecryptable, UUID lastId) {}
}
