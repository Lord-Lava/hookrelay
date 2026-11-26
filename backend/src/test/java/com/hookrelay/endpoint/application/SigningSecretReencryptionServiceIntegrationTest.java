package com.hookrelay.endpoint.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.endpoint.application.SigningSecretReencryptionService.Report;
import com.hookrelay.security.AesGcmSigningSecretService;
import com.hookrelay.security.SigningProperties;
import com.hookrelay.security.SigningSecretService.EncryptedSecret;
import com.hookrelay.security.SigningSecretService.SecretBinding;
import com.hookrelay.security.SigningUnavailableException;
import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.crypto.LegacyFormatCipher;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The signing-secret re-encryption job against real PostgreSQL (Flyway to the latest version).
 *
 * <p>The job under test runs with current key {@code v2} and the retired key {@code v1} in its
 * keyring. Rows are seeded by SQL: legacy format-1 rows through the test-only {@link
 * LegacyFormatCipher}, format-2 rows under the old key through a service whose current key is
 * {@code v1}. All keys and plaintexts are synthetic.
 */
@ExtendWith(OutputCaptureExtension.class)
class SigningSecretReencryptionServiceIntegrationTest {

  private static final String KEY_V1 = syntheticKey(0x10);
  private static final String KEY_V2 = syntheticKey(0x30);
  private static final String PLAINTEXT = "whsec_reencryption_fixture_plaintext";
  private static final Instant SEEDED_AT = Instant.parse("2026-01-01T00:00:00Z");
  private static final long LOCK_BOUND_SECONDS = 10;

  private static IsolatedDatabase database;
  private static DriverManagerDataSource source;
  private static JdbcTemplate jdbc;

  private AesGcmSigningSecretService oldKeyService;
  private AesGcmSigningSecretService currentService;
  private SigningSecretReencryptionService reencryption;
  private UUID organizationId;
  private UUID projectId;

