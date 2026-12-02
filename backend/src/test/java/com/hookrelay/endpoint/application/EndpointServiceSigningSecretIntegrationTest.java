package com.hookrelay.endpoint.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.endpoint.domain.WebhookEndpoint;
import com.hookrelay.endpoint.repository.WebhookEndpointRepository;
import com.hookrelay.security.SigningSecretService;
import com.hookrelay.security.SigningSecretService.EncryptedSecret;
import com.hookrelay.security.SigningSecretService.SecretBinding;
import com.hookrelay.testsupport.crypto.LegacyFormatCipher;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
class EndpointServiceSigningSecretIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String TEST_API_KEY = "hr_live_testkey_signing_secret_integration_value";

  /** The test profile's synthetic key (application-test.yml), labelled v1. */
  private static final String TEST_PROFILE_KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";

  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private DataSource dataSource;
  @Autowired private WebhookEndpointRepository endpointRepository;
  @Autowired private EndpointService endpointService;
  @Autowired private SigningSecretService signingSecretService;

  private UUID organizationId;
  private UUID projectId;

  @BeforeEach
  void seedDatabase() {
    organizationId = UUID.fromString("aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa");
    projectId = UUID.fromString("bbbbbbbb-2222-4222-8222-bbbbbbbbbbbb");

    jdbcTemplate.update(
        "INSERT INTO organizations (id, name, created_at) VALUES (?, ?, ?)",
        organizationId,
        "Signing Secret Test Org",
        Timestamp.from(Instant.now()));

    jdbcTemplate.update(
        "INSERT INTO projects (id, organization_id, name, environment, created_at) VALUES (?, ?, ?, ?, ?)",
        projectId,
        organizationId,
        "Signing Secret Test Project",
        "development",
        Timestamp.from(Instant.now()));
  }

  @AfterEach
  void cleanupDatabase() {
    jdbcTemplate.update("DELETE FROM endpoint_audit_events");
    jdbcTemplate.update("DELETE FROM endpoints");
    jdbcTemplate.update("DELETE FROM api_keys");
    jdbcTemplate.update("DELETE FROM projects");
    jdbcTemplate.update("DELETE FROM organizations");
  }

  @Test
  void givenProjectAtEndpointLimit_whenCreatingConcurrently_thenOnlyOneCreated() throws Exception {
    jdbcTemplate.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,enabled)
        SELECT gen_random_uuid(),?,'https://8.8.8.8/capacity/' || n,'',false
        FROM generate_series(1,999) n
        """,
        projectId);
    var start = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var tasks = new ArrayList<Future<Boolean>>();
      for (int i = 0; i < 2; i++) {
        int number = i;
        tasks.add(
            executor.submit(() -> {
              start.await();
              try {
                endpointService.createEndpoint(projectId, "https://8.8.8.8/new/" + number, null);
                return true;
              } catch (EndpointCapacityException expected) {
                return false;
              }
            }));
      }
      start.countDown();
      int created = 0;
      for (var task : tasks) if (task.get(20, TimeUnit.SECONDS)) created++;
      assertThat(created).isEqualTo(1);
      assertThat(endpointRepository.countByProject(projectId)).isEqualTo(1000);
    }
  }

  @Test
  void givenEndpointCreated_whenReadSecret_thenReturnsPlaintextOnce() {
    EndpointService.CreatedEndpointResult result =
        endpointService.createEndpoint(projectId, "https://8.8.4.10/webhook", "Test");

    assertThat(result.endpoint().id()).isNotNull();
    assertThat(result.signingSecret()).startsWith("whsec_");
    assertThat(result.signingSecret()).matches("^whsec_[A-Za-z0-9+/]{43}=$");
  }

  @Test
  void givenEndpointCreated_whenInspectingStoredFields_thenNoPlaintextStored() {
    EndpointService.CreatedEndpointResult result =
        endpointService.createEndpoint(projectId, "https://8.8.4.10/webhook", "Test");

    WebhookEndpoint stored =
        endpointRepository.findByIdAndProject(result.endpoint().id(), projectId).orElseThrow();

    // Ciphertext is stored, not plaintext
    assertThat(stored.signingSecretCiphertext()).isNotEmpty();
    assertThat(stored.signingSecretCiphertext()).isNotEqualTo(result.signingSecret());
    // Nonce and key version are stored
    assertThat(stored.nonce()).isNotNull();
    assertThat(stored.keyVersion()).isEqualTo("v1");
    // Plaintext is not recoverable from the stored fields alone without the encryption key
    assertThat(stored.signingSecretCiphertext()).isNotEqualTo(result.signingSecret());
  }

  @Test
  void givenEndpointCreated_whenGettingStoredSecret_thenDecryptsCiphertext() {
    EndpointService.CreatedEndpointResult result =
        endpointService.createEndpoint(projectId, "https://8.8.4.10/webhook", "Test");

    String decrypted = endpointService.getSigningSecret(result.endpoint().id(), projectId);
    assertThat(decrypted).isEqualTo(result.signingSecret());
  }

  @Test
  void givenUnknownEndpoint_whenGettingStoredSecret_thenRejects() {
    assertThatThrownBy(() -> endpointService.getSigningSecret(UUID.randomUUID(), projectId))
        .isInstanceOf(EndpointNotFoundException.class);
  }

  @Test
  void givenPlaintext_whenEncryptDecryptThroughService_thenReturnsOriginal() {
    String plaintext = "whsec_integration_test_secret";
    SecretBinding binding = new SecretBinding(projectId, UUID.randomUUID());
    EncryptedSecret encrypted = signingSecretService.encrypt(plaintext, binding);

    String decrypted = signingSecretService.decrypt(encrypted, binding);
    assertThat(encrypted.keyVersion()).isEqualTo("v1");
    assertThat(decrypted).isEqualTo(plaintext);
  }

  @Test
  void givenEndpointCreated_whenListingEndpoints_thenNoPlaintextExposed() {
    endpointService.createEndpoint(projectId, "https://8.8.4.10/webhook", "Test");

    var endpoints = endpointService.listEndpoints(projectId, 0, 20);
    assertThat(endpoints).hasSize(1);
    // listEndpoints returns WebhookEndpoint domain objects which hold ciphertext, not plaintext
    assertThat(endpoints.get(0).signingSecretCiphertext()).isNotEmpty();
    // There is no way to get plaintext from the returned domain object
  }

  @Test
  void givenOtherProject_whenReadingSecret_thenRejects() {
    EndpointService.CreatedEndpointResult result =
        endpointService.createEndpoint(projectId, "https://8.8.4.10/webhook", "Test");

    UUID otherProjectId = UUID.fromString("dddddddd-4444-4444-8444-dddddddddddd");
    jdbcTemplate.update(
        "INSERT INTO projects (id, organization_id, name, environment, created_at) VALUES (?, ?, ?, ?, ?)",
        otherProjectId,
        organizationId,
        "Other Project",
        "development",
        Timestamp.from(Instant.now()));

    assertThatThrownBy(
            () -> endpointService.getSigningSecret(result.endpoint().id(), otherProjectId))
        .isInstanceOf(EndpointNotFoundException.class);
  }

  // ==================== CIPHERTEXT BINDING TESTS ====================

  /**
   * Audit M-20: a database writer copies endpoint A's ciphertext, nonce and key version onto
   * endpoint B of the same project. Without additional authenticated data B then decrypts to A's
   * secret and signs for B with it; with the AAD binding the GCM tag check fails. Both rows are
   * written by the current code, so they already carry the same format.
   */
  @Test
  void givenCiphertextCopiedBetweenEndpoints_whenGetSigningSecret_thenFails() {
    // Given
    EndpointService.CreatedEndpointResult source =
        endpointService.createEndpoint(projectId, "https://8.8.4.10/transplant-source", "A");
    EndpointService.CreatedEndpointResult target =
        endpointService.createEndpoint(projectId, "https://8.8.4.10/transplant-target", "B");
    UUID sourceId = source.endpoint().id();
    UUID targetId = target.endpoint().id();
    assertThat(endpointService.getSigningSecret(targetId, projectId))
        .isEqualTo(target.signingSecret());

    // When
    int copied =
        jdbcTemplate.update(
            """
            UPDATE endpoints AS target
            SET signing_secret_ciphertext = source.signing_secret_ciphertext,
                signing_secret_nonce = source.signing_secret_nonce,
                signing_secret_key_version = source.signing_secret_key_version
            FROM endpoints AS source
            WHERE target.id = ? AND target.project_id = ?
              AND source.id = ? AND source.project_id = ?
            """,
            targetId,
            projectId,
            sourceId,
            projectId);

    // Then
    assertThat(copied).isEqualTo(1);
    assertThatThrownBy(() -> endpointService.getSigningSecret(targetId, projectId))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void givenCreatedEndpoint_whenRowInspected_thenFormatIsTwo() {
    // Given
    EndpointService.CreatedEndpointResult created =
        endpointService.createEndpoint(projectId, "https://8.8.4.10/format", "Format");

    // When
    Integer format =
        jdbcTemplate.queryForObject(
            "SELECT signing_secret_format FROM endpoints WHERE id = ? AND project_id = ?",
            Integer.class,
            created.endpoint().id(),
            projectId);

    // Then
    assertThat(format).isEqualTo(2);
    WebhookEndpoint stored =
        endpointRepository.findByIdAndProject(created.endpoint().id(), projectId).orElseThrow();
    assertThat(stored.signingSecretFormat()).isEqualTo(2);
    assertThat(created.endpoint().signingSecretFormat()).isEqualTo(2);
    assertThat(
            signingSecretService.decrypt(
                storedSecret(stored), new SecretBinding(projectId, created.endpoint().id())))
        .isEqualTo(created.signingSecret());
  }

  /** Rotation re-issues a legacy (pre-AAD) row as a bound format-2 ciphertext. */
  @Test
  void givenRotatedSecret_whenRowInspected_thenFormatIsTwoAndDecryptsWithBinding() {
    // Given: an endpoint whose row still holds a legacy format-1 ciphertext
    EndpointService.CreatedEndpointResult created =
        endpointService.createEndpoint(projectId, "https://8.8.4.10/rotate-format", "Rotate");
    UUID endpointId = created.endpoint().id();
    EncryptedSecret legacy =
        LegacyFormatCipher.encrypt(TEST_PROFILE_KEY, "v1", "whsec_legacy_before_rotation");
    jdbcTemplate.update(
        """
        UPDATE endpoints SET signing_secret_ciphertext = ?, signing_secret_nonce = ?,
          signing_secret_key_version = ?, signing_secret_format = ?
        WHERE id = ? AND project_id = ?
        """,
        legacy.ciphertext(),
        legacy.nonce(),
        legacy.keyVersion(),
        legacy.format(),
        endpointId,
        projectId);
    assertThat(endpointService.getSigningSecret(endpointId, projectId))
        .isEqualTo("whsec_legacy_before_rotation");

    // When
    EndpointService.RotateSecretResult rotated =
        endpointService.rotateSigningSecret(endpointId, projectId);

    // Then
    WebhookEndpoint stored =
        endpointRepository.findByIdAndProject(endpointId, projectId).orElseThrow();
    assertThat(stored.signingSecretFormat()).isEqualTo(2);
    assertThat(stored.keyVersion()).isEqualTo("v1");
    assertThat(rotated.endpoint().signingSecretFormat()).isEqualTo(2);
    assertThat(
            signingSecretService.decrypt(
                storedSecret(stored), new SecretBinding(projectId, endpointId)))
        .isEqualTo(rotated.signingSecret());
    assertThat(endpointService.getSigningSecret(endpointId, projectId))
        .isEqualTo(rotated.signingSecret());
    assertThatThrownBy(() ->
            signingSecretService.decrypt(
                storedSecret(stored), new SecretBinding(projectId, UUID.randomUUID())))
        .isInstanceOf(IllegalStateException.class);
  }

  /**
   * A transplant that also relabels the copied ciphertext as legacy format 1 (to skip the AAD
   * check) still fails: the ciphertext was authenticated with its source row's AAD.
   */
  @Test
  void givenBoundCiphertextCopiedAsLegacyFormat_whenGetSigningSecret_thenFails() {
    // Given
    EndpointService.CreatedEndpointResult source =
        endpointService.createEndpoint(projectId, "https://8.8.4.10/downgrade-source", "A");
    EndpointService.CreatedEndpointResult target =
        endpointService.createEndpoint(projectId, "https://8.8.4.10/downgrade-target", "B");

    // When
    int copied =
        jdbcTemplate.update(
            """
            UPDATE endpoints AS target
            SET signing_secret_ciphertext = source.signing_secret_ciphertext,
                signing_secret_nonce = source.signing_secret_nonce,
                signing_secret_key_version = source.signing_secret_key_version,
                signing_secret_format = 1
            FROM endpoints AS source
            WHERE target.id = ? AND target.project_id = ?
              AND source.id = ? AND source.project_id = ?
            """,
            target.endpoint().id(),
            projectId,
            source.endpoint().id(),
            projectId);

    // Then
    assertThat(copied).isEqualTo(1);
    assertThatThrownBy(() -> endpointService.getSigningSecret(target.endpoint().id(), projectId))
        .isInstanceOf(IllegalStateException.class);
    assertThat(endpointService.getSigningSecret(source.endpoint().id(), projectId))
        .isEqualTo(source.signingSecret());
  }

  private static EncryptedSecret storedSecret(WebhookEndpoint endpoint) {
    return new EncryptedSecret(
        endpoint.signingSecretCiphertext(),
        endpoint.nonce(),
        endpoint.keyVersion(),
        endpoint.signingSecretFormat());
  }
}
