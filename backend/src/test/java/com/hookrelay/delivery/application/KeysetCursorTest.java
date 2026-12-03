package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.delivery.application.KeysetCursor.DeliveryPosition;
import com.hookrelay.delivery.application.KeysetCursor.SequencePosition;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link KeysetCursor}: round trips, the scope binding and strict decoding.
 * Tests follow BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class KeysetCursorTest {

  private static final UUID PROJECT = UUID.fromString("6f1d3a52-6c3e-4cf4-9f43-2d6f2b7c9e10");
  private static final UUID DELIVERY = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e");
  private static final String SCOPE = KeysetCursor.scope("deliveries", PROJECT, "DEAD_LETTERED");

  // ==================== ROUND TRIP TESTS ====================

  @ParameterizedTest
  @ValueSource(
      strings = {
        "1970-01-01T00:00:00Z",
        "2026-12-01T12:00:00.123456Z",
        "2026-12-01T12:00:00.000001Z",
        "9999-12-31T23:59:59.999999Z"
      })
  void givenDeliveryPosition_whenEncodedAndDecoded_thenSamePosition(String createdAt) {
    // Given
    DeliveryPosition position = new DeliveryPosition(Instant.parse(createdAt), DELIVERY);

    // When
    String cursor = KeysetCursor.encode(position, SCOPE);

    // Then
    assertThat(KeysetCursor.decodeDelivery(cursor, SCOPE)).isEqualTo(position);
    assertThat(cursor).matches("[A-Za-z0-9_-]+").hasSizeLessThanOrEqualTo(KeysetCursor.MAX_LENGTH);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1, 42, 999_999_999})
  void givenSequencePosition_whenEncodedAndDecoded_thenSameNumber(int number) {
    // Given
    String scope = KeysetCursor.scope("attempts", PROJECT, DELIVERY);

    // When
    String cursor = KeysetCursor.encode(new SequencePosition(number), scope);

    // Then
    assertThat(KeysetCursor.decodeSequence(cursor, scope).number()).isEqualTo(number);
  }

  @Test
  void givenDeliveryPosition_whenEncoded_thenTextIsTimeIdAndBinding() {
    // Given
    DeliveryPosition position =
        new DeliveryPosition(Instant.parse("2026-12-01T12:00:00.5Z"), DELIVERY);

    // When
    String text = text(KeysetCursor.encode(position, SCOPE));

    // Then
    assertThat(text).matches("1796126400\\.500000000\\|" + DELIVERY + "\\|[0-9a-f]{16}");
  }

  // ==================== SCOPE BINDING TESTS ====================

  @Test
  void givenCursorOfAnotherScope_whenDecoding_thenInvalidCursorException() {
    // Given: the same position issued for another project, another filter and another resource
    DeliveryPosition position =
        new DeliveryPosition(Instant.parse("2026-12-01T12:00:00Z"), DELIVERY);
    String otherProject =
        KeysetCursor.encode(
            position, KeysetCursor.scope("deliveries", UUID.randomUUID(), "DEAD_LETTERED"));
    String otherFilter =
        KeysetCursor.encode(position, KeysetCursor.scope("deliveries", PROJECT, "PENDING"));
    String attempts =
        KeysetCursor.encode(
            new SequencePosition(3), KeysetCursor.scope("attempts", PROJECT, DELIVERY));

    // When / Then
    for (String cursor : new String[] {otherProject, otherFilter}) {
      assertThatThrownBy(() -> KeysetCursor.decodeDelivery(cursor, SCOPE))
          .isInstanceOf(InvalidCursorException.class)
          .hasMessage("Invalid cursor");
    }
    assertThatThrownBy(() ->
            KeysetCursor.decodeSequence(attempts, KeysetCursor.scope("cycles", PROJECT, DELIVERY)))
        .isInstanceOf(InvalidCursorException.class);
  }

  @Test
  void givenScopeParts_whenScoped_thenAbsentPartsAreEmptyAndPositionsMatter() {
    // Given / When
    String first = KeysetCursor.scope("deliveries", PROJECT, null, DELIVERY);
    String swapped = KeysetCursor.scope("deliveries", PROJECT, DELIVERY, null);

    // Then
    assertThat(first).isEqualTo("deliveries\n" + PROJECT + "\n\n" + DELIVERY);
    assertThat(first).isNotEqualTo(swapped);
  }

  // ==================== STRICT DECODING TESTS ====================

  /** Texts of sequence cursors; {@code {b}} stands for the correct binding of the scope. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "-1|{b}",
        "1234567890|{b}",
        "007|{b}",
        "3",
        "3|",
        "3|{b}0",
        "3|{B}",
        "3.000000000|{b}",
        "1764590400.000000000|0f8fad5b-d9cb-469f-a165-70867728950e|{b}"
      })
  void givenMalformedSequenceText_whenDecoding_thenInvalidCursorException(String text) {
    // Given
    String scope = KeysetCursor.scope("attempts", PROJECT, DELIVERY);
    String cursor =
        base64(
            text.replace("{b}", binding(scope))
                .replace("{B}", binding(scope).toUpperCase(Locale.ROOT)));

    // When / Then
    assertThatThrownBy(() -> KeysetCursor.decodeSequence(cursor, scope))
        .isInstanceOf(InvalidCursorException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"%%%", "abc=", "a b", "A", "ÄÖ"})
  void givenTextOutsideBase64Url_whenDecoding_thenInvalidCursorException(String cursor) {
    // When / Then
    assertThatThrownBy(() -> KeysetCursor.decodeDelivery(cursor, SCOPE))
        .isInstanceOf(InvalidCursorException.class);
    assertThatThrownBy(() -> KeysetCursor.decodeSequence(cursor, SCOPE))
        .isInstanceOf(InvalidCursorException.class);
  }

  @Test
  void givenNonCanonicalBase64Tail_whenDecoding_thenInvalidCursorException() {
    // Given: the same bytes as a valid cursor with a padding bit set in the last character
    // ("15|" and the 16-digit binding are 19 bytes, so the last character carries 4 unused bits)
    String valid = KeysetCursor.encode(new SequencePosition(15), SCOPE);
    char last = valid.charAt(valid.length() - 1);
    String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    String tampered =
        valid.substring(0, valid.length() - 1) + alphabet.charAt(alphabet.indexOf(last) | 1);
    assertThat(tampered).isNotEqualTo(valid);

    // When / Then
    assertThatThrownBy(() -> KeysetCursor.decodeSequence(tampered, SCOPE))
        .isInstanceOf(InvalidCursorException.class);
  }

  @Test
  void givenNullCursor_whenDecoding_thenInvalidCursorException() {
    // When / Then
    assertThatThrownBy(() -> KeysetCursor.decodeDelivery(null, SCOPE))
        .isInstanceOf(InvalidCursorException.class);
  }

  // ==================== POSITION BOUNDS TESTS ====================

  @ParameterizedTest
  @ValueSource(strings = {"1969-12-31T23:59:59Z", "+10000-01-01T00:00:00Z"})
  void givenCreatedAtOutsideCursorRange_whenEncoding_thenIllegalArgumentException(
      String createdAt) {
    // Given
    DeliveryPosition position = new DeliveryPosition(Instant.parse(createdAt), DELIVERY);

    // When / Then
    assertThatThrownBy(() -> KeysetCursor.encode(position, SCOPE))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void givenNegativeNumber_whenCreatingSequencePosition_thenIllegalArgumentException() {
    // When / Then
    assertThatThrownBy(() -> new SequencePosition(-1)).isInstanceOf(IllegalArgumentException.class);
  }

  // ==================== HELPERS ====================

  private static String text(String cursor) {
    return new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII);
  }

  private static String base64(String text) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(text.getBytes(StandardCharsets.UTF_8));
  }

  /** The binding the codec writes for {@code scope}, read back from a cursor it encoded. */
  private static String binding(String scope) {
    String text = text(KeysetCursor.encode(new SequencePosition(0), scope));
    return text.substring(text.indexOf('|') + 1);
  }
}
