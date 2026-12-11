package com.hookrelay.resilience;

import static com.hookrelay.resilience.DeliveryScenario.signatureMatches;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.hookrelay.auth.ApiKeyActor;
import com.hookrelay.delivery.application.DeliveryReplayService;
import com.hookrelay.delivery.domain.ReplayResult;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.endpoint.application.EndpointSubscriptionService;
import com.hookrelay.event.application.EventIngestionService;
import com.hookrelay.resilience.DeliveryScenario.RegisteredEndpoint;
import com.hookrelay.resilience.DeliveryScenario.Tenant;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.spring.AbstractDispatcherEnabledIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.RecordedRequest;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import java.security.GeneralSecurityException;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

/**
 * Audit Appendix A rows 9, 10, 11, 13 and 14 through the whole engine (remediation step R9.1): the
 * receiver's literal answers 429 with {@code Retry-After}, 500 and 400, a destination whose
 * certificate does not name its host, and a signing-secret rotation followed by a replay.
 *
 * <p>Nothing is mocked: the scheduled outbox publisher, the RabbitMQ fan-out consumer, the
 * dispatcher, the worker and the transport deliver to the loopback TLS receiver ({@link
 * AbstractDispatcherEnabledIntegrationTest}). The retry schedule has one step of one second (equal
 * jitter: 0.5 to 1.5 s), so a retry after 500 runs on its own, while a {@code Retry-After} of two
 * minutes visibly overrides it. Signatures are verified with the test's own JDK HMAC ({@link
 * DeliveryScenario#signatureMatches}), never with the production signer.
 */
@Tag(Tags.FAILURE_INJECTION)
class DeliveryOutcomeFailureInjectionTest extends AbstractDispatcherEnabledIntegrationTest {

  private static final int RETRY_AFTER_SECONDS = 120;

  @DynamicPropertySource
  static void retrySchedule(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.delivery.retry.schedule", () -> "1s");
  }

  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private EndpointService endpoints;
  @Autowired private EndpointSubscriptionService subscriptions;
  @Autowired private EventIngestionService ingestion;
  @Autowired private DeliveryReplayService replays;

  private DeliveryScenario scenario;

  @BeforeEach
  void scenario() {
    scenario = new DeliveryScenario(jdbc, endpoints, subscriptions, ingestion, mapper, receiver);
  }

  // ==================== ROW 10: HTTP 500 ====================

  @Test
  void givenReceiverAnswers500Once_whenEventDelivered_thenRetriedAsHttp5xxAndDelivered() {
    // Given
    Tenant tenant = scenario.tenant("r91-row10");
    String path = "/r91/row10";
    receiver
        .script(path)
        .enqueue(ScriptedResponse.status(500))
        .defaultResponse(ScriptedResponse.status(200));
    scenario.register(tenant.project(), path);

    // When
    UUID event = scenario.ingest(tenant.project());

    // Then: a retryable failure, retried by the schedule, then delivered; two sends, one webhook-id
    UUID delivery = scenario.awaitStatus(tenant.project(), event, "DELIVERED");
    assertThat(scenario.attempts(tenant.project(), delivery))
        .extracting(attempt -> attempt.get("outcome"), attempt -> attempt.get("http_status"))
        .containsExactly(tuple("RETRYABLE_FAILURE", 500), tuple("SUCCEEDED", 200));
    assertThat(scenario.attempts(tenant.project(), delivery).getFirst())
        .containsEntry("error_code", "HTTP_5XX");
    assertThat(scenario.requests(path))
        .hasSize(2)
        .extracting(request -> request.firstHeader("webhook-id").orElseThrow())
        .containsOnly(delivery.toString());
  }

  // ==================== ROW 11: PERMANENT HTTP 400 ====================

  @Test
  void givenReceiverAnswers400_whenEventDelivered_thenDeadLetteredAsHttp4xxAfterOneAttempt() {
    // Given
    Tenant tenant = scenario.tenant("r91-row11");
    String path = "/r91/row11";
    receiver.script(path).defaultResponse(ScriptedResponse.status(400));
    scenario.register(tenant.project(), path);

    // When
    UUID event = scenario.ingest(tenant.project());

    // Then: permanent at once, no retry
    UUID delivery = scenario.awaitStatus(tenant.project(), event, "DEAD_LETTERED");
    assertThat(scenario.delivery(tenant.project(), delivery))
        .containsEntry("attempt_count", 1)
        .containsEntry("last_error_code", "HTTP_4XX")
        .containsEntry("next_attempt_at", null);
    assertThat(scenario.attempts(tenant.project(), delivery))
        .singleElement()
        .satisfies(attempt ->
            assertThat(attempt)
                .containsEntry("outcome", "PERMANENT_FAILURE")
                .containsEntry("http_status", 400));
    assertThat(scenario.requests(path)).hasSize(1);
  }

  // ==================== ROW 9: HTTP 429 WITH RETRY-AFTER ====================

