package com.hookrelay.delivery.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.delivery.application.RejectedNotification;
import java.io.Serial;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Pure unit tests for {@link FanoutRejection}: the record never carries a payload, SQL or an
 * exception message (remediation step R5.5, audit M-18).
 */
class FanoutRejectionTest {

  // ==================== MESSAGE ID TESTS ====================

  @Test
  void givenOutboxIdAsMessageId_whenConstructed_thenKept() {
    // Given
    String messageId = UUID.randomUUID().toString();

    // When
    FanoutRejection rejection = rejection(messageId, null);

    // Then
    assertThat(rejection.messageId()).isEqualTo(messageId);
  }

  @ParameterizedTest(name = "{displayName} [{0}]")
  @ValueSource(strings = {"{\"eventId\":1}", "id with spaces", "id\nforged-log-line"})
  void givenUnsafeMessageId_whenConstructed_thenDropped(String messageId) {
    // When
    FanoutRejection rejection = rejection(messageId, null);

    // Then
    assertThat(rejection.messageId()).isNull();
  }

  @Test
  void givenMessageIdLongerThanColumn_whenConstructed_thenDropped() {
    // When
    FanoutRejection rejection = rejection("a".repeat(81), null);

    // Then
    assertThat(rejection.messageId()).isNull();
  }

  // ==================== DETAIL TESTS ====================

  @Test
  void givenFailure_whenDetailOf_thenClassNameOnly() {
    // Given: a failure whose message carries SQL and data
    var failure = new IllegalStateException("SELECT payload FROM events WHERE secret = 'x'");

    // When
    String detail = FanoutRejection.detailOf(failure);

    // Then
    assertThat(detail).isEqualTo("java.lang.IllegalStateException");
    assertThat(rejection(null, detail).detail()).isEqualTo(detail);
  }

  @Test
  void givenNestedFailureClass_whenDetailOf_thenAcceptedByTheRecord() {
    // Given: a nested class, whose binary name contains $
    var failure = new NestedFailure();

    // When
    String detail = FanoutRejection.detailOf(failure);

    // Then
    assertThat(detail).isEqualTo(FanoutRejectionTest.class.getName() + "$NestedFailure");
    assertThat(rejection(null, detail).detail()).isEqualTo(detail);
  }

  @ParameterizedTest(name = "{displayName} [{0}]")
  @ValueSource(strings = {"duplicate key value violates", "SELECT * FROM events", "{\"data\":1}"})
  void givenDetailThatIsNotClassName_whenConstructed_thenRejected(String detail) {
    // When / Then
    assertThatThrownBy(() -> rejection(null, detail))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("A rejection detail is an exception class name");
  }

  // ==================== REASON TESTS ====================

  @ParameterizedTest(name = "{displayName} [{0}]")
  @EnumSource(RejectedNotification.Reason.class)
  void givenEveryParserAndServiceRejectionReason_whenRecorded_thenSameRecordReasonExists(
      RejectedNotification.Reason reason) {
    // When: the consumer maps the thrown reason by name
    FanoutRejection.Reason recorded = FanoutRejection.Reason.valueOf(reason.name());

    // Then
    assertThat(recorded.name()).isEqualTo(reason.name());
  }

  // ==================== INVARIANT TESTS ====================

  @ParameterizedTest(name = "{displayName} [{0}]")
  @NullAndEmptySource
  @ValueSource(strings = {"host with space"})
  void givenInvalidConsumerInstance_whenConstructed_thenRejected(String instance) {
    // When / Then
    assertThatThrownBy(() ->
            new FanoutRejection(
                null, null, null, null, FanoutRejection.Reason.MALFORMED, null, 1, false, instance))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void givenNegativeBodySize_whenConstructed_thenRejected() {
    // When / Then
    assertThatThrownBy(() ->
            new FanoutRejection(
                null, null, null, null, FanoutRejection.Reason.TOO_LARGE, null, -1, false, "h"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static final class NestedFailure extends RuntimeException {
    @Serial private static final long serialVersionUID = 1L;
  }

  private static FanoutRejection rejection(String messageId, String detail) {
    return new FanoutRejection(
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        messageId,
        FanoutRejection.Reason.INVARIANT_FAILURE,
        detail,
        10,
        false,
        "host-1");
  }
}
