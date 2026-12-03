package com.hookrelay.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Pure unit tests of {@link RequestIdFilter#requestId}: the values a client cannot send through a
 * conforming HTTP client (control characters) are replaced like any other unacceptable value.
 * {@code RequestIdFilterIntegrationTest} covers the header contract over real HTTP.
 */
class RequestIdFilterTest {

  // ==================== VALIDATION TESTS ====================

  @ParameterizedTest
  @ValueSource(strings = {"test-req-001", "A.b_c:d-9"})
  void givenAcceptableValue_whenRequestIdResolved_thenKept(String header) {
    // Given / When
    String requestId = RequestIdFilter.requestId(header);

    // Then
    assertThat(requestId).isEqualTo(header);
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"line\nbreak", "carriage\rreturn", "tab\tinside", "trailing\n", "é"})
  void givenUnacceptableValue_whenRequestIdResolved_thenRandomUuid(String header) {
    // Given / When
    String requestId = RequestIdFilter.requestId(header);

    // Then
    assertThat(requestId).isNotEqualTo(header);
    assertThat(UUID.fromString(requestId).version()).isEqualTo(4);
  }
}
