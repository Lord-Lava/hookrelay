package com.hookrelay.auth;

import java.util.UUID;
import java.util.regex.Matcher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Seeds the {@code local} profile's development organization, project and API key with SQL on every
 * start (the key from {@code HOOKRELAY_DEV_API_KEY}, of the form {@link ApiKeyFormat}; only its
 * SHA-256 is stored). A start re-activates the key: it clears {@code revoked_at} and, since step
 * A.5 of {@code docs/AUTH_PLAN.md}, {@code revoked_by_user_id}, which {@code ck_api_keys_revoker}
 * allows only on a revoked key. It never does so while the key's organization is deactivated (step
 * A.7): the machine API reads only {@code revoked_at}, so re-activating the key would let it in
 * again while the console answers 404 for the organization. Never active outside local development.
 */
@Slf4j
@Component
@Profile("local")
public class LocalDevDataInitializer implements ApplicationRunner {
  private static final UUID ORGANIZATION_ID =
      UUID.fromString("11111111-1111-4111-8111-111111111111");
  private static final UUID PROJECT_ID = UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final UUID API_KEY_ID = UUID.fromString("33333333-3333-4333-8333-333333333333");

  private final JdbcTemplate jdbcTemplate;
  private final String rawApiKey;

  public LocalDevDataInitializer(
      JdbcTemplate jdbcTemplate, @Value("${hookrelay.local.dev-api-key}") String rawApiKey) {
    this.jdbcTemplate = jdbcTemplate;
    this.rawApiKey = rawApiKey;
  }

  @Override
  public void run(ApplicationArguments args) {
    Matcher matcher = ApiKeyFormat.KEY_PATTERN.matcher(rawApiKey);
    if (!matcher.matches()) {
      throw new IllegalStateException(
          "HOOKRELAY_DEV_API_KEY must match hr_live_<4-16 alphanumeric prefix>_<16-200 alphanumeric, underscore or hyphen secret>");
    }

    jdbcTemplate.update(
        """
        INSERT INTO organizations (id, name)
        VALUES (?, 'HookRelay Local Development')
        ON CONFLICT (id) DO NOTHING
        """,
        ORGANIZATION_ID);

    jdbcTemplate.update(
        """
        INSERT INTO projects (id, organization_id, name, environment)
        VALUES (?, ?, 'Local Sandbox', 'development')
        ON CONFLICT (id) DO NOTHING
        """,
        PROJECT_ID,
        ORGANIZATION_ID);

    int seeded =
        jdbcTemplate.update(
            """
            INSERT INTO api_keys (id, project_id, name, key_prefix, key_hash)
            SELECT ?, ?, 'Local development key', ?, ?
            WHERE EXISTS (SELECT 1 FROM organizations WHERE id = ? AND deactivated_at IS NULL)
            ON CONFLICT (key_prefix) DO UPDATE
            SET key_hash = EXCLUDED.key_hash, revoked_at = NULL, revoked_by_user_id = NULL
            WHERE NOT EXISTS (
                SELECT 1 FROM projects p JOIN organizations o ON o.id = p.organization_id
                WHERE p.id = api_keys.project_id AND o.deactivated_at IS NOT NULL)
            """,
            API_KEY_ID,
            PROJECT_ID,
            matcher.group(1),
            ApiKeyAuthService.sha256(rawApiKey),
            ORGANIZATION_ID);
    if (seeded == 0) {
      log.warn(
          "LOCAL PROFILE ACTIVE. The development key's organization is deactivated; the key stays"
              + " revoked.");
      return;
    }

    log.warn(
        "LOCAL PROFILE ACTIVE. Development API key prefix '{}' is registered; the secret is intentionally not logged.",
        matcher.group(1));
  }
}
