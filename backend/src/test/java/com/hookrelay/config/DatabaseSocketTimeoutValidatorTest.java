package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.util.Map;
import java.util.OptionalInt;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link DatabaseSocketTimeout} and {@link DatabaseSocketTimeoutValidator}
 * (defect R9.1-D1). The pools are never started, so no database is needed.
 */
@ExtendWith(MockitoExtension.class)
class DatabaseSocketTimeoutValidatorTest {

  private static final String URL = "jdbc:postgresql://postgres:5432/hookrelay";

  @Mock private DataSource otherDataSource;

  private final DatabaseSocketTimeoutValidator validator = new DatabaseSocketTimeoutValidator();

  // ==================== CONFIGURED VALUE TESTS ====================

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "jdbc:postgresql://postgres:5432/hookrelay                              | 60 | 60",
        "jdbc:postgresql://postgres:5432/hookrelay?sslmode=require&socketTimeout=5 | 60 | 5",
        "jdbc:postgresql://postgres:5432/hookrelay?socketTimeout=5&socketTimeout=7 | 60 | 7",
        "jdbc:postgresql://postgres:5432/hookrelay?sockettimeout=5              | 60 | 60"
      })
  void givenUrlAndPoolProperty_whenConfiguredRead_thenUrlParameterWinsAsInPgjdbc(
      String url, String property, String expected) {
    // When
    String configured =
        DatabaseSocketTimeout.configured(url, Map.of(DatabaseSocketTimeout.PROPERTY, property))
            .orElseThrow();

    // Then
    assertThat(configured).isEqualTo(expected);
  }

  @Test
  void givenNeitherUrlNorPoolProperty_whenConfiguredRead_thenEmpty() {
    // When / Then
    assertThat(DatabaseSocketTimeout.configured(URL, Map.of())).isEmpty();
    assertThat(DatabaseSocketTimeout.configured(null, Map.of())).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({"0, 0, 0", "60, 1, 60", "2147483, 1, 2147483"})
  void givenValueInRange_whenParsed_thenSeconds(String text, int minimum, int expected) {
    // When / Then
    assertThat(DatabaseSocketTimeout.seconds(text, minimum)).isEqualTo(OptionalInt.of(expected));
  }

  @ParameterizedTest
  @CsvSource({"0, 1", "-1, 0", "2147484, 0", "60s, 0", "'', 0", "1.5, 0", "' 60 ', 0"})
  void givenValueOutOfRange_whenParsed_thenEmpty(String text, int minimum) {
    // When / Then
    assertThat(DatabaseSocketTimeout.seconds(text, minimum)).isEmpty();
  }

  // ==================== VALIDATION TESTS ====================

  @ParameterizedTest
  @ValueSource(strings = {"0", "3", "60", "2147483"})
  void givenValidPoolProperty_whenValidated_thenStarts(String value) {
    // Given
    HikariDataSource pool = pool(URL, value);

    // When / Then
    assertThatCode(() -> validator.postProcessAfterInitialization(pool, "dataSource"))
        .doesNotThrowAnyException();
  }

  @ParameterizedTest
  @ValueSource(strings = {"-1", "2147484", "60s", "abc"})
  void givenInvalidPoolProperty_whenValidated_thenFailsNamingKeysOnly(String value) {
    // Given
    HikariDataSource pool = pool(URL, value);

    // When / Then
    assertThatThrownBy(() -> validator.postProcessAfterInitialization(pool, "dataSource"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(DatabaseSocketTimeout.KEY)
        .hasMessageContaining(DatabaseSocketTimeout.VARIABLE)
        .message()
        .doesNotContain(value);
  }

  @ParameterizedTest
  @ValueSource(strings = {"-5", "%2060%20"})
  void givenInvalidUrlParameter_whenValidated_thenFails(String value) {
    // Given: the URL's parameter wins over a valid pool property
    HikariDataSource pool = pool(URL + "?socketTimeout=" + value, "60");

    // When / Then
    assertThatThrownBy(() -> validator.postProcessAfterInitialization(pool, "dataSource"))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void givenUnsetSocketTimeout_whenValidated_thenStarts() {
    // Given: pgjdbc's default (no bound); production rule CFG-17 refuses it
    HikariDataSource pool = new HikariDataSource();
    pool.setJdbcUrl(URL);

    // When / Then
    assertThatCode(() -> validator.postProcessAfterInitialization(pool, "dataSource"))
        .doesNotThrowAnyException();
  }

  @Test
  void givenOtherBean_whenPostProcessed_thenReturnedUnchecked() {
    // When
    Object processed = validator.postProcessAfterInitialization(otherDataSource, "other");

    // Then
    assertThat(processed).isSameAs(otherDataSource);
  }

  private static HikariDataSource pool(String url, String socketTimeout) {
    HikariDataSource pool = new HikariDataSource();
    pool.setJdbcUrl(url);
    pool.addDataSourceProperty(DatabaseSocketTimeout.PROPERTY, socketTimeout);
    return pool;
  }
}