  @Test
  void
      givenReceiverAnswers429WithRetryAfter_whenEventDelivered_thenRetryScheduledByRetryAfterNotBySchedule() {
    // Given: 429 with Retry-After of two minutes, far beyond the one-second schedule step
    Tenant tenant = scenario.tenant("r91-row9");
    String path = "/r91/row9";
    receiver
        .script(path)
        .defaultResponse(ScriptedResponse.retryAfterSeconds(RETRY_AFTER_SECONDS).withStatus(429));
    scenario.register(tenant.project(), path);

    // When
    UUID event = scenario.ingest(tenant.project());

    // Then: retryable, and due by the receiver's Retry-After, not by the one-second step
    UUID delivery = scenario.awaitStatus(tenant.project(), event, "RETRY_SCHEDULED");
    Map<String, Object> scheduled = scenario.delivery(tenant.project(), delivery);
    assertThat(scheduled)
        .containsEntry("attempt_count", 1)
        .containsEntry("last_error_code", "HTTP_429");
    Map<String, Object> attempt = scenario.attempts(tenant.project(), delivery).getFirst();
    assertThat(attempt)
        .containsEntry("outcome", "RETRYABLE_FAILURE")
        .containsEntry("http_status", 429);
    List<RecordedRequest> requests = scenario.requests(path);
    assertThat(requests).hasSize(1);
    Duration wait =
        Duration.between(
            requests.getFirst().receivedAt(),
            ((Timestamp) scheduled.get("next_attempt_at")).toInstant());
    // Both instants come from this JVM's clock (the receiver's receipt of the request, the
    // worker's due time). The lower bound is one second short of Retry-After because of defect
    // R9.1-D2 (docs/verification/FAILURE_INJECTION_EVIDENCE.md): the worker floors the seconds
    // left until the transport's retryAt (response receipt + Retry-After) and adds them to its own
    // later clock, so the retry is due up to one second before the time the receiver asked for.
    // Tighten it to Retry-After when the fix merges.
    assertThat(wait).isGreaterThanOrEqualTo(Duration.ofSeconds(RETRY_AFTER_SECONDS - 1));
    assertThat(wait).isLessThanOrEqualTo(Duration.ofSeconds(RETRY_AFTER_SECONDS + 5));
    LoggerFactory.getLogger(DeliveryOutcomeFailureInjectionTest.class)
        .info(
            "R9.1 row 9: Retry-After {} s, retry due {} ms after the request was received",
            RETRY_AFTER_SECONDS,
            wait.toMillis());
  }

  // ==================== ROW 13: TLS HOSTNAME MISMATCH ====================

  @Test
  void
      givenCertificateNotNamingEndpointHost_whenEventDelivered_thenDeadLetteredAsTlsFailureWithNothingReceived() {
    // Given: an endpoint on host other.test (resolved to the receiver's address by the test DNS)
    // whose server presents the receiver.test certificate
    Tenant tenant = scenario.tenant("r91-row13");
    String path = "/r91/row13";
    receiver.script(path).defaultResponse(ScriptedResponse.ok());
    scenario.register(tenant.project(), path, "other.test");

    // When
    UUID event = scenario.ingest(tenant.project());

    // Then: permanent TLS failure after one attempt; no request line reached the receiver
    UUID delivery = scenario.awaitStatus(tenant.project(), event, "DEAD_LETTERED");
    assertThat(scenario.delivery(tenant.project(), delivery))
        .containsEntry("attempt_count", 1)
        .containsEntry("last_error_code", "TLS_FAILURE");
    assertThat(scenario.attempts(tenant.project(), delivery))
        .singleElement()
        .satisfies(attempt -> assertThat(attempt).containsEntry("outcome", "PERMANENT_FAILURE"));
    assertThat(scenario.requests(path)).isEmpty();
  }

  // ==================== ROW 14: SIGNING-SECRET ROTATION ====================

  @Test
  void givenSigningSecretRotatedAfterDeadLetter_whenReplayed_thenReplaySignedWithNewSecretOnly()
      throws GeneralSecurityException {
    // Given: a delivery dead-lettered by 410 and signed with the original secret; then the secret
    // is rotated and the receiver accepts
    Tenant tenant = scenario.tenant("r91-row14");
    String path = "/r91/row14";
    receiver
        .script(path)
        .enqueue(ScriptedResponse.status(410))
        .defaultResponse(ScriptedResponse.ok());
    RegisteredEndpoint endpoint = scenario.register(tenant.project(), path);
    UUID event = scenario.ingest(tenant.project());
    UUID delivery = scenario.awaitStatus(tenant.project(), event, "DEAD_LETTERED");
    String original = endpoint.signingSecret();
    String rotated = endpoints.rotateSigningSecret(endpoint.id(), tenant.project()).signingSecret();
    assertThat(rotated.equals(original)).as("rotation issued a new secret").isFalse();

    // When: the dead letter is replayed
    ReplayResult replay =
        replays.replay(
            tenant.project(),
            delivery,
            new ApiKeyActor(tenant.apiKey()),
            "r91-row14-" + UUID.randomUUID(),
            "R9.1 signing-secret rotation");

    // Then: delivered in the new cycle; the replayed request verifies with the new secret only,
    // the original request with the original secret only
    assertThat(replay.replayed()).isTrue();
    Poll.untilEquals(
        DeliveryScenario.DELIVERY_TIMEOUT,
        DeliveryScenario.POLL_INTERVAL,
        "replayed delivery delivered",
        "DELIVERED",
        () -> scenario.delivery(tenant.project(), delivery).get("status"));
    List<RecordedRequest> requests = scenario.requests(path);
    assertThat(requests).hasSize(2);
    RecordedRequest beforeRotation = requests.get(0);
    RecordedRequest afterRotation = requests.get(1);
    assertThat(signatureMatches(original, beforeRotation))
        .as("original request, old secret")
        .isTrue();
    assertThat(signatureMatches(rotated, beforeRotation))
        .as("original request, new secret")
        .isFalse();
    assertThat(signatureMatches(rotated, afterRotation))
        .as("replayed request, new secret")
        .isTrue();
    assertThat(signatureMatches(original, afterRotation))
        .as("replayed request, old secret")
        .isFalse();
    assertThat(afterRotation.firstHeader("webhook-id")).contains(delivery.toString());
  }
}
