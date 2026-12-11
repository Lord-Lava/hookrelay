package com.hookrelay.delivery.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.delivery.application.FanoutProperties;
import com.hookrelay.delivery.application.RejectedNotification;
import com.hookrelay.delivery.messaging.FanoutConsumer.FailureClass;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.TransactionTimedOutException;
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

  // ==================== CONSUMER FAILURE CLASSIFICATION TESTS (R5.5) ====================

  @ParameterizedTest(name = "{displayName} [SQLSTATE {0} -> {1}]")
  @CsvSource({
    "08006, INFRASTRUCTURE",
    "08001, INFRASTRUCTURE",
    "53300, INFRASTRUCTURE",
    "53200, INFRASTRUCTURE",
    "57P01, INFRASTRUCTURE",
    "57P02, INFRASTRUCTURE",
    "57P03, INFRASTRUCTURE",
    "40001, CONTENTION",
    "40P01, CONTENTION",
    "55P03, CONTENTION",
    "57014, CONTENTION",
    "23505, POISON",
    "23503, POISON",
    "42601, POISON",
    "22003, POISON"
  })
  void givenSqlStatesAndSpringExceptions_whenClassify_thenInfrastructureContentionOrPoison(
      String state, FailureClass expected) {
    // Given: an untranslated PostgreSQL failure, as Spring leaves some SQLSTATE classes
    var failure =
        new UncategorizedSQLException(
            "test", "SELECT synthetic", new SQLException("synthetic", state));

    // When
    FailureClass actual = FanoutConsumer.classify(failure);

    // Then
    assertThat(actual).isEqualTo(expected);
  }

  @ParameterizedTest(name = "{displayName} [{0}]")
  @MethodSource("springFailures")
  void givenSpringExceptions_whenClassify_thenInfrastructureContentionOrPoison(
      String description, RuntimeException failure, FailureClass expected) {
    // When
    FailureClass actual = FanoutConsumer.classify(failure);

    // Then
    assertThat(actual).as(description).isEqualTo(expected);
  }

  static Stream<Arguments> springFailures() {
    return Stream.of(
        Arguments.of(
            "no connection for the transaction",
            new CannotCreateTransactionException("synthetic"),
            FailureClass.INFRASTRUCTURE),
        Arguments.of(
            "resource failure",
            new DataAccessResourceFailureException("synthetic"),
            FailureClass.INFRASTRUCTURE),
        Arguments.of(
            "no JDBC connection",
            new CannotGetJdbcConnectionException("synthetic"),
            FailureClass.INFRASTRUCTURE),
        Arguments.of(
            "commit failed",
            new TransactionSystemException("synthetic"),
            FailureClass.INFRASTRUCTURE),
        Arguments.of(
            "commit lost: the rollback on the closed connection failed (R9.1-D1)",
            new TransactionSystemException(
                "JDBC rollback failed", new SQLException("Connection is closed")),
            FailureClass.INFRASTRUCTURE),
        Arguments.of(
            "I/O failure in the chain",
            new UncheckedIOException(new IOException("synthetic")),
            FailureClass.INFRASTRUCTURE),
        Arguments.of(
            "connection refused while opening the transaction",
            new CannotCreateTransactionException(
                "synthetic", new SQLException("synthetic", "08001")),
            FailureClass.INFRASTRUCTURE),
        Arguments.of(
            "lock timeout translated",
            new CannotAcquireLockException("synthetic", new SQLException("synthetic", "55P03")),
            FailureClass.CONTENTION),
        Arguments.of(
            "statement timeout translated as a resource failure (SQLSTATE class 57)",
            new DataAccessResourceFailureException(
                "synthetic", new SQLException("synthetic", "57014")),
            FailureClass.CONTENTION),
        Arguments.of(
            "query timeout", new QueryTimeoutException("synthetic"), FailureClass.CONTENTION),
        Arguments.of(
            "pessimistic locking failure",
            new PessimisticLockingFailureException("synthetic"),
            FailureClass.CONTENTION),
        Arguments.of(
            "recoverable data access",
            new RecoverableDataAccessException("synthetic"),
            FailureClass.CONTENTION),
        Arguments.of(
            "transaction timed out",
            new TransactionTimedOutException("synthetic"),
            FailureClass.CONTENTION),
        Arguments.of(
            "integrity violation",
            new DataIntegrityViolationException("synthetic"),
            FailureClass.POISON),
        Arguments.of(
            "invalid fan-out body",
            new IllegalArgumentException("Invalid fan-out body"),
            FailureClass.POISON),
        Arguments.of(
            "recipient capacity exceeded",
            new IllegalStateException("Recipient capacity exceeded"),
            FailureClass.POISON));
  }

  // ==================== CONTENTION REQUEUE COUNT TESTS (R5.5) ====================

  @Test
  void givenRepeatedContention_whenIncrement_thenCountsPerMessageUntilForgotten() {
    // Given
    var counts = new FanoutConsumer.RequeueCounts(10, () -> {});

    // When
    counts.increment("a");
    counts.increment("b");
    int third = counts.increment("a");
    counts.forget("a");
    int afterForget = counts.increment("a");

    // Then
    assertThat(third).isEqualTo(2);
    assertThat(afterForget).isEqualTo(1);
    assertThat(counts.size()).isEqualTo(2);
  }

  @Test
  void givenCapacityReached_whenNewMessageCounted_thenLongestTrackedMessageForgotten() {
    // Given: capacity 3, filled with a, b, c; b counted again (insertion order is unchanged)
    var evictions = new AtomicInteger();
    var counts = new FanoutConsumer.RequeueCounts(3, evictions::incrementAndGet);
    counts.increment("a");
    counts.increment("b");
    counts.increment("c");
    counts.increment("b");

    // When
    counts.increment("d");

    // Then: a was tracked longest and is forgotten, which is reported once; b keeps its count
    assertThat(evictions).hasValue(1);
    assertThat(counts.size()).isEqualTo(3);
    assertThat(counts.increment("a")).isEqualTo(1);
    assertThat(counts.increment("c")).isEqualTo(2);
    assertThat(FanoutConsumer.MAX_TRACKED_REQUEUES).isEqualTo(10_000);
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
    assertThatThrownBy(() -> new FanoutProperties(true, false, Instant.now(), 2, 10, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new FanoutProperties(true, true, null, 2, 10, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new FanoutProperties(false, false, null, 9, 10, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new FanoutProperties(false, false, null, 2, 51, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(new FanoutProperties(false, false, null, 2, 10, null).enabled()).isFalse();
  }

  @ParameterizedTest(name = "{displayName} [{0}]")
  @ValueSource(ints = {0, -1, 101})
  void givenContentionMaxRedeliveriesOutsideBounds_whenConstructed_thenRejected(int value) {
    // When / Then
    assertThatThrownBy(() -> new FanoutProperties(false, false, null, 2, 10, value))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("hookrelay.fanout.contention-max-redeliveries must be from 1 to 100");
  }

  @Test
  void givenNoContentionMaxRedeliveries_whenConstructed_thenDefaultTen() {
    // When
    var properties = new FanoutProperties(false, false, null, 2, 10, null);

    // Then
    assertThat(properties.contentionMaxRedeliveries()).isEqualTo(10);
    assertThat(new FanoutProperties(false, false, null, 2, 10, 100).contentionMaxRedeliveries())
        .isEqualTo(100);
  }
}
