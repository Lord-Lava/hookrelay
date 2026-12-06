package com.hookrelay.project.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link Environment}: the three spellings of V1's CHECK on {@code
 * projects.environment}, exact lower case only. Tests follow BDD naming convention:
 * givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class EnvironmentTest {

  // ==================== PARSING TESTS ====================

  @Test
  void givenEnvironments_whenSpelled_thenTheDatabaseValuesOfV1() {
    // When / Then
    assertThat(Arrays.stream(Environment.values()).map(Environment::databaseValue))
        .containsExactly("development", "staging", "production");
  }

  @ParameterizedTest
  @ValueSource(strings = {"development", "staging", "production"})
  void givenLowerCaseName_whenParsed_thenItsEnvironment(String value) {
    // When / Then
    assertThat(Environment.parse(value)).map(Environment::databaseValue).contains(value);
    assertThat(Environment.fromDatabase(value).databaseValue()).isEqualTo(value);
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"Staging", "PRODUCTION", "qa", " staging", "dev"})
  void givenAnyOtherSpelling_whenParsed_thenEmptyAndCorruptRowRefused(String value) {
    // When / Then
    assertThat(Environment.parse(value)).isEmpty();
    assertThatThrownBy(() -> Environment.fromDatabase(value))
        .isInstanceOf(IllegalStateException.class);
  }
}
