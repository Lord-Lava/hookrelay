package com.hookrelay.endpoint.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.endpoint.application.SigningSecretReencryptionService.Report;
import com.hookrelay.endpoint.application.SigningSecretReencryptionService.VerifyReport;
import com.hookrelay.security.AesGcmSigningSecretService;
import com.hookrelay.security.SigningProperties;
import com.hookrelay.security.SigningSecretService;
import com.hookrelay.security.SigningSecretService.EncryptedSecret;
import com.hookrelay.security.SigningSecretService.SecretBinding;
import com.hookrelay.security.SigningUnavailableException;
import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.crypto.LegacyFormatCipher;
import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.management.JMException;
import javax.management.ObjectName;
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
import org.springframework.dao.DataIntegrityViolationException;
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
  private static final int GC_ATTEMPTS = 10;
  private static final String DIAGNOSTIC_COMMAND_MBEAN =
      "com.sun.management:type=DiagnosticCommand";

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
  void
      givenRowWhoseUrlChangedLongAgo_whenReencryptPending_thenUpdatedAtMovesButUrlChangeTimeStays() {
    // Given: a legacy row whose URL last changed on SEEDED_AT, months ago
    UUID endpointId = UUID.randomUUID();
    insertEndpoint(
        projectId, endpointId, LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);
    jdbc.update(
        "UPDATE endpoints SET url_changed_at = ? WHERE id = ?",
        Timestamp.from(SEEDED_AT),
        endpointId);

    // When
    Report report = reencryption.reencryptPending(100);

    // Then: re-encryption is an endpoint write (updated_at), not a URL change, so endpoint
    // reconciliation keeps ignoring the row (url_changed_at, V16; PR #26 review, issue 9)
    assertThat(report).isEqualTo(new Report(1, 1, 0, List.of()));
    assertThat(row(endpointId).updatedAt()).isAfter(SEEDED_AT);
    assertThat(
            jdbc.queryForObject(
                    "SELECT url_changed_at FROM endpoints WHERE id = ?",
                    Timestamp.class,
                    endpointId)
                .toInstant())
        .isEqualTo(SEEDED_AT);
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
      BoundedShutdown.stopOrFail(executor, Duration.ofSeconds(LOCK_BOUND_SECONDS));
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

  /** The id list fills up in the middle of a batch: it holds the first ids in cursor order. */
  @Test
  void givenIdCapReachedMidBatch_whenReencryptPending_thenReportsTheFirstIdsInCursorOrder() {
    // Given: 120 undecryptable rows in batches of 30, so the 100th id is the 10th of batch 4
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
    List<UUID> firstInCursorOrder =
        jdbc.queryForList(
            "SELECT id FROM endpoints ORDER BY id LIMIT ?",
            UUID.class,
            SigningSecretReencryptionService.MAX_REPORTED_IDS);

    // When
    Report report = reencryption.reencryptPending(30);

    // Then
    assertThat(report.scanned()).isEqualTo(120);
    assertThat(report.undecryptable()).isEqualTo(120);
    assertThat(report.undecryptableEndpointIds()).isEqualTo(firstInCursorOrder);
  }

  // ==================== ROBUSTNESS TESTS ====================

  /**
   * V6's CHECK lets a disabled endpoint keep a nonce without a key version. Such a row cannot be
   * decrypted; the job counts and reports it, leaves it unchanged and migrates the other rows,
   * whatever format the row is labelled with.
   */
  @ParameterizedTest(name = "format {0}")
  @ValueSource(ints = {1, 2})
  void
      givenDisabledRowWithNonceButNoKeyVersion_whenReencryptPending_thenCountedUndecryptableAndOtherRowsMigrated(
          int format, CapturedOutput output) {
    // Given
    UUID unlabelled = UUID.randomUUID();
    UUID good = UUID.randomUUID();
    EncryptedSecret legacy = LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT);
    jdbc.update(
        """
        INSERT INTO endpoints(id, project_id, url, signing_secret_ciphertext, signing_secret_nonce,
                              signing_secret_key_version, signing_secret_format, enabled,
                              created_at, updated_at)
        VALUES (?, ?, ?, ?, ?, NULL, ?, false, ?, ?)
        """,
        unlabelled,
        projectId,
        "https://8.8.8.8/reencrypt/" + unlabelled,
        legacy.ciphertext(),
        legacy.nonce(),
        format,
        Timestamp.from(SEEDED_AT),
        Timestamp.from(SEEDED_AT));
    insertEndpoint(projectId, good, LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);
    StoredRow unlabelledBefore = row(unlabelled);

    // When
    Report report = reencryption.reencryptPending(100);

    // Then
    assertThat(report).isEqualTo(new Report(2, 1, 1, List.of(unlabelled)));
    assertThat(row(unlabelled)).usingRecursiveComparison().isEqualTo(unlabelledBefore);
    assertThat(row(good).secret().format()).isEqualTo(2);
    assertThat(row(good).secret().keyVersion()).isEqualTo("v2");
    assertThat(pendingCount()).isEqualTo(1);
    assertThat(output.getOut())
        .contains("Signing secret of endpoint " + unlabelled + " (key version <none>)");
  }

  /**
   * A legacy row that decrypts to a blank secret cannot be encrypted again; the failure happens
   * after decryption and must not stop the migration of the other rows either.
   */
  @ParameterizedTest(name = "plaintext \"{0}\"")
  @ValueSource(strings = {"", "   "})
  void
      givenLegacyRowDecryptingToBlankSecret_whenReencryptPending_thenCountedUndecryptableAndOtherRowsMigrated(
          String blankPlaintext) {
    // Given
    UUID blank = UUID.randomUUID();
    UUID good = UUID.randomUUID();
    insertEndpoint(
        projectId, blank, LegacyFormatCipher.encrypt(KEY_V1, "v1", blankPlaintext), null);
    insertEndpoint(projectId, good, LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);
    StoredRow blankBefore = row(blank);

    // When
    Report report = reencryption.reencryptPending(100);

    // Then
    assertThat(report).isEqualTo(new Report(2, 1, 1, List.of(blank)));
    assertThat(row(blank)).usingRecursiveComparison().isEqualTo(blankBefore);
    assertThat(currentService.decrypt(row(good).secret(), binding(projectId, good)))
        .isEqualTo(PLAINTEXT);
  }

  /**
   * Any unexpected runtime failure while one row is decrypted or encrypted (here a
   * NullPointerException, the failure class of a programming error) is confined to that row. The
   * WARN names the endpoint and the exception class, never the exception message.
   */
  @Test
  void
      givenUnexpectedRuntimeExceptionForOneRow_whenReencryptPending_thenCountedAndOtherRowsMigrated(
          CapturedOutput output) {
    // Given
    UUID failing = UUID.randomUUID();
    UUID good = UUID.randomUUID();
    insertEndpoint(projectId, failing, LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);
    insertEndpoint(projectId, good, LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);
    StoredRow failingBefore = row(failing);
    SigningSecretReencryptionService job =
        jobUsing(
            new ForwardingSigningSecretService(currentService) {
              @Override
              public String decrypt(EncryptedSecret stored, SecretBinding binding) {
                if (binding.endpointId().equals(failing)) {
                  throw new NullPointerException("synthetic failure detail " + PLAINTEXT);
                }
                return super.decrypt(stored, binding);
              }
            });

    // When
    Report report = job.reencryptPending(100);

    // Then
    assertThat(report).isEqualTo(new Report(2, 1, 1, List.of(failing)));
    assertThat(row(failing)).usingRecursiveComparison().isEqualTo(failingBefore);
    assertThat(row(good).secret().format()).isEqualTo(2);
    assertThat(output.getOut())
        .contains("Signing secret of endpoint " + failing + " (key version v1)")
        .contains(NullPointerException.class.getName())
        .doesNotContain("synthetic failure detail")
        .doesNotContain(PLAINTEXT);
  }

  /**
   * A failed write aborts the PostgreSQL transaction, so the batch cannot continue: the run stops
   * loudly, naming the endpoint and the exception class but no row values (PostgreSQL's error
   * detail quotes the failing row, ciphertext included). The batch rolls back as a whole, and the
   * next run migrates it.
   */
  @Test
  void givenWriteFailure_whenReencryptPending_thenRunStopsNamingTheRowWithoutRowValues(
      CapturedOutput output) {
    // Given: the first row of the batch is written, then the write of the second row fails
    UUID written = UUID.fromString("00000000-0000-4000-8000-000000000001");
    UUID failing = UUID.fromString("ffffffff-0000-4000-8000-000000000002");
    insertEndpoint(projectId, written, LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);
    insertEndpoint(projectId, failing, LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);
    List<StoredRow> before = List.of(row(written), row(failing));
    AtomicReference<String> rejectedCiphertext = new AtomicReference<>();
    SigningSecretReencryptionService job =
        jobUsing(
            new ForwardingSigningSecretService(currentService) {
              @Override
              public EncryptedSecret encrypt(String plaintext, SecretBinding binding) {
                EncryptedSecret fresh = super.encrypt(plaintext, binding);
                if (!binding.endpointId().equals(failing)) {
                  return fresh;
                }
                rejectedCiphertext.set(fresh.ciphertext());
                // Format 3 violates ck_endpoint_signing_secret_format.
                return new EncryptedSecret(
                    fresh.ciphertext(), fresh.nonce(), fresh.keyVersion(), 3);
              }
            });

    // When / Then
    assertThatThrownBy(() -> job.reencryptPending(100))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThat(List.of(row(written), row(failing)))
        .usingRecursiveFieldByFieldElementComparator()
        .isEqualTo(before);
    assertThat(output.getOut())
        .contains("Signing secret re-encryption stopped at endpoint " + failing)
        .contains(DataIntegrityViolationException.class.getName())
        .doesNotContain(rejectedCiphertext.get())
        .doesNotContain("Failing row");
    assertThat(reencryption.reencryptPending(100)).isEqualTo(new Report(2, 2, 0, List.of()));
  }

  /**
   * The row lock already keeps concurrent writers out between the read and the write. As a second
   * line of defence the UPDATE matches only the exact ciphertext the job decrypted, so the job
   * never replaces a secret it did not read (for example a rotation). The only way to change a row
   * the job holds locked is from inside its own transaction, which is what this test does.
   */
  @Test
  void givenRowChangedAfterItWasRead_whenReencryptPending_thenFencedUpdateRefusesToOverwriteIt(
      CapturedOutput output) {
    // Given
    UUID changed = UUID.randomUUID();
    insertEndpoint(projectId, changed, LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);
    StoredRow before = row(changed);
    SigningSecretReencryptionService job =
        jobUsing(
            new ForwardingSigningSecretService(currentService) {
              @Override
              public EncryptedSecret encrypt(String plaintext, SecretBinding binding) {
                EncryptedSecret rotated = super.encrypt("whsec_rotated_meanwhile", binding);
                // Runs on the job's transaction-bound connection (same DataSource).
                jdbc.update(
                    """
                    UPDATE endpoints SET signing_secret_ciphertext = ?, signing_secret_nonce = ?,
                      signing_secret_key_version = ?, signing_secret_format = ?
                    WHERE id = ? AND project_id = ?
                    """,
                    rotated.ciphertext(),
                    rotated.nonce(),
                    rotated.keyVersion(),
                    rotated.format(),
                    binding.endpointId(),
                    binding.projectId());
                return super.encrypt(plaintext, binding);
              }
            });

    // When / Then
    assertThatThrownBy(() -> job.reencryptPending(100))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(changed.toString());
    assertThat(row(changed)).usingRecursiveComparison().isEqualTo(before);
    assertThat(output.getOut())
        .contains("Signing secret re-encryption stopped at endpoint " + changed);
  }

  /**
   * Memory stays bounded however many rows are undecryptable: the job keeps the first {@value
   * SigningSecretReencryptionService#MAX_REPORTED_IDS} ids only. The test holds a weak reference to
   * the id of the 131st undecryptable row and, while a later batch runs, checks that a garbage
   * collection reclaims it, which is impossible while the job still references every id.
   */
  @Test
  void
      givenUndecryptableRowsBeyondTheReportedIdCap_whenReencryptPending_thenIdsPastTheCapAreNotRetained() {
    // Given: 400 undecryptable rows in batches of 50
    List<Object[]> inserts = new ArrayList<>();
    for (int i = 0; i < 400; i++) {
      inserts.add(
          insertArguments(
              projectId,
              UUID.randomUUID(),
              LegacyFormatCipher.encrypt(KEY_V1, "v9", PLAINTEXT),
              null));
    }
    jdbc.batchUpdate(INSERT_ENDPOINT, inserts);
    AtomicInteger decryptCalls = new AtomicInteger();
    AtomicReference<WeakReference<UUID>> idPastTheCap = new AtomicReference<>();
    AtomicBoolean reclaimedDuringRun = new AtomicBoolean();
    // The job treats a decrypt exception as an undecryptable row, so a probe failure is kept here
    AtomicReference<RuntimeException> probeFailure = new AtomicReference<>();
    SigningSecretReencryptionService job =
        jobUsing(
            new ForwardingSigningSecretService(currentService) {
              @Override
              public String decrypt(EncryptedSecret stored, SecretBinding binding) {
                int call = decryptCalls.incrementAndGet();
                if (call == 131) {
                  idPastTheCap.set(new WeakReference<>(binding.endpointId()));
                } else if (call == 351) {
                  try {
                    reclaimedDuringRun.set(reclaimedAfterGc(idPastTheCap.get()));
                  } catch (RuntimeException failure) {
                    probeFailure.set(failure);
                  }
                }
                return super.decrypt(stored, binding);
              }
            });

    // When
    Report report = job.reencryptPending(50);

    // Then
    assertThat(decryptCalls).hasValue(400);
    assertThat(report.undecryptable()).isEqualTo(400);
    assertThat(report.undecryptableEndpointIds())
        .hasSize(SigningSecretReencryptionService.MAX_REPORTED_IDS);
    assertThat(probeFailure).as("garbage-collection probe failure").hasNullValue();
    assertThat(reclaimedDuringRun)
        .as("the id of the 131st undecryptable row is unreachable while later batches run")
        .isTrue();
  }

  // ==================== TENANT AND LOCK SCOPE TESTS ====================

  /**
   * Every write is scoped to the row's own project, and a batch locks nothing but {@code
   * endpoints}. A recording {@link JdbcTemplate} captures each UPDATE the job issues; a probe
   * running inside each batch transaction (on its connection) lists the tables whose relations it
   * holds locks on, mapping indexes and TOAST tables to their table. Any other table touched would
   * show up there.
   */
  @Test
  void
      givenRowsOfTwoProjects_whenReencryptPending_thenEveryUpdateIsProjectScopedAndOnlyEndpointsAreLocked() {
    // Given: six rows across two projects, re-encrypted in two batches
    UUID otherProjectId = newProject();
    Map<UUID, UUID> projectOf = new HashMap<>();
    for (int i = 0; i < 6; i++) {
      UUID project = i % 2 == 0 ? projectId : otherProjectId;
      UUID id = UUID.randomUUID();
      insertEndpoint(project, id, LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);
      projectOf.put(id, project);
    }
    List<String> updateStatements = new ArrayList<>();
    List<Object[]> updateArguments = new ArrayList<>();
    JdbcTemplate recording =
        new JdbcTemplate(source) {
          @Override
          public int update(String sql, Object... args) {
            updateStatements.add(sql);
            updateArguments.add(args);
            return super.update(sql, args);
          }
        };
    Set<String> lockedTables = new TreeSet<>();
    SigningSecretService probing =
        new ForwardingSigningSecretService(currentService) {
          @Override
          public EncryptedSecret encrypt(String plaintext, SecretBinding binding) {
            lockedTables.addAll(jdbc.queryForList(TABLES_LOCKED_BY_THIS_TRANSACTION, String.class));
            return super.encrypt(plaintext, binding);
          }
        };
    SigningSecretReencryptionService job =
        new SigningSecretReencryptionService(
            recording, new TransactionTemplate(new DataSourceTransactionManager(source)), probing);

    // When
    Report report = job.reencryptPending(4);

    // Then
    assertThat(report).isEqualTo(new Report(6, 6, 0, List.of()));
    assertThat(updateStatements)
        .hasSize(6)
        .allSatisfy(sql ->
            assertThat(sql)
                .startsWith("UPDATE endpoints SET")
                .contains("WHERE id = ? AND project_id = ? AND deleted_at IS NULL"));
    // Then: the id and project_id parameters (5th and 6th) name the same row
    assertThat(updateArguments)
        .allSatisfy(args -> assertThat(args[5]).isEqualTo(projectOf.get((UUID) args[4])));
    assertThat(updateArguments)
        .extracting(args -> (UUID) args[4])
        .containsExactlyInAnyOrderElementsOf(projectOf.keySet());
    assertThat(lockedTables).containsExactly("endpoints");
  }

  // ==================== GUARD TESTS ====================

  @ParameterizedTest
  @ValueSource(ints = {1, SigningSecretReencryptionService.MAX_BATCH_SIZE})
  void givenBatchSizeAtBounds_whenReencryptPending_thenAccepted(int batchSize) {
    // Given
    for (int i = 0; i < 3; i++) {
      insertEndpoint(
          projectId, UUID.randomUUID(), LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);
    }

    // When
    Report report = reencryption.reencryptPending(batchSize);

    // Then
    assertThat(report).isEqualTo(new Report(3, 3, 0, List.of()));
    assertThat(pendingCount()).isZero();
  }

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

  // ==================== VERIFICATION TESTS ====================

  @Test
  void givenDamagedCurrentKeyFormatTwoRow_whenVerifyAll_thenReportedWhilePendingSkipsIt(
      CapturedOutput output) {
    // Given: a damaged current-key format-2 row (format-1 ciphertext relabelled as format 2) next
    // to a healthy format-2 row
    UUID damaged = UUID.randomUUID();
    UUID healthy = UUID.randomUUID();
    EncryptedSecret unbound = LegacyFormatCipher.encrypt(KEY_V2, "v2", PLAINTEXT);
    EncryptedSecret relabelled =
        new EncryptedSecret(
            unbound.ciphertext(),
            unbound.nonce(),
            unbound.keyVersion(),
            SigningSecretService.FORMAT_BOUND);
    insertEndpoint(projectId, damaged, relabelled, null);
    insertEndpoint(
        projectId, healthy, currentService.encrypt(PLAINTEXT, binding(projectId, healthy)), null);
    StoredRow damagedBefore = row(damaged);
    StoredRow healthyBefore = row(healthy);

    // When
    Report pendingReport = reencryption.reencryptPending();
    VerifyReport verifyReport = reencryption.verifyAll();

    // Then: reencryptPending skips the damaged row; verifyAll scans both, reports only damaged,
    // writes nothing, and logs no secrets
    assertThat(pendingReport).isEqualTo(new Report(0, 0, 0, List.of()));
    assertThat(verifyReport).isEqualTo(new VerifyReport(2, 1, List.of(damaged)));
    assertThat(row(damaged)).usingRecursiveComparison().isEqualTo(damagedBefore);
    assertThat(row(healthy)).usingRecursiveComparison().isEqualTo(healthyBefore);
    assertThat(output.getOut())
        .contains(damaged.toString())
        .contains("v2")
        .contains("format 2")
        .contains(IllegalStateException.class.getName())
        .doesNotContain(healthy.toString())
        .doesNotContain(PLAINTEXT)
        .doesNotContain(relabelled.ciphertext())
        .doesNotContain(KEY_V2);
  }

  @Test
  void givenHealthyCurrentAndRetiredKeyRows_whenVerifyAll_thenZeroUndecryptableAndNoWrites() {
    // Given: a current-key format-2 row and a legacy format-1 row under the retired key v1
    UUID current = UUID.randomUUID();
    UUID retired = UUID.randomUUID();
    insertEndpoint(
        projectId, current, currentService.encrypt(PLAINTEXT, binding(projectId, current)), null);
    insertEndpoint(projectId, retired, LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);
    StoredRow currentBefore = row(current);
    StoredRow retiredBefore = row(retired);

    // When
    VerifyReport report = reencryption.verifyAll();

    // Then
    assertThat(report).isEqualTo(new VerifyReport(2, 0, List.of()));
    assertThat(row(current)).usingRecursiveComparison().isEqualTo(currentBefore);
    assertThat(row(retired)).usingRecursiveComparison().isEqualTo(retiredBefore);
  }

  @Test
  void givenSoftDeletedAndUnsignedRows_whenVerifyAll_thenExcludedFromScan() {
    // Given
    UUID deleted = UUID.randomUUID();
    UUID unsigned = UUID.randomUUID();
    EncryptedSecret unbound = LegacyFormatCipher.encrypt(KEY_V2, "v9", PLAINTEXT);
    insertEndpoint(projectId, deleted, unbound, SEEDED_AT);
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
    VerifyReport report = reencryption.verifyAll();

    // Then
    assertThat(report).isEqualTo(new VerifyReport(0, 0, List.of()));
  }

  @Test
  void givenMoreUndecryptableRowsThanBatchAndIdCap_whenVerifyAll_thenExactCountAndCappedIds() {
    // Given: 120 damaged current-key format-2 rows scanned in batches of 30
    List<Object[]> inserts = new ArrayList<>();
    for (int i = 0; i < 120; i++) {
      EncryptedSecret unbound = LegacyFormatCipher.encrypt(KEY_V2, "v2", PLAINTEXT);
      EncryptedSecret damaged =
          new EncryptedSecret(
              unbound.ciphertext(),
              unbound.nonce(),
              unbound.keyVersion(),
              SigningSecretService.FORMAT_BOUND);
      inserts.add(insertArguments(projectId, UUID.randomUUID(), damaged, null));
    }
    jdbc.batchUpdate(INSERT_ENDPOINT, inserts);
    List<UUID> firstInCursorOrder =
        jdbc.queryForList(
            "SELECT id FROM endpoints ORDER BY id LIMIT ?",
            UUID.class,
            SigningSecretReencryptionService.MAX_REPORTED_IDS);

    // When
    VerifyReport report = reencryption.verifyAll(30);

    // Then
    assertThat(report.scanned()).isEqualTo(120);
    assertThat(report.undecryptable()).isEqualTo(120);
    assertThat(report.undecryptableEndpointIds())
        .hasSize(SigningSecretReencryptionService.MAX_REPORTED_IDS)
        .isEqualTo(firstInCursorOrder);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1, 501})
  void givenBatchSizeOutOfRange_whenVerifyAll_thenRejected(int batchSize) {
    // Given
    insertEndpoint(
        projectId, UUID.randomUUID(), LegacyFormatCipher.encrypt(KEY_V1, "v1", PLAINTEXT), null);

    // When / Then
    assertThatThrownBy(() -> reencryption.verifyAll(batchSize))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void givenUnconfiguredSigningService_whenVerifyAll_thenSigningUnavailable() {
    // Given
    AesGcmSigningSecretService unconfigured = new AesGcmSigningSecretService("", "v1");
    unconfigured.afterPropertiesSet();
    SigningSecretReencryptionService job = jobUsing(unconfigured);
    UUID endpointId = UUID.randomUUID();
    insertEndpoint(
        projectId,
        endpointId,
        currentService.encrypt(PLAINTEXT, binding(projectId, endpointId)),
        null);

    // When / Then
    assertThatThrownBy(job::verifyAll).isInstanceOf(SigningUnavailableException.class);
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

  /**
   * Tables (not catalogs) on whose relations, indexes or TOAST tables the current transaction holds
   * a lock.
   */
  private static final String TABLES_LOCKED_BY_THIS_TRANSACTION =
      """
      SELECT DISTINCT coalesce(idx.indrelid, owner.oid, l.relation)::regclass::text
      FROM pg_locks l
      JOIN pg_class rel ON rel.oid = l.relation
      LEFT JOIN pg_index idx ON idx.indexrelid = l.relation
      LEFT JOIN pg_class owner ON owner.reltoastrelid = l.relation
      WHERE l.pid = pg_backend_pid() AND l.locktype = 'relation'
        AND rel.relnamespace <> 'pg_catalog'::regnamespace
      """;

  /** The operator's zero-remaining check from ADR-010, for current key version {@code v2}. */
  private int pendingCount() {
    return jdbc.queryForObject(
        """
        SELECT count(*) FROM endpoints
        WHERE deleted_at IS NULL AND signing_secret_nonce IS NOT NULL
          AND (signing_secret_format <> 2 OR signing_secret_key_version IS DISTINCT FROM 'v2')
        """,
        Integer.class);
  }

  private SigningSecretReencryptionService jobUsing(SigningSecretService signingService) {
    return new SigningSecretReencryptionService(
        jdbc, new TransactionTemplate(new DataSourceTransactionManager(source)), signingService);
  }

  /**
   * Runs full garbage collections (bounded) until {@code reference} is cleared.
   *
   * <p>{@code System.gc()} is only a hint, and a no-op under {@code -XX:+DisableExplicitGC}, so a
   * test gated on it would fail for a reason that has nothing to do with the job. The collection is
   * requested through the platform's {@code DiagnosticCommand} MBean instead ({@code GC.run}, as
   * {@code jcmd} issues it), which HotSpot performs regardless of that flag and, under {@code
   * -XX:+ExplicitGCInvokesConcurrent}, waits for as a concurrent cycle. A JVM without that MBean
   * fails the test with an explicit cause rather than passing or skipping it.
   */
  private static boolean reclaimedAfterGc(WeakReference<?> reference) {
    for (int attempt = 0; attempt < GC_ATTEMPTS && !reference.refersTo(null); attempt++) {
      runDiagnosticGc();
    }
    return reference.refersTo(null);
  }

  private static void runDiagnosticGc() {
    try {
      ManagementFactory.getPlatformMBeanServer()
          .invoke(
              new ObjectName(DIAGNOSTIC_COMMAND_MBEAN),
              "gcRun",
              new Object[] {null},
              new String[] {String[].class.getName()});
    } catch (JMException failure) {
      throw new IllegalStateException(
          "The GC.run diagnostic command is unavailable; the memory-bound probe cannot run",
          failure);
    }
  }

  /** The row lock {@code EndpointService.rotateSigningSecret} takes (findForUpdateAndProject). */
  private boolean lockRowForRotation(Connection connection, UUID id) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT id FROM endpoints WHERE id = ? AND project_id = ? AND deleted_at IS NULL"
                + " FOR NO KEY UPDATE")) {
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

  /** Forwards to a real service; tests override one method to inject a fault for one row. */
  private static class ForwardingSigningSecretService implements SigningSecretService {
    private final SigningSecretService delegate;

    ForwardingSigningSecretService(SigningSecretService delegate) {
      this.delegate = delegate;
    }

    @Override
    public String generateSecret() {
      return delegate.generateSecret();
    }

    @Override
    public EncryptedSecret encrypt(String plaintext, SecretBinding binding) {
      return delegate.encrypt(plaintext, binding);
    }

    @Override
    public String decrypt(EncryptedSecret stored, SecretBinding binding) {
      return delegate.decrypt(stored, binding);
    }

    @Override
    public String currentKeyVersion() {
      return delegate.currentKeyVersion();
    }

    @Override
    public int currentFormat() {
      return delegate.currentFormat();
    }

    @Override
    public boolean isConfigured() {
      return delegate.isConfigured();
    }
  }
}
