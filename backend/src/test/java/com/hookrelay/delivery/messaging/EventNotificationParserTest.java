package com.hookrelay.delivery.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.delivery.application.FanoutProperties;
import com.hookrelay.delivery.application.RejectedNotification;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.jdbc.UncategorizedSQLException;
import tools.jackson.databind.json.JsonMapper;

class EventNotificationParserTest {
  private static final String EVENT = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
  private static final String PROJECT = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
  private final EventNotificationParser parser =
      new EventNotificationParser(JsonMapper.builder().build());
  private final String body =
      """
      {"eventId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","projectId":"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
       "eventType":"test.created","createdAt":"2026-11-20T00:00:00Z","data":{}}
      """;

  private Message message(String json) {
    var props = new MessageProperties();
    props.setContentType("application/json");
    props.setMessageId(UUID.randomUUID().toString());
    return new Message(json.getBytes(StandardCharsets.UTF_8), props);
  }

  @Test
  void distinguishesTransientDatabaseFailuresFromPoisonInvariants() {
    for (String state :
        List.of("08006", "40001", "40P01", "55P03", "57014", "53300", "57P01", "57P02", "57P03"))
      assertThat(
              FanoutConsumer.retryable(
                  new UncategorizedSQLException(
                      "test", "SELECT synthetic", new SQLException("synthetic", state))))
          .isTrue();
    for (String state : List.of("23505", "23503", "42601"))
      assertThat(
              FanoutConsumer.retryable(
                  new UncategorizedSQLException(
                      "test", "SELECT synthetic", new SQLException("synthetic", state))))
          .isFalse();
    assertThat(FanoutConsumer.retryable(new IllegalStateException("synthetic"))).isFalse();
  }

  @Test
  void acceptsTheExistingUnversionedPublisherEnvelope() {
    var input = message(body);
    var parsed = parser.parse(input);
    assertThat(parsed.outboxId().toString()).isEqualTo(input.getMessageProperties().getMessageId());
    assertThat(parsed.eventType()).isEqualTo("test.created");
  }

