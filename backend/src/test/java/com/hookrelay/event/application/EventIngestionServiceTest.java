package com.hookrelay.event.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;

import com.hookrelay.common.FanoutBodyCodec;
import com.hookrelay.common.PayloadTooLargeException;
import com.hookrelay.event.api.CreateEventRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure unit tests for the pre-insert lower bound of the frozen fan-out body in {@link
 * EventIngestionService} (CodeRabbit PR #32 follow-up): when the numbers alone exceed the body cap,
 * the request is refused before any statement; otherwise the INSERT runs and the exact check after
 * it stays the authority ({@code EventIngestionIntegrationTest} proves that part on PostgreSQL).
 */
@ExtendWith(MockitoExtension.class)
class EventIngestionServiceTest {

  private static final UUID PROJECT = UUID.randomUUID();

  /** The application mapper's number settings (spring.jackson in application.yml). */
  private final ObjectMapper mapper =
      JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

  @Mock private JdbcTemplate jdbcTemplate;

  private EventIngestionService service;

  @BeforeEach
  void setUp() {
    service = new EventIngestionService(jdbcTemplate, mapper, new SimpleMeterRegistry(), 262_144);
  }

  // ==================== PRE-INSERT BOUND TESTS ====================

  @Test
  void givenNumbersAloneBeyondBodyCap_whenAccept_thenRefusedBeforeAnyStatement() {
    // Given: 271 copies of 1e999, under 2 KB of input, at least 271,000 bytes in the body
    CreateEventRequest request = request(271);

    // When / Then: the same 413 the exact check gives, and PostgreSQL is never asked to render it
    assertThatThrownBy(() -> service.accept(PROJECT, request, null))
        .isInstanceOf(PayloadTooLargeException.class)
        .hasMessage(EventIngestionService.EXPANDED_BODY_DETAIL);
    verifyNoInteractions(jdbcTemplate);
  }

  @Test
  void givenNumbersJustUnderBodyCap_whenAccept_thenInsertAttemptedAndExactCheckDecides() {
    // Given: 270 copies of 1e999, a lower bound of 270,000 bytes, within the cap; the INSERT is
    // stopped here with a database failure, so reaching it is observable
    CreateEventRequest request = request(270);
    DataAccessResourceFailureException insertReached =
        new DataAccessResourceFailureException("insert reached");
    doThrow(insertReached)
        .when(jdbcTemplate)
        .query(anyString(), any(RowMapper.class), any(Object[].class));

    // When / Then: the pre-check did not refuse it
    assertThatThrownBy(() -> service.accept(PROJECT, request, null)).isSameAs(insertReached);
  }

  @Test
  void givenTinyNumbersRenderedBeyondOneMebibyte_whenAccept_thenRefusedBeforeAnyStatement() {
    // Given: 1,048 copies of 1e-999: 6 bytes each in the body, 1,001 characters each in
    // PostgreSQL's rendering, 1,049,048 in total
    CreateEventRequest request = request(1048, "1e-999");

    // When / Then: the 413 names the rendered expansion, and no statement runs
    assertThatThrownBy(() -> service.accept(PROJECT, request, null))
        .isInstanceOf(PayloadTooLargeException.class)
        .hasMessage(EventIngestionService.RENDERED_NUMBERS_DETAIL);
    verifyNoInteractions(jdbcTemplate);
  }

  @Test
  void givenTinyNumbersRenderedJustUnderOneMebibyte_whenAccept_thenInsertAttempted() {
    // Given: 1,047 copies of 1e-999 render to 1,048,047 characters, within the cap
    CreateEventRequest request = request(1047, "1e-999");
    DataAccessResourceFailureException insertReached =
        new DataAccessResourceFailureException("insert reached");
    doThrow(insertReached)
        .when(jdbcTemplate)
        .query(anyString(), any(RowMapper.class), any(Object[].class));

    // When / Then
    assertThatThrownBy(() -> service.accept(PROJECT, request, null)).isSameAs(insertReached);
  }

  @Test
  void givenRenderedNumberCap_whenComparedToBodyCap_thenNeverLower() {
    // Then: 1 MiB, and never below the frozen body's cap
    assertThat(EventIngestionService.MAX_RENDERED_NUMBER_BYTES)
        .isEqualTo(1_048_576L)
        .isGreaterThanOrEqualTo(FanoutBodyCodec.MAX_BODY_BYTES);
  }

  // ==================== LOWER BOUND TESTS ====================

  @ParameterizedTest(name = "{displayName} [{0}]")
  @ValueSource(
      strings = {
        "1e999",
        "-1e999",
        "1.5e3",
        "1.50",
        "-12.50",
        "0.0015",
        "1e-6",
        "1e-7",
        "1.0E-7",
        "1.23e-10",
        "-1e-9",
        "1e-1000",
        "1.5e-999",
        "0e5",
        "0.000",
        "-0.0",
        "0.00000000",
        "123.456e-2",
        "100.0",
        "7"
      })
  void givenLiteral_whenMinimumBodyBytes_thenEqualsTheLengthTheFrozenBodyWrites(String literal) {
    // Given: the value as the request tree holds it, and the text the frozen body writes for it:
    // PostgreSQL keeps scale max(0, scale) in plain notation; the mapper reads that back and writes
    // it again
    BigDecimal value = new BigDecimal(literal);
    String rendered = value.setScale(Math.max(0, value.scale())).toPlainString();
    String written = mapper.writeValueAsString(mapper.readTree(rendered));

    // When
    long bound = EventIngestionService.minimumBodyBytes(value);

    // Then: never above what is written (a lower bound), and here exactly that
    assertThat(bound).isEqualTo(written.length());
  }

  @ParameterizedTest(name = "{displayName} [{0}]")
  @ValueSource(
      strings = {
        "1e999",
        "1e-999",
        "-1e999",
        "-1e-9",
        "1.5e300",
        "0",
        "0e5",
        "0.000",
        "-0.0",
        "0.0015",
        "1.50",
        "-12.50",
        "123.456e-2",
        "1.0E-7",
        "7",
        "-42",
        "123456789012345678901234567890"
      })
  void givenLiteral_whenRenderedBytes_thenEqualsPlainNotationWithDisplayScale(String literal) {
    // Given: numeric's rendering, plain notation at display scale max(0, scale), zero unsigned
    BigDecimal value = new BigDecimal(literal);
    BigDecimal stored = value.setScale(Math.max(0, value.scale()));
    String rendered = (stored.signum() == 0 ? stored.abs() : stored).toPlainString();

    // When / Then
    assertThat(EventIngestionService.renderedBytes(value)).isEqualTo(rendered.length());
  }

  private CreateEventRequest request(int copies) {
    return request(copies, "1e999");
  }

  private CreateEventRequest request(int copies, String literal) {
    String numbers = String.join(",", Collections.nCopies(copies, literal));
    return new CreateEventRequest(
        "payment.succeeded", mapper.readTree("{\"n\":[" + numbers + "]}"));
  }
}
