package com.hookrelay.endpoint.application;

import com.hookrelay.security.SigningSecretService;
import com.hookrelay.security.SigningSecretService.EncryptedSecret;
import com.hookrelay.security.SigningSecretService.SecretBinding;
import com.hookrelay.security.SigningUnavailableException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Re-encrypts endpoint signing secrets that are not in the current format under the current key:
 * legacy format-1 rows (no additional authenticated data) and rows under a retired key version
 * (audit M-20, M-21; ADR-010).
 *
 * <p>The job walks nondeleted endpoints in id order (keyset pagination) and commits one short
 * transaction per batch. Each batch locks its rows with {@code FOR NO KEY UPDATE SKIP LOCKED}, so
 * it never waits: a row that a concurrent rotation holds is skipped and picked up by the next run.
 * The lock mode is the one endpoint mutations take (it changes no key of the row), so a batch does
 * not hold up the foreign-key checks of fan-out inserts for its endpoints (ADR-019 amendment of
 * 2026-12-15). Each row is decrypted with its stored key version and format, encrypted again with
 * the current key in the current format bound to (project id, endpoint id), and written back with a
 * project-scoped {@code UPDATE} that matches only the exact ciphertext the job decrypted (a second
 * fence behind the row lock). The plaintext secret does not change, so no audit row is written. The
 * transaction does no network I/O and locks only {@code endpoints} rows, which is compatible with
 * the canonical lock order ({@code endpoint_dispatch_controls}, then {@code endpoints}, then {@code
 * deliveries}).
 *
 * <p>Failures are handled in two ways:
 *
 * <ul>
 *   <li>Any failure while one row is decrypted or encrypted again (unknown or missing key version,
 *       failed tag check, malformed values, a blank secret, or an unexpected runtime exception) is
 *       confined to that row: no SQL has run for it yet, so the batch continues. The row is counted
 *       as undecryptable, logged at WARN with its endpoint id, key version and exception class, and
 *       left unchanged; the cursor moves past it, so one bad row never blocks the others.
 *   <li>A failed write aborts the PostgreSQL transaction, so the batch cannot continue. The run
 *       stops loudly: an ERROR names the endpoint id and the exception class, the batch rolls back
 *       as a whole, and the exception propagates. Committed batches stay re-encrypted.
 * </ul>
 *
 * <p>Exception messages are never logged: decoding, decryption and database messages are not
 * guaranteed free of ciphertext. The job is idempotent and resumable: a second run finds nothing to
 * do, and a run that stopped resumes where the committed batches left off.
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
  // IS DISTINCT FROM: a row without a key version is pending too, whatever its format.
  private static final String SELECT_PENDING =
      """
      SELECT id, project_id, signing_secret_ciphertext, signing_secret_nonce,
             signing_secret_key_version, signing_secret_format
      FROM endpoints
      WHERE deleted_at IS NULL AND signing_secret_nonce IS NOT NULL
        AND (signing_secret_format <> ? OR signing_secret_key_version IS DISTINCT FROM ?)
        AND id > ?
      ORDER BY id LIMIT ? FOR NO KEY UPDATE SKIP LOCKED
      """;

  // Fleet-wide read-only verification scan of every nondeleted signed endpoint.
  private static final String SELECT_ALL_SIGNED =
      """
      SELECT id, project_id, signing_secret_ciphertext, signing_secret_nonce,
             signing_secret_key_version, signing_secret_format
      FROM endpoints
      WHERE deleted_at IS NULL AND signing_secret_nonce IS NOT NULL
        AND id > ?
      ORDER BY id LIMIT ?
      """;

  private static final RowMapper<PendingRow> ENDPOINT_ROW_MAPPER =
      (rs, rowNum) ->
          new PendingRow(
              rs.getObject("id", UUID.class),
              rs.getObject("project_id", UUID.class),
              new EncryptedSecret(
                  rs.getString("signing_secret_ciphertext"),
                  rs.getBytes("signing_secret_nonce"),
                  rs.getString("signing_secret_key_version"),
                  rs.getInt("signing_secret_format")));

  // Tenant predicate plus a compare-and-set fence on the values the job read and decrypted.
  private static final String UPDATE_CIPHERTEXT =
      """
      UPDATE endpoints SET signing_secret_ciphertext = ?, signing_secret_nonce = ?,
        signing_secret_key_version = ?, signing_secret_format = ?, updated_at = now()
      WHERE id = ? AND project_id = ? AND deleted_at IS NULL
        AND signing_secret_ciphertext = ? AND signing_secret_nonce = ?
        AND signing_secret_key_version = ? AND signing_secret_format = ?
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

  /** Runs {@link #verifyAll(int)} with {@value #DEFAULT_BATCH_SIZE} rows per batch. */
  public VerifyReport verifyAll() {
    return verifyAll(DEFAULT_BATCH_SIZE);
  }

  /**
   * Read-only verification across every nondeleted signed endpoint in keyset batches of at most
   * {@code batchSize} rows, without locking or writing. Reports exact failure count and the first
   * {@value #MAX_REPORTED_IDS} undecryptable endpoint ids in id order.
   *
   * @param batchSize rows per batch, 1 to {@value #MAX_BATCH_SIZE}
   * @throws IllegalArgumentException when {@code batchSize} is out of range
   * @throws SigningUnavailableException when no encryption key is configured
   */
  public VerifyReport verifyAll(int batchSize) {
    requireValidBatchSize(batchSize);
    requireConfigured();
    int scanned = 0;
    int undecryptableCount = 0;
    // Bounded: only the first MAX_REPORTED_IDS ids are kept, however many rows fail.
    List<UUID> undecryptableIds = new ArrayList<>();
    UUID cursor = CURSOR_START;
    while (true) {
      List<PendingRow> rows =
          jdbcTemplate.query(SELECT_ALL_SIGNED, ENDPOINT_ROW_MAPPER, cursor, batchSize);
      scanned += rows.size();
      for (PendingRow row : rows) {
        if (!canDecrypt(row)) {
          undecryptableCount++;
          appendBoundedId(undecryptableIds, row.id());
        }
      }
      if (rows.size() < batchSize) {
        break;
      }
      cursor = rows.getLast().id();
    }
    return new VerifyReport(scanned, undecryptableCount, undecryptableIds);
  }

  /**
   * Re-encrypts every pending row, one transaction per batch of at most {@code batchSize} rows.
   *
   * @param batchSize rows per batch, 1 to {@value #MAX_BATCH_SIZE}
   * @throws IllegalArgumentException when {@code batchSize} is out of range
   * @throws IllegalStateException when called inside a transaction, or when a locked row changed
   *     before it was written (its batch rolls back)
   * @throws SigningUnavailableException when no encryption key is configured
   * @throws DataAccessException when a write fails (its batch rolls back; earlier batches stay)
   */
  public Report reencryptPending(int batchSize) {
    requireValidBatchSize(batchSize);
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "Re-encryption commits per batch and must not join a caller's transaction");
    }
    requireConfigured();
    Target target =
        new Target(signingSecretService.currentFormat(), signingSecretService.currentKeyVersion());
    int scanned = 0;
    int reencrypted = 0;
    int undecryptableCount = 0;
    // Bounded: only the first MAX_REPORTED_IDS ids are kept, however many rows fail.
    List<UUID> undecryptableIds = new ArrayList<>();
    UUID cursor = CURSOR_START;
    while (true) {
      UUID after = cursor;
      BatchResult batch = transactions.execute(status -> reencryptBatch(target, after, batchSize));
      scanned += batch.scanned();
      reencrypted += batch.reencrypted();
      undecryptableCount += batch.undecryptable().size();
      for (UUID id : batch.undecryptable()) {
        appendBoundedId(undecryptableIds, id);
      }
      if (batch.scanned() < batchSize) {
        break;
      }
      cursor = batch.lastId();
    }
    return new Report(scanned, reencrypted, undecryptableCount, undecryptableIds);
  }

  private void requireValidBatchSize(int batchSize) {
    if (batchSize < 1 || batchSize > MAX_BATCH_SIZE) {
      throw new IllegalArgumentException("batchSize must be between 1 and " + MAX_BATCH_SIZE);
    }
  }

  private void requireConfigured() {
    if (!signingSecretService.isConfigured()) {
      throw new SigningUnavailableException();
    }
  }

  private static void appendBoundedId(List<UUID> target, UUID id) {
    if (target.size() < MAX_REPORTED_IDS) {
      target.add(id);
    }
  }

  private BatchResult reencryptBatch(Target target, UUID after, int batchSize) {
    List<PendingRow> rows =
        jdbcTemplate.query(
            SELECT_PENDING,
            ENDPOINT_ROW_MAPPER,
            target.format(),
            target.keyVersion(),
            after,
            batchSize);
    int reencrypted = 0;
    List<UUID> undecryptable = new ArrayList<>();
    for (PendingRow row : rows) {
      Optional<EncryptedSecret> fresh = reencrypt(row);
      if (fresh.isEmpty()) {
        undecryptable.add(row.id());
        continue;
      }
      write(row, fresh.get());
      reencrypted++;
    }
    UUID lastId = rows.isEmpty() ? after : rows.getLast().id();
    return new BatchResult(rows.size(), reencrypted, undecryptable, lastId);
  }

  /**
   * Decrypts the row with its stored key version and format and discards the plaintext immediately.
   * Logs per-row failures at WARN without plaintext, ciphertext or exception message.
   */
  private boolean canDecrypt(PendingRow row) {
    SecretBinding binding = new SecretBinding(row.projectId(), row.id());
    try {
      signingSecretService.decrypt(row.stored(), binding);
      return true;
    } catch (RuntimeException exception) {
      // Never log the exception or its message (not guaranteed free of ciphertext); key version is
      // sanitised via loggableKeyVersion.
      log.warn(
          "Signing secret verification failed for endpoint {} (key version {}, format {}, {})",
          row.id(),
          loggableKeyVersion(row.stored().keyVersion()),
          row.stored().format(),
          exception.getClass().getName());
      return false;
    }
  }

  /**
   * Decrypts the row with its stored key version and format and encrypts the plaintext again with
   * the current key, bound to the row; empty when either step fails.
   */
  private Optional<EncryptedSecret> reencrypt(PendingRow row) {
    SecretBinding binding = new SecretBinding(row.projectId(), row.id());
    try {
      String plaintext = signingSecretService.decrypt(row.stored(), binding);
      return Optional.of(signingSecretService.encrypt(plaintext, binding));
    } catch (RuntimeException exception) {
      // Per-row boundary: no SQL has run for this row, so the batch can continue without it, and
      // one bad row must never block the fleet's migration. Never log the exception or its
      // message (not guaranteed free of ciphertext); the class tells the operator what failed.
      log.warn(
          "Signing secret of endpoint {} (key version {}) cannot be re-encrypted ({}); row left"
              + " unchanged",
          row.id(),
          loggableKeyVersion(row.stored().keyVersion()),
          exception.getClass().getName());
      return Optional.empty();
    }
  }

  /**
   * Writes the fresh ciphertext. A failed statement aborts the PostgreSQL transaction, so the batch
   * cannot continue: the failure is logged with the endpoint id and propagates, and the batch rolls
   * back.
   */
  private void write(PendingRow row, EncryptedSecret fresh) {
    EncryptedSecret read = row.stored();
    int updated;
    try {
      updated =
          jdbcTemplate.update(
              UPDATE_CIPHERTEXT,
              fresh.ciphertext(),
              fresh.nonce(),
              fresh.keyVersion(),
              fresh.format(),
              row.id(),
              row.projectId(),
              read.ciphertext(),
              read.nonce(),
              read.keyVersion(),
              read.format());
    } catch (DataAccessException exception) {
      // The message can quote the failing row (ciphertext included): log its class only.
      log.error(
          "Signing secret re-encryption stopped at endpoint {} ({}); its batch was rolled back",
          row.id(),
          exception.getClass().getName());
      throw exception;
    }
    if (updated != 1) {
      // The row is locked by this transaction, so it cannot change or vanish; if it did anyway,
      // never overwrite a secret the job did not read.
      log.error(
          "Signing secret re-encryption stopped at endpoint {}: the row changed after it was"
              + " locked; its batch was rolled back",
          row.id());
      throw new IllegalStateException("Endpoint row changed after it was locked: " + row.id());
    }
  }

  /** Key versions come from the database; log only well-formed ones. */
  private static String loggableKeyVersion(String keyVersion) {
    if (keyVersion == null) {
      return "<none>";
    }
    return LOGGABLE_KEY_VERSION.matcher(keyVersion).matches() ? keyVersion : "<malformed>";
  }

  /**
   * Outcome of one run.
   *
   * @param scanned pending rows read (re-encrypted plus undecryptable)
   * @param reencrypted rows written in the current format under the current key
   * @param undecryptable rows left unchanged because they could not be decrypted or encrypted again
   *     (exact count)
   * @param undecryptableEndpointIds ids of the first {@value #MAX_REPORTED_IDS} undecryptable rows
   *     in id order
   */
  public record Report(
      int scanned, int reencrypted, int undecryptable, List<UUID> undecryptableEndpointIds) {
    public Report {
      undecryptableEndpointIds = List.copyOf(undecryptableEndpointIds);
    }
  }

  /**
   * Outcome of one read-only verification run.
   *
   * @param scanned nondeleted signed rows checked
   * @param undecryptable rows that could not be decrypted (exact count)
   * @param undecryptableEndpointIds ids of the first {@value #MAX_REPORTED_IDS} undecryptable rows
   *     in id order
   */
  public record VerifyReport(int scanned, int undecryptable, List<UUID> undecryptableEndpointIds) {
    public VerifyReport {
      undecryptableEndpointIds = List.copyOf(undecryptableEndpointIds);
    }
  }

  private record Target(int format, String keyVersion) {}

  private record PendingRow(UUID id, UUID projectId, EncryptedSecret stored) {}

  private record BatchResult(int scanned, int reencrypted, List<UUID> undecryptable, UUID lastId) {}
}
