package com.hookrelay.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link DisplayText} (PR #48 review, comment 19): the code points a name shown
 * to other users may not hold. Tests follow BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class DisplayTextTest {

  // ==================== REFUSED ====================

  @ParameterizedTest(name = "U+{0}")
  @ValueSource(
      strings = {
        "0000",
        "0007",
        "001B",
        "007F",
        "0085", // Cc
        "00AD",
        "061C",
        "200B",
        "200E",
        "202A",
        "202E",
        "2066",
        "2069",
        "FEFF", // Cf
        "E000",
        "F8FF",
        "F0000", // Co
        "0378",
        "E0080", // Cn
        "D800",
        "DFFF" // Cs, unpaired
      })
  void givenInvisibleOrUndefinedCodePoint_whenChecked_thenNotDisplayable(String hex) {
    // Given
    int codePoint = Integer.parseInt(hex, 16);

    // When
    boolean displayable = DisplayText.displayable(codePoint);

    // Then
    assertThat(displayable).isFalse();
    assertThat(DisplayText.displayable("Acme" + Character.toString(codePoint))).isFalse();
  }

  // ==================== ACCEPTED ====================

  @ParameterizedTest(name = "{0}")
  @CsvSource({"Acme Corp", "Dév Ëxample", "株式会社", "Ąćme-Ltd. (EU)", "Acme 😀"})
  void givenVisibleText_whenChecked_thenDisplayable(String text) {
    // When / Then
    assertThat(DisplayText.displayable(text)).isTrue();
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "\u0915\u094D\u200D\u0937", // Devanagari: half form requested with a joiner
        "\u0645\u06CC\u200C\u062E\u0648\u0627\u0647\u0645", // Persian: non-joiner inside a word
        "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67" // emoji family sequence
      })
  void givenTextNeedingZeroWidthJoiners_whenChecked_thenDisplayable(String text) {
    // When / Then
    assertThat(DisplayText.displayable(text)).isTrue();
  }
}
