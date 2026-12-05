package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.auth.ApiKeyActor;
import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.delivery.api.ReplayRequest;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.security.SigningUnavailableException;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Replay when the signing service is not configured (remediation step R4.3, ADR-020): the real
 * {@code AesGcmSigningSecretService} without an encryption key, in its own context. Preflight
 * refuses before the quota is charged and before any write, so no cycle is queued that the worker
 * could not sign.
 */
class DeliveryReplaySigningUnavailableIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final Duration LEASE = Duration.ofSeconds(60);
  private static final byte[] BODY = "{\"data\":{}}".getBytes(StandardCharsets.UTF_8);

  @DynamicPropertySource
  static void withoutSigningKey(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.signing.encryption-key", () -> "");
  }

  @Autowired private JdbcTemplate jdbc;
  @Autowired private DeliveryReplayService replayService;
  @Autowired private DeliveryStore deliveryStore;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private DeliveryPolicyProvider policies;

  // ==================== SIGNING TESTS ====================

  @Test
  void givenSigningUnavailable_whenReplay_thenSigningUnavailableAndNoCycle() {
    // Given: a dead letter of an enabled endpoint; endpoint creation needs the key, so the
    // endpoint row (with a synthetic ciphertext) is inserted directly
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID apiKey = UUID.randomUUID();
    UUID endpoint = UUID.randomUUID();
    UUID event = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'replay-nokey')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,'nokey','development')",
        project,
        organization);
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'nokey','replaynokey01',?)",
        apiKey,
        project,
        ApiKeyAuthService.sha256(apiKey.toString()));
    jdbc.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
          signing_secret_key_version,signing_secret_format,enabled)
        VALUES (?,?,'https://8.8.4.50/nokey','synthetic-ciphertext',?,'v1',2,true)
        """,
        endpoint,
        project,
        new byte[12]);
    jdbc.update(
        "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint) VALUES (?,?,'replay.created','{}',?)",
        event,
        project,
        "a".repeat(64));
    fanoutStore.create(project, event, List.of(endpoint), BODY, policies.current());
    UUID dead =
        jdbc.queryForObject(
            "SELECT id FROM deliveries WHERE project_id=? AND event_id=?",
            UUID.class,
            project,
            event);
    Delivery claimed = deliveryStore.claim(project, dead, "nokey-worker", LEASE).orElseThrow();
    UUID attempt =
        deliveryStore
            .startAttempt(project, dead, claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow()
            .id();
    deliveryStore.finishAttempt(
        project,
        dead,
        claimed.leaseToken(),
        attempt,
        AttemptOutcome.PERMANENT_FAILURE,
        404,
        5L,
        "HTTP_4XX",
        null);

    // When / Then
    assertThatThrownBy(() ->
            replayService.replay(
                project, dead, new ApiKeyActor(apiKey), "nokey-1", ReplayRequest.DEFAULT_REASON))
        .isInstanceOf(SigningUnavailableException.class);
    assertThat(deliveryStore.find(project, dead).orElseThrow().status())
        .isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM delivery_cycles WHERE project_id=? AND delivery_id=?",
                Integer.class,
                project,
                dead))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM delivery_replay_audit_events WHERE project_id=?",
                Integer.class,
                project))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM project_replay_limits WHERE project_id=?",
                Integer.class,
                project))
        .as("refused in preflight, before the quota is charged")
        .isZero();
  }
}
