package com.hookrelay.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.json.ProblemDetailJacksonMixin;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure unit tests for {@link ProblemResponseWriter}. The mapper is a real {@link JsonMapper} with
 * Spring's {@code ProblemDetail} mixin, which is what Spring Boot's auto-configured mapper
 * registers; mocking it would leave the serialized shape untested.
 */
@ExtendWith(MockitoExtension.class)
class ProblemResponseWriterTest {

  private JsonMapper mapper;
  private ProblemResponseWriter writer;

  @BeforeEach
  void setUp() {
    mapper =
        JsonMapper.builder().addMixIn(ProblemDetail.class, ProblemDetailJacksonMixin.class).build();
    writer = new ProblemResponseWriter(mapper);
  }

  // ==================== WRITE TESTS ====================

  @Test
  void givenDetailAndHeaders_whenWritten_thenProblemJsonFlattenedWithTimestampAndHeaders()
      throws Exception {
    // Given
    MockHttpServletResponse response = new MockHttpServletResponse();
    Map<String, String> headers =
        Map.of("WWW-Authenticate", "ApiKey realm=\"hookrelay\"", "Cache-Control", "no-store");
    Instant before = Instant.now();

    // When
    writer.write(
        response, HttpStatus.UNAUTHORIZED, "A valid X-Api-Key header is required.", headers);

    // Then
    Instant after = Instant.now();
    assertThat(response.getStatus()).isEqualTo(401);
    assertThat(response.getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    assertThat(response.getHeader("WWW-Authenticate")).isEqualTo("ApiKey realm=\"hookrelay\"");
    assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    JsonNode body = mapper.readTree(response.getContentAsByteArray());
    assertThat(body.propertyNames())
        .containsExactlyInAnyOrder("type", "title", "status", "detail", "timestamp");
    assertThat(body.get("type").asString()).isEqualTo("about:blank");
    assertThat(body.get("title").asString()).isEqualTo("Unauthorized");
    assertThat(body.get("status").asInt()).isEqualTo(401);
    assertThat(body.get("detail").asString()).isEqualTo("A valid X-Api-Key header is required.");
    assertThat(Instant.parse(body.get("timestamp").asString())).isBetween(before, after);
  }

  @ParameterizedTest
  @EnumSource(
      value = HttpStatus.class,
      names = {"BAD_REQUEST", "UNAUTHORIZED", "CONTENT_TOO_LARGE", "TOO_MANY_REQUESTS"})
  void givenAdmissionStatus_whenWrittenWithoutHeaders_thenTitleIsReasonPhrase(HttpStatus status)
      throws Exception {
    // Given
    MockHttpServletResponse response = new MockHttpServletResponse();

    // When
    writer.write(response, status, "Synthetic detail", Map.of());

    // Then
    assertThat(response.getStatus()).isEqualTo(status.value());
    assertThat(response.getHeaderNames()).containsExactly("Content-Type");
    JsonNode body = mapper.readTree(response.getContentAsByteArray());
    assertThat(body.get("title").asString()).isEqualTo(status.getReasonPhrase());
    assertThat(body.get("status").asInt()).isEqualTo(status.value());
    assertThat(body.get("detail").asString()).isEqualTo("Synthetic detail");
  }

  // ==================== SERVICE UNAVAILABLE TESTS ====================

  @Test
  void givenRetryAfter_whenServiceUnavailableWritten_then503ProblemWithRetryAfterAndNoStore()
      throws Exception {
    // Given
    MockHttpServletResponse response = new MockHttpServletResponse();

    // When
    writer.writeServiceUnavailable(response, 2);

    // Then
    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    assertThat(response.getHeader("Retry-After")).isEqualTo("2");
    assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    JsonNode body = mapper.readTree(response.getContentAsByteArray());
    assertThat(body.propertyNames())
        .containsExactlyInAnyOrder("type", "title", "status", "detail", "timestamp");
    assertThat(body.get("title").asString()).isEqualTo("Service Unavailable");
    assertThat(body.get("status").asInt()).isEqualTo(503);
    assertThat(body.get("detail").asString()).isEqualTo("Database is temporarily unavailable");
  }
}
