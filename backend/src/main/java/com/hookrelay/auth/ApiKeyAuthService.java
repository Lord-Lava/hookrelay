package com.hookrelay.auth;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Authenticates {@code X-Api-Key} values against {@code api_keys} (ADR-011, ADR-016). A key has the
 * form of {@link ApiKeyFormat}; the identity it yields names the key as its {@link ApiKeyActor}.
 *
 * <p>Every request runs the indexed key lookup, which excludes revoked keys, and a constant-time
 * hash comparison. {@code last_used_at} is sampled (remediation step R5.3, audit M-13): it is
 * rewritten only when it is unset or older than {@code hookrelay.auth.last-used-sampling-seconds},
 * so a key's row gets at most one new version per sampling window instead of one per request, and
 * it reads as "last seen, to within one sampling window". The write is best-effort telemetry and
 * never decides authentication.
 */
@Service
@Slf4j
public class ApiKeyAuthService {

  /** Smallest accepted {@code hookrelay.auth.last-used-sampling-seconds}. */
  public static final int MIN_SAMPLING_SECONDS = 1;

  /** Largest accepted {@code hookrelay.auth.last-used-sampling-seconds}. */
  public static final int MAX_SAMPLING_SECONDS = 3600;

  /** Counts {@code last_used_at} writes that failed while authentication still succeeded. */
  public static final String LAST_USED_WRITE_FAILURES = "hookrelay.auth.last_used_write_failures";

  /**
   * Rewrites {@code last_used_at} only when the stored value is unset or older than the sampling
   * window. Concurrent requests of one key serialise on the row lock; under READ COMMITTED every
   * waiter re-evaluates the predicate against the row version the first writer committed, finds it
   * inside the window and writes nothing. The {@code project_id} predicate keeps the write inside
   * the authenticated tenant.
   *
   * <p>The write commits asynchronously, like {@link ProjectRateLimiter}'s charge and for the same
   * reason (defect R9.2-GD3-GD1-POOL): the row is released without waiting for the WAL flush, so
   * requests of the key do not hold pooled connections behind a slow flush. A crash can lose the
   * last write; the next request makes it again.
   */
  private static final String SAMPLED_LAST_USED_UPDATE =
      """
      WITH asynchronous_commit AS MATERIALIZED (
        SELECT set_config('synchronous_commit', 'off', true))
      UPDATE api_keys SET last_used_at = now()
      FROM asynchronous_commit
      WHERE id = ? AND project_id = ? AND revoked_at IS NULL
        AND (last_used_at IS NULL OR last_used_at < now() - (? * interval '1 second'))
      """;

  private final JdbcTemplate jdbcTemplate;
  private final int samplingSeconds;
  private final Counter lastUsedWriteFailures;

  public ApiKeyAuthService(
      JdbcTemplate jdbcTemplate,
      MeterRegistry meterRegistry,
      @Value("${hookrelay.auth.last-used-sampling-seconds:60}") int samplingSeconds) {
    if (samplingSeconds < MIN_SAMPLING_SECONDS || samplingSeconds > MAX_SAMPLING_SECONDS) {
      throw new IllegalArgumentException(
          "hookrelay.auth.last-used-sampling-seconds must be between "
              + MIN_SAMPLING_SECONDS
              + " and "
              + MAX_SAMPLING_SECONDS
              + " but was "
              + samplingSeconds);
    }
    this.jdbcTemplate = jdbcTemplate;
    this.samplingSeconds = samplingSeconds;
    this.lastUsedWriteFailures =
        Counter.builder(LAST_USED_WRITE_FAILURES)
            .description("last_used_at writes that failed; authentication was not affected")
            .register(meterRegistry);
  }

  public Optional<ProjectIdentity> authenticate(String rawKey) {
    if (rawKey == null || rawKey.length() > ApiKeyFormat.MAX_LENGTH) {
      log.debug("Auth failed: null or too long key");
      return Optional.empty();
    }

    Matcher matcher = ApiKeyFormat.KEY_PATTERN.matcher(rawKey);
    if (!matcher.matches()) {
      log.debug("Auth failed: key pattern mismatch");
      return Optional.empty();
    }

    String prefix = matcher.group(1);
    Optional<ApiKeyRecord> keyRecord =
        jdbcTemplate.query(
            """
            SELECT k.id, k.key_hash, p.id AS project_id, p.organization_id
            FROM api_keys k
            JOIN projects p ON p.id = k.project_id
            WHERE k.key_prefix = ? AND k.revoked_at IS NULL
            """,
            rs -> {
              if (!rs.next()) {
                return Optional.empty();
              }
              return Optional.of(
                  new ApiKeyRecord(
                      rs.getObject("id", UUID.class),
                      rs.getString("key_hash").trim(),
                      new ProjectIdentity(
                          rs.getObject("organization_id", UUID.class),
                          rs.getObject("project_id", UUID.class),
                          new ApiKeyActor(rs.getObject("id", UUID.class)))));
            },
            prefix);

    if (keyRecord.isEmpty()) {
      log.debug("Auth failed: key not found in database");
      return Optional.empty();
    }

    ApiKeyRecord record = keyRecord.get();
    String providedHash = sha256(rawKey);
    boolean matches =
        MessageDigest.isEqual(
            record.keyHash().getBytes(StandardCharsets.US_ASCII),
            providedHash.getBytes(StandardCharsets.US_ASCII));
    if (!matches) {
      log.debug("Auth failed: hash mismatch");
      return Optional.empty();
    }

    // Do not execute a second statement while the key lookup ResultSet is open.
    recordUse(record);
    return Optional.of(record.identity());
  }

  /**
   * Writes the sampled {@code last_used_at}. Zero updated rows is the normal outcome inside a
   * sampling window and is not an authentication failure.
   *
   * <p>Revocation is enforced per request by the lookup's {@code revoked_at IS NULL} predicate, not
   * by this write. A key revoked after this request's lookup committed but before this statement
   * runs (a window of microseconds, one statement apart) still completes this one request; every
   * later request is rejected by the lookup. The {@code revoked_at IS NULL} predicate here only
   * stops the write from touching a revoked row.
   *
   * <p>A {@link DataAccessException} from this statement is deliberately not propagated (AGENTS.md
   * section 10): {@code last_used_at} is informational telemetry, the key has already been proven
   * valid and unrevoked, and failing the request would couple authentication to the writability of
   * one hot row (audit M-13). The failure is counted and logged with the key id and exception class
   * only: the exception message can carry PostgreSQL's failing-row detail, which includes the key
   * hash.
   *
   * <p>Inside a caller's transaction the write is left out: it would make that transaction's commit
   * asynchronous. Admission authenticates outside one.
   */
  private void recordUse(ApiKeyRecord record) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      return;
    }
    try {
      jdbcTemplate.update(
          SAMPLED_LAST_USED_UPDATE, record.id(), record.identity().projectId(), samplingSeconds);
    } catch (DataAccessException failure) {
      lastUsedWriteFailures.increment();
      log.warn(
          "last_used_at write failed for api key {} ({}); authentication continues",
          record.id(),
          failure.getClass().getSimpleName());
    }
  }

  public static String sha256(String value) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 is unavailable", impossible);
    }
  }

  private record ApiKeyRecord(UUID id, String keyHash, ProjectIdentity identity) {}
}
