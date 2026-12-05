package com.hookrelay.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.ResultSet;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

@ExtendWith(MockitoExtension.class)
class ApiKeyAuthServiceTest {

  private static final String RAW_KEY = "hr_live_testkey1_abcdefghijklmnopqrstuvwx";
  private static final int SAMPLING_SECONDS = 60;

  @Mock private JdbcTemplate jdbcTemplate;
  @Mock private ResultSet keyRow;
  private SimpleMeterRegistry registry;
  private ApiKeyAuthService authService;
  private final UUID keyId = UUID.randomUUID();
  private final UUID projectId = UUID.randomUUID();
  private final UUID organizationId = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    registry = new SimpleMeterRegistry();
    authService = new ApiKeyAuthService(jdbcTemplate, registry, SAMPLING_SECONDS);
  }

  // ==================== HASHING TESTS ====================

  @Test
  void sha256IsStableAndHexEncoded() {
    String hash = ApiKeyAuthService.sha256("hr_live_localdev_development_only_change_me");
    assertThat(hash).hasSize(64).matches("[0-9a-f]{64}");
    assertThat(hash)
        .isEqualTo(ApiKeyAuthService.sha256("hr_live_localdev_development_only_change_me"));
    assertThat(hash)
        .isNotEqualTo(ApiKeyAuthService.sha256("hr_live_localdev_different_secret_value"));
  }

  // ==================== IDENTITY TESTS ====================

  @Test
  void givenActiveApiKey_whenAuthenticate_thenIdentityCarriesKeyIdProjectAndOrganization()
      throws Exception {
    // Given: the key row the lookup returns for prefix "testkey1"
    stubActiveKeyRow();
    when(jdbcTemplate.update(anyString(), eq(keyId), eq(projectId), eq(SAMPLING_SECONDS)))
        .thenReturn(1);

    // When
    Optional<ProjectIdentity> identity = authService.authenticate(RAW_KEY);

    // Then: the key's own id travels with the tenant, as the actor of audited operations
    assertThat(identity)
        .contains(new ProjectIdentity(organizationId, projectId, new ApiKeyActor(keyId)));
    verify(jdbcTemplate).update(anyString(), eq(keyId), eq(projectId), eq(SAMPLING_SECONDS));
  }

  // ==================== SAMPLED LAST-USED WRITE TESTS ====================

  @Test
  void givenActiveApiKey_whenAuthenticate_thenSampledUpdateCarriesKeyProjectAndWindow()
      throws Exception {
    // Given
    stubActiveKeyRow();
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    when(jdbcTemplate.update(sql.capture(), eq(keyId), eq(projectId), eq(SAMPLING_SECONDS)))
        .thenReturn(1);

    // When
    authService.authenticate(RAW_KEY);

    // Then: the write is tenant-scoped and conditional on the sampling window
    assertThat(sql.getValue())
        .contains("WHERE id = ? AND project_id = ? AND revoked_at IS NULL")
        .contains("last_used_at IS NULL OR last_used_at < now() - (? * interval '1 second')");
  }

  @Test
  void givenWriteInsideSamplingWindowMatchesNoRow_whenAuthenticate_thenIdentityReturned()
      throws Exception {
    // Given: the row was written within the window, so the conditional UPDATE matches nothing
    stubActiveKeyRow();
    when(jdbcTemplate.update(anyString(), eq(keyId), eq(projectId), eq(SAMPLING_SECONDS)))
        .thenReturn(0);

    // When
    Optional<ProjectIdentity> identity = authService.authenticate(RAW_KEY);

    // Then: zero rows is the normal sampled outcome, not an authentication failure
    assertThat(identity)
        .contains(new ProjectIdentity(organizationId, projectId, new ApiKeyActor(keyId)));
    assertThat(failureCount()).isZero();
  }

  @Test
  void givenLastUsedWriteThrowsDataAccessException_whenAuthenticate_thenIdentityReturnedAndCounted()
      throws Exception {
    // Given
    stubActiveKeyRow();
    when(jdbcTemplate.update(anyString(), eq(keyId), eq(projectId), eq(SAMPLING_SECONDS)))
        .thenThrow(new DataIntegrityViolationException("Failing row contains (...)"));

    // When
    Optional<ProjectIdentity> identity = authService.authenticate(RAW_KEY);

    // Then
    assertThat(identity)
        .contains(new ProjectIdentity(organizationId, projectId, new ApiKeyActor(keyId)));
    assertThat(failureCount()).isEqualTo(1.0);
  }

  @Test
  void givenKeyLookupThrowsDataAccessException_whenAuthenticate_thenPropagatesWithoutWrite() {
    // Given: the database is unreachable for the lookup itself
    when(jdbcTemplate.query(
            anyString(), ArgumentMatchers.<ResultSetExtractor<Object>>any(), eq("testkey1")))
        .thenThrow(new CannotGetJdbcConnectionException("pool exhausted"));

    // When & Then: only the write is best-effort; the admission filter maps this to 503
    assertThatThrownBy(() -> authService.authenticate(RAW_KEY))
        .isInstanceOf(CannotGetJdbcConnectionException.class);
    verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    assertThat(failureCount()).isZero();
  }

  @Test
  void givenHashMismatch_whenAuthenticate_thenEmptyAndNoWrite() throws Exception {
    // Given: the stored hash belongs to another secret with the same prefix
    when(keyRow.next()).thenReturn(true);
    when(keyRow.getObject("id", UUID.class)).thenReturn(keyId);
    when(keyRow.getString("key_hash"))
        .thenReturn(ApiKeyAuthService.sha256("hr_live_testkey1_zzzzzzzzzzzzzzzzzzzzzzzz"));
    when(keyRow.getObject("organization_id", UUID.class)).thenReturn(organizationId);
    when(keyRow.getObject("project_id", UUID.class)).thenReturn(projectId);
    stubLookup();

    // When
    Optional<ProjectIdentity> identity = authService.authenticate(RAW_KEY);

    // Then
    assertThat(identity).isEmpty();
    verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
  }

  // ==================== CONFIGURATION TESTS ====================

  @ParameterizedTest
  @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, 3601, Integer.MAX_VALUE})
  void givenSamplingSecondsOutOfBounds_whenConstruct_thenRejected(int samplingSeconds) {
    // When & Then
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new ApiKeyAuthService(jdbcTemplate, registry, samplingSeconds))
        .withMessageContaining("hookrelay.auth.last-used-sampling-seconds")
        .withMessageContaining("between 1 and 3600");
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 60, 3600})
  void givenSamplingSecondsWithinBounds_whenConstruct_thenFailureCounterRegisteredAtZero(
      int samplingSeconds) {
    // Given
    SimpleMeterRegistry fresh = new SimpleMeterRegistry();

    // When
    new ApiKeyAuthService(jdbcTemplate, fresh, samplingSeconds);

    // Then: the counter exists before the first failure, so a rate alert has a baseline
    assertThat(fresh.get("hookrelay.auth.last_used_write_failures").counter().count()).isZero();
  }

  // ==================== HELPERS ====================

  private void stubActiveKeyRow() throws Exception {
    when(keyRow.next()).thenReturn(true);
    when(keyRow.getObject("id", UUID.class)).thenReturn(keyId);
    when(keyRow.getString("key_hash")).thenReturn(ApiKeyAuthService.sha256(RAW_KEY));
    when(keyRow.getObject("organization_id", UUID.class)).thenReturn(organizationId);
    when(keyRow.getObject("project_id", UUID.class)).thenReturn(projectId);
    stubLookup();
  }

  private void stubLookup() {
    when(jdbcTemplate.query(
            anyString(), ArgumentMatchers.<ResultSetExtractor<Object>>any(), eq("testkey1")))
        .thenAnswer(invocation ->
            invocation.<ResultSetExtractor<Object>>getArgument(1).extractData(keyRow));
  }

  private double failureCount() {
    return registry.get("hookrelay.auth.last_used_write_failures").counter().count();
  }
}
