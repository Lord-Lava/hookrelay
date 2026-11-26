package com.hookrelay.endpoint.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.endpoint.application.EndpointService.CreatedEndpointResult;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Audit M-20 across tenants, against real PostgreSQL: a database writer copies the stored
 * ciphertext, nonce and key version of an endpoint in one project onto an endpoint in another
 * project. Before remediation step R2.3 the target endpoint then decrypted to the source endpoint's
 * secret and would sign its deliveries with it. The ciphertext is now bound to (project id,
 * endpoint id) through AES-GCM additional authenticated data, so the copy fails the tag check.
 *
 * <p>The test uses only {@code createEndpoint}, {@code getSigningSecret} and SQL on columns that
 * predate R2.3, so it also runs unchanged against the code before the fix (where it fails).
 */
@SpringBootTest
class EndpointCiphertextBindingIntegrationTest extends AbstractHookRelayIntegrationTest {

  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private EndpointService endpointService;

  private UUID sourceProjectId;
  private UUID targetProjectId;

  @BeforeEach
  void seedProjects() {
    UUID organizationId = UUID.randomUUID();
    sourceProjectId = UUID.randomUUID();
    targetProjectId = UUID.randomUUID();
    jdbcTemplate.update(
        "INSERT INTO organizations (id, name) VALUES (?, 'Ciphertext Binding Org')",
        organizationId);
    for (UUID project : new UUID[] {sourceProjectId, targetProjectId}) {
      jdbcTemplate.update(
          "INSERT INTO projects (id, organization_id, name, environment) VALUES (?, ?, ?, 'development')",
          project,
          organizationId,
          "ciphertext-binding-" + project);
    }
  }

  @AfterEach
  void cleanUp() {
    jdbcTemplate.update("DELETE FROM endpoint_audit_events");
    jdbcTemplate.update("DELETE FROM endpoints");
    jdbcTemplate.update("DELETE FROM projects");
    jdbcTemplate.update("DELETE FROM organizations");
  }

  // ==================== CROSS-PROJECT TRANSPLANT TESTS ====================

  @Test
  void givenCiphertextCopiedAcrossProjects_whenGetSigningSecret_thenFails() {
    // Given
    CreatedEndpointResult source =
        endpointService.createEndpoint(sourceProjectId, "https://8.8.4.20/binding-source", "A");
    CreatedEndpointResult target =
        endpointService.createEndpoint(targetProjectId, "https://8.8.4.20/binding-target", "B");
    UUID sourceId = source.endpoint().id();
    UUID targetId = target.endpoint().id();
    assertThat(endpointService.getSigningSecret(targetId, targetProjectId))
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
            targetProjectId,
            sourceId,
            sourceProjectId);

    // Then
    assertThat(copied).isEqualTo(1);
    assertThatThrownBy(() -> endpointService.getSigningSecret(targetId, targetProjectId))
        .isInstanceOf(IllegalStateException.class);
    assertThat(endpointService.getSigningSecret(sourceId, sourceProjectId))
        .isEqualTo(source.signingSecret());
  }
}