  @Test
  void rejectsDuplicateKeysTrailingDocumentsAndInvalidSchema() {
    for (String invalid :
        List.of(
            body + "{}",
            body.replace("\"eventType\":", "\"eventType\":\"bad\",\"eventType\":"),
            body.replace("\"data\":{}", "\"data\":[]"),
            body.replace("2026-11-20T00:00:00Z", "not-a-date"),
            body.replace("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "a-a-a-a-a"),
            "null",
            "[]",
            "{}"))
      assertThatThrownBy(() -> parser.parse(message(invalid)))
          .isInstanceOf(RejectedNotification.class)
          .hasMessage("MALFORMED");
  }

  @Test
  void rejectsMissingMessageIdUnsupportedContentTypeAndOversizeBeforeParsing() {
    var noId = message(body);
    noId.getMessageProperties().setMessageId(null);
    assertThatThrownBy(() -> parser.parse(noId)).hasMessage("MALFORMED");
    var wrongType = message(body);
    wrongType.getMessageProperties().setContentType("application/x-java-serialized-object");
    assertThatThrownBy(() -> parser.parse(wrongType)).hasMessage("MALFORMED");
    assertThatThrownBy(() ->
            parser.parse(
                new Message(new byte[1024 * 1024 + 1], message(body).getMessageProperties())))
        .hasMessage("TOO_LARGE");
  }

  // ==================== ENVELOPE VERSION TESTS (ADR-021) ====================

  @Test
  void givenLegacyFiveFieldEnvelope_whenParse_thenSchemaVersionOne() {
    // Given: the body the current producer writes, without schemaVersion
    var input = message(body);

    // When
    var parsed = parser.parse(input);

    // Then
    assertThat(parsed.schemaVersion()).isEqualTo(1);
    assertThat(parsed.carriesMetadata()).isTrue();
    assertThat(parsed.outboxId().toString()).isEqualTo(input.getMessageProperties().getMessageId());
    assertThat(parsed.projectId()).isEqualTo(UUID.fromString(PROJECT));
    assertThat(parsed.eventId()).isEqualTo(UUID.fromString(EVENT));
    assertThat(parsed.eventType()).isEqualTo("test.created");
    assertThat(parsed.createdAt()).isEqualTo(Instant.parse("2026-11-20T00:00:00Z"));
  }

  @Test
  void givenVersionOneEnvelopeWithSchemaVersion_whenParse_thenAccepted() {
    // Given
    var input = message(body.replace("{\"eventId\"", "{\"schemaVersion\":1,\"eventId\""));

    // When
    var parsed = parser.parse(input);

    // Then
    assertThat(parsed.schemaVersion()).isEqualTo(1);
    assertThat(parsed.eventType()).isEqualTo("test.created");
    assertThat(parsed.createdAt()).isEqualTo(Instant.parse("2026-11-20T00:00:00Z"));
  }

  @Test
  void givenVersionTwoThinEnvelope_whenParse_thenAcceptedWithoutTypeAndCreatedAt() {
    // Given
    UUID outboxId = UUID.randomUUID();
    var input = message(thin(outboxId), outboxId);

    // When
    var parsed = parser.parse(input);

    // Then
    assertThat(parsed.schemaVersion()).isEqualTo(2);
    assertThat(parsed.carriesMetadata()).isFalse();
    assertThat(parsed.outboxId()).isEqualTo(outboxId);
    assertThat(parsed.projectId()).isEqualTo(UUID.fromString(PROJECT));
    assertThat(parsed.eventId()).isEqualTo(UUID.fromString(EVENT));
    assertThat(parsed.eventType()).isNull();
    assertThat(parsed.createdAt()).isNull();
  }

  @Test
  void givenVersionTwoEnvelopeWithForeignOutboxId_whenParse_thenMalformed() {
    // Given: the body names another outbox row than the AMQP message ID
    UUID messageId = UUID.randomUUID();
    var input = message(thin(UUID.randomUUID()), messageId);

    // When / Then
    assertThatThrownBy(() -> parser.parse(input))
        .isInstanceOf(RejectedNotification.class)
        .hasMessage("MALFORMED");
  }

  @ParameterizedTest(name = "{displayName} [{0}]")
  @ValueSource(strings = {"0", "3", "-1", "99", "2147483648", "99999999999999999999"})
  void givenUnknownSchemaVersion_whenParse_thenUnsupportedSchemaVersion(String version) {
    // Given: an integer version this build does not know, whatever the rest of the body holds
    var input = message("{\"schemaVersion\":" + version + ",\"anything\":{\"new\":true}}");

    // When / Then
    assertThatThrownBy(() -> parser.parse(input))
        .isInstanceOf(RejectedNotification.class)
        .hasMessage("UNSUPPORTED_SCHEMA_VERSION")
        .satisfies(rejected ->
            assertThat(((RejectedNotification) rejected).reason())
                .isEqualTo(RejectedNotification.Reason.UNSUPPORTED_SCHEMA_VERSION));
  }

  @ParameterizedTest(name = "{displayName} [{0}]")
  @ValueSource(strings = {"\"2\"", "2.0", "1.5", "null", "true", "{}"})
  void givenNonIntegerSchemaVersion_whenParse_thenMalformed(String version) {
    // Given
    UUID outboxId = UUID.randomUUID();
    var input =
        message(
            thin(outboxId).replace("\"schemaVersion\":2", "\"schemaVersion\":" + version),
            outboxId);

    // When / Then
    assertThatThrownBy(() -> parser.parse(input))
        .isInstanceOf(RejectedNotification.class)
        .hasMessage("MALFORMED");
  }

  @ParameterizedTest(name = "{displayName} [{0}]")
  @ValueSource(
      strings = {
        "{\"schemaVersion\":2,\"eventId\":\"%2$s\",\"projectId\":\"%3$s\"}",
        "{\"schemaVersion\":2,\"eventId\":\"%2$s\",\"projectId\":\"%3$s\",\"outboxId\":\"%1$s\",\"data\":{}}",
        "{\"schemaVersion\":2,\"eventId\":\"%2$s\",\"projectId\":\"%3$s\",\"outboxId\":\"%1$s\",\"eventType\":\"test.created\"}",
        "{\"schemaVersion\":2,\"eventId\":\"%2$s\",\"projectId\":\"%3$s\",\"outboxId\":\"%1$S\"}",
        "{\"schemaVersion\":1,\"eventId\":\"%2$s\",\"projectId\":\"%3$s\",\"outboxId\":\"%1$s\"}",
        "{\"schemaVersion\":1,\"eventId\":\"%2$s\",\"projectId\":\"%3$s\",\"eventType\":\"t\",\"createdAt\":\"2026-11-20T00:00:00Z\"}"
      })
  void givenEnvelopeNotMatchingItsVersionShape_whenParse_thenMalformed(String template) {
    // Given
    UUID outboxId = UUID.randomUUID();
    var input = message(template.formatted(outboxId, EVENT, PROJECT), outboxId);

    // When / Then
    assertThatThrownBy(() -> parser.parse(input))
        .isInstanceOf(RejectedNotification.class)
        .hasMessage("MALFORMED");
  }

  private static String thin(UUID outboxId) {
    return "{\"schemaVersion\":2,\"eventId\":\"%s\",\"projectId\":\"%s\",\"outboxId\":\"%s\"}"
        .formatted(EVENT, PROJECT, outboxId);
  }

  private Message message(String json, UUID messageId) {
    var input = message(json);
    input.getMessageProperties().setMessageId(messageId.toString());
    return input;
  }

  @Test
  void activationRequiresReviewedCutoffAndBoundedConcurrency() {
    assertThatThrownBy(() -> new FanoutProperties(true, false, Instant.now(), 2, 10))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new FanoutProperties(true, true, null, 2, 10))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new FanoutProperties(false, false, null, 9, 10))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new FanoutProperties(false, false, null, 2, 51))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(new FanoutProperties(false, false, null, 2, 10).enabled()).isFalse();
  }
}