  @BeforeAll
  static void migrateDatabase() {
    database = SharedContainers.newDatabase("reencrypt");
    source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).load().migrate();
    jdbc = new JdbcTemplate(source);
  }

  @BeforeEach
  void setUp() {
    oldKeyService = new AesGcmSigningSecretService(KEY_V1, "v1");
    oldKeyService.afterPropertiesSet();
    currentService =
        new AesGcmSigningSecretService(new SigningProperties(KEY_V2, "v2", Map.of("v1", KEY_V1)));
    currentService.afterPropertiesSet();
    reencryption =
        new SigningSecretReencryptionService(
            jdbc,
            new TransactionTemplate(new DataSourceTransactionManager(source)),
            currentService);
    organizationId = UUID.randomUUID();
    projectId = newProject();
  }

  @AfterEach
  void cleanUp() {
    jdbc.update("DELETE FROM endpoints");
    jdbc.update("DELETE FROM projects");
    jdbc.update("DELETE FROM organizations");
  }

  // ==================== RE-ENCRYPTION TESTS ====================

  @Test
  void
      givenLegacyFormatOneRowUnderOldKey_whenReencryptPending_thenFormatTwoCurrentKeyAndSamePlaintext() {
    // Given
    UUID endpointId = UUID.randomUUID();
    EncryptedSecret legacy = LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT);
    insertEndpoint(projectId, endpointId, legacy, null);

    // When
    Report report = reencryption.reencryptPending(100);

    // Then
    assertThat(report).isEqualTo(new Report(1, 1, 0, List.of()));
    StoredRow row = row(endpointId);
    assertThat(row.secret().format()).isEqualTo(2);
    assertThat(row.secret().keyVersion()).isEqualTo("v2");
    assertThat(row.secret().ciphertext()).isNotEqualTo(legacy.ciphertext());
    assertThat(row.secret().nonce()).isNotEqualTo(legacy.nonce());
    assertThat(row.updatedAt()).isAfter(SEEDED_AT);
    assertThat(currentService.decrypt(row.secret(), binding(projectId, endpointId)))
        .isEqualTo(PLAINTEXT);
    assertThatThrownBy(
            () -> currentService.decrypt(row.secret(), binding(projectId, UUID.randomUUID())))
        .isInstanceOf(IllegalStateException.class);
    assertThat(reencryption.reencryptPending(100)).isEqualTo(new Report(0, 0, 0, List.of()));
  }

  @Test
  void givenFormatTwoRowUnderOldKey_whenReencryptPending_thenCurrentKeyAndSamePlaintext() {
    // Given
    UUID endpointId = UUID.randomUUID();
    EncryptedSecret underOldKey = oldKeyService.encrypt(PLAINTEXT, binding(projectId, endpointId));
    insertEndpoint(projectId, endpointId, underOldKey, null);

    // When
    Report report = reencryption.reencryptPending();

    // Then
    assertThat(underOldKey.format()).isEqualTo(2);
    assertThat(report).isEqualTo(new Report(1, 1, 0, List.of()));
    StoredRow row = row(endpointId);
    assertThat(row.secret().format()).isEqualTo(2);
    assertThat(row.secret().keyVersion()).isEqualTo("v2");
    assertThat(row.secret().ciphertext()).isNotEqualTo(underOldKey.ciphertext());
    assertThat(currentService.decrypt(row.secret(), binding(projectId, endpointId)))
        .isEqualTo(PLAINTEXT);
    assertThatThrownBy(() -> oldKeyService.decrypt(row.secret(), binding(projectId, endpointId)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Unsupported key version: v2");
  }

  @Test
  void givenUndecryptableRow_whenReencryptPending_thenCountedSkippedAndUnchanged(
      CapturedOutput output) {
    // Given: an unknown key version, a failed tag check, a malformed key label and one good row
    UUID unknownVersion = UUID.randomUUID();
    UUID tamperedTag = UUID.randomUUID();
    UUID malformedLabel = UUID.randomUUID();
    UUID good = UUID.randomUUID();
    EncryptedSecret underUnknownVersion = LegacyFormatCipher.encrypt(KEY_V1, "v9", PLAINTEXT);
    EncryptedSecret tampered =
        flipLastByte(oldKeyService.encrypt(PLAINTEXT, binding(projectId, tamperedTag)));
    EncryptedSecret underMalformedLabel =
        LegacyFormatCipher.encrypt(KEY_V1, "v1\nforged log line", PLAINTEXT);
    insertEndpoint(projectId, unknownVersion, underUnknownVersion, null);
    insertEndpoint(projectId, tamperedTag, tampered, null);
    insertEndpoint(projectId, malformedLabel, underMalformedLabel, null);
    insertEndpoint(projectId, good, LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);
    List<StoredRow> before = List.of(row(unknownVersion), row(tamperedTag), row(malformedLabel));

    // When
    Report report = reencryption.reencryptPending(100);

    // Then
    assertThat(report.scanned()).isEqualTo(4);
    assertThat(report.reencrypted()).isEqualTo(1);
    assertThat(report.undecryptable()).isEqualTo(3);
    assertThat(report.undecryptableEndpointIds())
        .containsExactlyInAnyOrder(unknownVersion, tamperedTag, malformedLabel);
    assertThat(List.of(row(unknownVersion), row(tamperedTag), row(malformedLabel)))
        .usingRecursiveFieldByFieldElementComparator()
        .isEqualTo(before);
    assertThat(row(good).secret().keyVersion()).isEqualTo("v2");
    // Then: the WARN names endpoint ids and well-formed key versions only
    assertThat(output.getOut())
        .contains("Signing secret of endpoint " + unknownVersion + " (key version v9)")
        .contains("Signing secret of endpoint " + tamperedTag + " (key version v1)")
        .contains("Signing secret of endpoint " + malformedLabel + " (key version <malformed>)")
        .doesNotContain("forged log line")
        .doesNotContain(underUnknownVersion.ciphertext())
        .doesNotContain(tampered.ciphertext())
        .doesNotContain(PLAINTEXT)
        .doesNotContain(KEY_V1)
        .doesNotContain(KEY_V2);
    // Then: the rows stay pending, and a second run terminates with the same count
    assertThat(reencryption.reencryptPending(100))
        .isEqualTo(new Report(3, 0, 3, report.undecryptableEndpointIds()));
  }

  @Test
  void givenAlreadyCurrentRows_whenReencryptPending_thenNoChanges() {
    // Given
    List<UUID> ids = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    for (UUID id : ids) {
      insertEndpoint(
          projectId, id, currentService.encrypt(PLAINTEXT, binding(projectId, id)), null);
    }
    List<StoredRow> before = ids.stream().map(this::row).toList();

    // When
    Report report = reencryption.reencryptPending(2);

    // Then
    assertThat(report).isEqualTo(new Report(0, 0, 0, List.of()));
    assertThat(ids.stream().map(this::row).toList())
        .usingRecursiveFieldByFieldElementComparator()
        .isEqualTo(before);
    assertThat(before).allSatisfy(row -> assertThat(row.updatedAt()).isEqualTo(SEEDED_AT));
  }

  @Test
  void givenSoftDeletedRow_whenReencryptPending_thenUntouched() {
    // Given
    UUID deleted = UUID.randomUUID();
    UUID live = UUID.randomUUID();
    insertEndpoint(
        projectId, deleted, LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), SEEDED_AT);
    insertEndpoint(projectId, live, LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);
    StoredRow deletedBefore = row(deleted);

    // When
    Report report = reencryption.reencryptPending(100);

    // Then
    assertThat(report).isEqualTo(new Report(1, 1, 0, List.of()));
    assertThat(row(deleted)).usingRecursiveComparison().isEqualTo(deletedBefore);
    assertThat(row(deleted).secret().format()).isEqualTo(1);
    assertThat(row(live).secret().format()).isEqualTo(2);
  }

  /** Endpoints that never had a secret (no nonce; V6 disabled them) are not pending. */
  @Test
  void givenUnsignedRow_whenReencryptPending_thenUntouched() {
    // Given
    UUID unsigned = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO endpoints(id, project_id, url, signing_secret_ciphertext, enabled,
                              created_at, updated_at)
        VALUES (?, ?, ?, '', false, ?, ?)
        """,
        unsigned,
        projectId,
        "https://8.8.8.8/unsigned/" + unsigned,
        Timestamp.from(SEEDED_AT),
        Timestamp.from(SEEDED_AT));

    // When
    Report report = reencryption.reencryptPending(100);

    // Then
    assertThat(report).isEqualTo(new Report(0, 0, 0, List.of()));
    assertThat(
            jdbc.queryForObject(
                    "SELECT updated_at FROM endpoints WHERE id = ? AND project_id = ?",
                    Timestamp.class,
                    unsigned,
                    projectId)
                .toInstant())
        .isEqualTo(SEEDED_AT);
  }

  /**
   * A second connection holds the row lock exactly as {@code rotateSigningSecret} takes it while
   * the job runs. The job must not wait for it ({@code SKIP LOCKED}); the bounded future fails the
   * test instead of hanging if it did. The skipped row is migrated by the next run.
   */
  @Test
  void givenRowLockedByConcurrentRotation_whenReencryptPending_thenSkippedAndProcessedOnNextRun()
      throws Exception {
    // Given
    UUID locked = UUID.randomUUID();
    UUID free = UUID.randomUUID();
    insertEndpoint(projectId, locked, LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);
    insertEndpoint(projectId, free, LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);
    StoredRow lockedBefore = row(locked);
    Report firstRun;
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try (Connection rotation =
        DriverManager.getConnection(database.jdbcUrl(), database.username(), database.password())) {
      rotation.setAutoCommit(false);
      assertThat(lockRowForRotation(rotation, locked)).isTrue();

      // When
      firstRun =
          CompletableFuture.supplyAsync(() -> reencryption.reencryptPending(100), executor)
              .get(LOCK_BOUND_SECONDS, TimeUnit.SECONDS);

      // Then: the locked row was skipped while the lock was held
      assertThat(row(locked)).usingRecursiveComparison().isEqualTo(lockedBefore);
      rotation.rollback();
    } finally {
      executor.shutdownNow();
    }
    assertThat(firstRun).isEqualTo(new Report(1, 1, 0, List.of()));
    assertThat(row(free).secret().format()).isEqualTo(2);

    // Then: the next run migrates it, and a third run finds nothing
    assertThat(reencryption.reencryptPending(100)).isEqualTo(new Report(1, 1, 0, List.of()));
    StoredRow migrated = row(locked);
    assertThat(migrated.secret().format()).isEqualTo(2);
    assertThat(migrated.secret().keyVersion()).isEqualTo("v2");
    assertThat(currentService.decrypt(migrated.secret(), binding(projectId, locked)))
        .isEqualTo(PLAINTEXT);
    assertThat(reencryption.reencryptPending(100)).isEqualTo(new Report(0, 0, 0, List.of()));
  }

  /**
   * Rows of two projects, each with its own plaintext: every row is re-encrypted bound to its own
   * (project, endpoint) pair, the keyset loop crosses full and partial batches, and stops.
   */
  @ParameterizedTest(name = "{0} rows, batch {1}")
  @CsvSource({"250, 100", "200, 100", "7, 1"})
  void givenMoreRowsThanBatch_whenReencryptPending_thenAllProcessedAcrossBatches(
      int rows, int batchSize) {
    // Given
    UUID otherProjectId = newProject();
    List<Object[]> inserts = new ArrayList<>();
    List<UUID[]> seeded = new ArrayList<>();
    for (int i = 0; i < rows; i++) {
      UUID project = i % 2 == 0 ? projectId : otherProjectId;
      UUID id = UUID.randomUUID();
      EncryptedSecret legacy = LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT + "_" + i);
      inserts.add(insertArguments(project, id, legacy, null));
      seeded.add(new UUID[] {project, id});
    }
    jdbc.batchUpdate(INSERT_ENDPOINT, inserts);

    // When
    Report report = reencryption.reencryptPending(batchSize);

    // Then
    assertThat(report).isEqualTo(new Report(rows, rows, 0, List.of()));
    assertThat(pendingCount()).isZero();
    for (int i = 0; i < rows; i++) {
      UUID project = seeded.get(i)[0];
      UUID id = seeded.get(i)[1];
      assertThat(currentService.decrypt(row(id).secret(), binding(project, id)))
          .isEqualTo(PLAINTEXT + "_" + i);
    }
    assertThat(reencryption.reencryptPending(batchSize)).isEqualTo(new Report(0, 0, 0, List.of()));
  }

  @Test
  void givenManyUndecryptableRows_whenReencryptPending_thenCountExactAndIdListCapped() {
    // Given
    List<Object[]> inserts = new ArrayList<>();
    for (int i = 0; i < 120; i++) {
      inserts.add(
          insertArguments(
              projectId,
              UUID.randomUUID(),
              LegacyFormatCipher.encrypt(KEY_V1, "v9", PLAINTEXT),
              null));
    }
    jdbc.batchUpdate(INSERT_ENDPOINT, inserts);

    // When
    Report report = reencryption.reencryptPending(50);

    // Then
    assertThat(report.scanned()).isEqualTo(120);
    assertThat(report.reencrypted()).isZero();
    assertThat(report.undecryptable()).isEqualTo(120);
    assertThat(report.undecryptableEndpointIds())
        .hasSize(SigningSecretReencryptionService.MAX_REPORTED_IDS)
        .doesNotHaveDuplicates();
  }

  // ==================== GUARD TESTS ====================

  @ParameterizedTest
  @ValueSource(ints = {0, -1, 501})
  void givenBatchSizeOutOfRange_whenReencryptPending_thenRejected(int batchSize) {
    // Given
    insertEndpoint(
        projectId, UUID.randomUUID(), LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);

    // When / Then
    assertThatThrownBy(() -> reencryption.reencryptPending(batchSize))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(pendingCount()).isEqualTo(1);
  }

  @Test
  void givenCallerTransaction_whenReencryptPending_thenRejected() {
    // Given
    TransactionTemplate callerTransaction =
        new TransactionTemplate(new DataSourceTransactionManager(source));

    // When / Then
    assertThatThrownBy(
            () -> callerTransaction.executeWithoutResult(status -> reencryption.reencryptPending()))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void givenUnconfiguredSigningService_whenReencryptPending_thenSigningUnavailable() {
    // Given
    AesGcmSigningSecretService unconfigured = new AesGcmSigningSecretService("", "v1");
    unconfigured.afterPropertiesSet();
    SigningSecretReencryptionService job =
        new SigningSecretReencryptionService(
            jdbc, new TransactionTemplate(new DataSourceTransactionManager(source)), unconfigured);
    insertEndpoint(
        projectId, UUID.randomUUID(), LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);

    // When / Then
    assertThatThrownBy(job::reencryptPending).isInstanceOf(SigningUnavailableException.class);
    assertThat(pendingCount()).isEqualTo(1);
  }

  // ==================== HELPERS ====================

  private static final String INSERT_ENDPOINT =
      """
      INSERT INTO endpoints(id, project_id, url, signing_secret_ciphertext, signing_secret_nonce,
                            signing_secret_key_version, signing_secret_format, enabled,
                            created_at, updated_at, deleted_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, true, ?, ?, ?)
      """;

  private UUID newProject() {
    UUID project = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO organizations(id, name) VALUES (?, 'reencrypt') ON CONFLICT (id) DO NOTHING",
        organizationId);
    jdbc.update(
        "INSERT INTO projects(id, organization_id, name, environment) VALUES (?, ?, ?, 'development')",
        project,
        organizationId,
        "reencrypt-" + project);
    return project;
  }

  private void insertEndpoint(UUID project, UUID id, EncryptedSecret secret, Instant deletedAt) {
    jdbc.update(INSERT_ENDPOINT, insertArguments(project, id, secret, deletedAt));
  }

  private static Object[] insertArguments(
      UUID project, UUID id, EncryptedSecret secret, Instant deletedAt) {
    return new Object[] {
      id,
      project,
      "https://8.8.8.8/reencrypt/" + id,
      secret.ciphertext(),
      secret.nonce(),
      secret.keyVersion(),
      secret.format(),
      Timestamp.from(SEEDED_AT),
      Timestamp.from(SEEDED_AT),
      deletedAt == null ? null : Timestamp.from(deletedAt)
    };
  }

  private StoredRow row(UUID id) {
    return jdbc.queryForObject(
        """
        SELECT signing_secret_ciphertext, signing_secret_nonce, signing_secret_key_version,
               signing_secret_format, updated_at
        FROM endpoints WHERE id = ?
        """,
        (rs, rowNum) -> storedRow(rs),
        id);
  }

  private static StoredRow storedRow(ResultSet rs) throws SQLException {
    return new StoredRow(
        new EncryptedSecret(
            rs.getString("signing_secret_ciphertext"),
            rs.getBytes("signing_secret_nonce"),
            rs.getString("signing_secret_key_version"),
            rs.getInt("signing_secret_format")),
        rs.getTimestamp("updated_at").toInstant());
  }

  private int pendingCount() {
    return jdbc.queryForObject(
        """
        SELECT count(*) FROM endpoints
        WHERE deleted_at IS NULL AND signing_secret_nonce IS NOT NULL
          AND (signing_secret_format <> 2 OR signing_secret_key_version <> 'v2')
        """,
        Integer.class);
  }

  /** The row lock {@code EndpointService.rotateSigningSecret} takes (findForUpdateAndProject). */
  private boolean lockRowForRotation(Connection connection, UUID id) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT id FROM endpoints WHERE id = ? AND project_id = ? AND deleted_at IS NULL"
                + " FOR UPDATE")) {
      statement.setObject(1, id);
      statement.setObject(2, projectId);
      try (ResultSet rs = statement.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static EncryptedSecret flipLastByte(EncryptedSecret secret) {
    byte[] bytes = Base64.getDecoder().decode(secret.ciphertext());
    bytes[bytes.length - 1] ^= 0x01;
    return new EncryptedSecret(
        Base64.getEncoder().encodeToString(bytes),
        secret.nonce(),
        secret.keyVersion(),
        secret.format());
  }

  private static SecretBinding binding(UUID project, UUID endpoint) {
    return new SecretBinding(project, endpoint);
  }

  private static String syntheticKey(int firstByte) {
    byte[] key = new byte[32];
    for (int i = 0; i < key.length; i++) {
      key[i] = (byte) (firstByte + i);
    }
    return Base64.getEncoder().encodeToString(key);
  }

  private record StoredRow(EncryptedSecret secret, Instant updatedAt) {}
}
