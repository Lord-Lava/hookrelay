package com.hookrelay.notification.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.common.DisplayText;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Pure unit tests of {@link SingleLine} ({@code docs/EMAIL_PLAN.md} Section 8.3). */
class SingleLineTest {

  // ==================== REMOVAL TESTS ====================

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Acme\r\nBcc: victim@example.com",
        "Acme\u0000\u0007\u001b",
        "Acme\u202e\u202d\u202a",
        "Acme\u2066\u2067\u2068\u2069",
        "Acme\u200b\ufeff",
        "Acme\ue000",
        "Acme\ud800"
      })
  void givenControlFormatBidiOrSurrogateInput_whenSanitized_thenOnlyDisplayableTextRemains(
      String raw) {
    // When
    String sanitized = SingleLine.sanitize(raw, 200);

    // Then: one line, every code point displayable
    assertThat(sanitized).doesNotContain("\r", "\n").startsWith("Acme");
    assertThat(sanitized.codePoints()).allMatch(DisplayText::displayable);
  }

  @Test
  void givenWhiteSpaceRuns_whenSanitized_thenCollapsedAndTrimmed() {
    // When
    String sanitized = SingleLine.sanitize("  Acme \t\n  Corp  ", 200);

    // Then
    assertThat(sanitized).isEqualTo("Acme Corp");
  }

  @Test
  void givenDecomposedCharacters_whenSanitized_thenNfcNormalized() {
    // When: e followed by a combining acute accent
    String sanitized = SingleLine.sanitize("Cafe\u0301", 200);

    // Then
    assertThat(sanitized).isEqualTo("Caf\u00e9");
  }

  // ==================== LENGTH TESTS ====================

  @ParameterizedTest
  @ValueSource(ints = {59, 60})
  void givenValueAtOrBelowTheLimit_whenSanitized_thenUnchanged(int length) {
    // When
    String sanitized = SingleLine.sanitize("a".repeat(length), 60);

    // Then
    assertThat(sanitized).hasSize(length);
  }

  @Test
  void givenValueOneAboveTheLimit_whenSanitized_thenTruncatedWithEllipsis() {
    // When
    String sanitized = SingleLine.sanitize("a".repeat(61), 60);

    // Then
    assertThat(sanitized.codePointCount(0, sanitized.length())).isEqualTo(60);
    assertThat(sanitized).endsWith(SingleLine.ELLIPSIS);
  }

  @Test
  void givenSupplementaryCharacters_whenTruncated_thenNoSurrogateIsSplit() {
    // When: 61 emoji, each two UTF-16 units
    String sanitized = SingleLine.sanitize("\ud83d\ude00".repeat(61), 60);

    // Then
    assertThat(sanitized.codePointCount(0, sanitized.length())).isEqualTo(60);
    assertThat(sanitized.codePoints())
        .noneMatch(codePoint -> Character.getType(codePoint) == Character.SURROGATE);
  }

  @Test
  void givenLimitBelowTwo_whenSanitized_thenRefused() {
    // When / Then
    assertThatThrownBy(() -> SingleLine.sanitize("Acme", 1))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
