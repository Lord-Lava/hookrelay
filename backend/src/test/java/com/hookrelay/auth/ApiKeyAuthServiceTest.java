package com.hookrelay.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

@ExtendWith(MockitoExtension.class)
class ApiKeyAuthServiceTest {

  @Mock private JdbcTemplate jdbcTemplate;
  @Mock private ResultSet keyRow;
  @InjectMocks private ApiKeyAuthService authService;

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
    String rawKey = "hr_live_testkey1_abcdefghijklmnopqrstuvwx";
    UUID keyId = UUID.randomUUID();
    UUID projectId = UUID.randomUUID();
    UUID organizationId = UUID.randomUUID();
    when(keyRow.next()).thenReturn(true);
    when(keyRow.getObject("id", UUID.class)).thenReturn(keyId);
    when(keyRow.getString("key_hash")).thenReturn(ApiKeyAuthService.sha256(rawKey));
    when(keyRow.getObject("organization_id", UUID.class)).thenReturn(organizationId);
    when(keyRow.getObject("project_id", UUID.class)).thenReturn(projectId);
    when(jdbcTemplate.query(
            anyString(), ArgumentMatchers.<ResultSetExtractor<Object>>any(), eq("testkey1")))
        .thenAnswer(invocation ->
            invocation.<ResultSetExtractor<Object>>getArgument(1).extractData(keyRow));
    when(jdbcTemplate.update(anyString(), eq(keyId), eq(projectId))).thenReturn(1);

    // When
    Optional<ProjectIdentity> identity = authService.authenticate(rawKey);

    // Then: the key's own id travels with the tenant, as the actor of audited operations
    assertThat(identity).contains(new ProjectIdentity(organizationId, projectId, keyId));
    verify(jdbcTemplate).update(anyString(), eq(keyId), eq(projectId));
  }
}
