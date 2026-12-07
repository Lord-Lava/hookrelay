package com.hookrelay.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * The {@code local} profile's seed ({@link LocalDevDataInitializer}) against the latest schema on
 * real PostgreSQL: it still seeds by SQL and still re-activates the development key on every start
 * ({@code docs/AUTH_PLAN.md} step A.5, D: "unchanged behaviour"), also after a revocation through
 * the console, whose {@code revoked_by_user_id} {@code ck_api_keys_revoker} (V31) allows only on a
 * revoked key; but never while its organization is deactivated (PR #48 review, comment 16).
 */
class LocalDevDataInitializerIntegrationTest {

  private static final String RAW_KEY = "hr_live_localdev1_" + "s".repeat(32);
  private static final UUID API_KEY_ID = UUID.fromString("33333333-3333-4333-8333-333333333333");

  private JdbcTemplate jdbc;

  @BeforeEach
  void migrate() {
    IsolatedDatabase database = SharedContainers.newDatabase("localseed");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).load().migrate();
    jdbc = new JdbcTemplate(source);
  }

  // ==================== SEED TESTS ====================

  @Test
  void givenKeyRevokedThroughConsole_whenLocalSeedRunsAgain_thenKeyActiveAndRevokerCleared() {
    // Given: the seeded development key, then revoked by a console user
    LocalDevDataInitializer seed = new LocalDevDataInitializer(jdbc, RAW_KEY);
    seed.run(new DefaultApplicationArguments());
    UUID user = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO users (id, subject, email, email_normalized, email_verified)"
            + " VALUES (?, ?, 'dev@example.com', 'dev@example.com', true)",
        user,
        user.toString());
    jdbc.update(
        "UPDATE api_keys SET revoked_at = now(), revoked_by_user_id = ? WHERE id = ?",
        user,
        API_KEY_ID);

    // When: the local profile starts again
    seed.run(new DefaultApplicationArguments());

    // Then: the key is active again with its hash and prefix, and names no revoker
    Map<String, Object> key =
        jdbc.queryForMap(
            "SELECT key_prefix, key_hash, revoked_at, revoked_by_user_id FROM api_keys WHERE id = ?",
            API_KEY_ID);
    assertThat(key)
        .containsEntry("key_prefix", "localdev1")
        .containsEntry("key_hash", ApiKeyAuthService.sha256(RAW_KEY))
        .containsEntry("revoked_at", null)
        .containsEntry("revoked_by_user_id", null);
  }

  @Test
  void givenDevelopmentOrganizationDeactivated_whenLocalSeedRunsAgain_thenKeyStaysRevoked() {
    // Given: the seeded organization deactivated, which revoked its key (step A.7, H.3)
    LocalDevDataInitializer seed = new LocalDevDataInitializer(jdbc, RAW_KEY);
    seed.run(new DefaultApplicationArguments());
    jdbc.update(
        "UPDATE organizations SET deactivated_at = now() WHERE id = ?",
        UUID.fromString("11111111-1111-4111-8111-111111111111"));
    jdbc.update("UPDATE api_keys SET revoked_at = now() WHERE id = ?", API_KEY_ID);

    // When: the local profile starts again
    seed.run(new DefaultApplicationArguments());

    // Then: the machine API, which never reads deactivated_at, keeps refusing the key
    assertThat(
            jdbc.queryForObject(
                "SELECT revoked_at IS NOT NULL FROM api_keys WHERE id = ?",
                Boolean.class,
                API_KEY_ID))
        .isTrue();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM api_keys", Integer.class)).isOne();
  }

  @Test
  void givenKeyNotOfTheApiKeyFormat_whenLocalSeedRuns_thenRefusedAndNothingSeeded() {
    // Given: a key whose prefix holds an underscore, which ApiKeyFormat refuses
    LocalDevDataInitializer seed = new LocalDevDataInitializer(jdbc, "hr_live_local_dev_short");

    // When / Then
    assertThatThrownBy(() -> seed.run(new DefaultApplicationArguments()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageStartingWith("HOOKRELAY_DEV_API_KEY must match");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM api_keys", Integer.class)).isZero();
  }
}
