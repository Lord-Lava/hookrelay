package com.hookrelay.delivery.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.hookrelay.testsupport.time.Poll;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

/**
 * Unit tests of {@link InvariantSampler}'s reporting: sampling stops at the first violation, so the
 * observed maxima are incomplete from then on, and reading them must name that violation instead of
 * letting a scenario fail on a smaller count without a reason. The database is a mock: these tests
 * cover the sampler's bookkeeping, not its SQL.
 */
class InvariantSamplerTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final String OWNER = "engine-a";

  // ==================== A VIOLATION STOPS SAMPLING ====================

  @Test
  void givenSamplerQueryFails_whenMaximaReadOrClosed_thenEachFailsNamingTheViolation() {
    // Given: every sampling query fails, as a pool timeout on a loaded runner would
    JdbcTemplate jdbc = jdbcWithInvariantsPresent();
    when(jdbc.queryForList(anyString(), eq(String.class)))
        .thenThrow(new DataAccessResourceFailureException("connection is not available"));
    InvariantSampler sampler = InvariantSampler.start(jdbc, Map.of(OWNER, 4));
    Poll.until(
        BOUND,
        "the sampler recorded its violation",
        () -> !sampler.summary().endsWith("violation=null"));

    // When & Then
    assertThatThrownBy(() -> sampler.maxInFlight(OWNER))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("sampler query failed")
        .hasMessageContaining("connection is not available");
    assertThatThrownBy(sampler::maxWorkerSaturatedRows)
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("sampler query failed");
    assertThatThrownBy(sampler::close)
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("Execution invariant violated: sampler query failed");
  }

  @Test
  void givenInvariantViolated_whenMaximaReadOrClosed_thenEachFailsNamingTheInvariant() {
    // Given: INV-1 reports an endpoint with two IN_PROGRESS deliveries
    JdbcTemplate jdbc = jdbcWithInvariantsPresent();
    when(jdbc.queryForList(contains("GROUP BY project_id, endpoint_id"), eq(String.class)))
        .thenReturn(List.of("p/e has 2"));
    InvariantSampler sampler = InvariantSampler.start(jdbc, Map.of(OWNER, 4));
    Poll.until(
        BOUND,
        "the sampler recorded its violation",
        () -> !sampler.summary().endsWith("violation=null"));

    // When & Then
    assertThatThrownBy(() -> sampler.maxInFlight(OWNER))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("INV-1 endpoint with several IN_PROGRESS deliveries: p/e has 2");
    assertThatThrownBy(sampler::close).isInstanceOf(AssertionError.class);
  }

  @Test
  void givenOwnerAbovePool_whenMaxInFlightRead_thenFailsNamingInv2() throws SQLException {
    // Given: five IN_PROGRESS rows for an owner whose pool is four
    JdbcTemplate jdbc = jdbcWithInvariantsPresent();
    inFlight(jdbc, 5);
    InvariantSampler sampler = InvariantSampler.start(jdbc, Map.of(OWNER, 4));
    Poll.until(
        BOUND,
        "the sampler recorded its violation",
        () -> !sampler.summary().endsWith("violation=null"));

    // When & Then
    assertThatThrownBy(() -> sampler.maxInFlight(OWNER))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("INV-2 " + OWNER + " has 5 IN_PROGRESS rows, pool 4");
    assertThatThrownBy(sampler::close).isInstanceOf(AssertionError.class);
  }

  // ==================== NO VIOLATION ====================

  @Test
  void givenNoViolation_whenMaximaRead_thenObservedValuesReturnedAndCloseSucceeds()
      throws SQLException {
    // Given: three IN_PROGRESS rows within a pool of four, two saturated rows, no other finding
    JdbcTemplate jdbc = jdbcWithInvariantsPresent();
    inFlight(jdbc, 3);
    when(jdbc.queryForList(anyString(), eq(String.class))).thenReturn(List.of());
    when(jdbc.queryForObject(contains("WORKER_SATURATED"), eq(Integer.class))).thenReturn(2);
    InvariantSampler sampler = InvariantSampler.start(jdbc, Map.of(OWNER, 4));
    Poll.until(BOUND, "the sampler took a sample", () -> sampler.samples() > 0);

    // When
    int observed = sampler.maxInFlight(OWNER);
    int saturated = sampler.maxWorkerSaturatedRows();
    sampler.close();

    // Then
    assertThat(observed).isEqualTo(3);
    assertThat(saturated).isEqualTo(2);
  }

  /** Lets the INV-2 query report {@code count} IN_PROGRESS rows for {@link #OWNER}. */
  private static void inFlight(JdbcTemplate jdbc, int count) throws SQLException {
    ResultSet row = mock(ResultSet.class);
    when(row.getString("lease_owner")).thenReturn(OWNER);
    when(row.getInt("in_flight")).thenReturn(count);
    doAnswer(
            invocation -> {
              invocation.<RowCallbackHandler>getArgument(1).processRow(row);
              return null;
            })
        .when(jdbc)
        .query(contains("lease_owner"), any(RowCallbackHandler.class));
  }

  private static JdbcTemplate jdbcWithInvariantsPresent() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForObject(contains("pg_constraint"), eq(Integer.class))).thenReturn(4);
    return jdbc;
  }
}
