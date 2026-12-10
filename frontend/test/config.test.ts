import assert from 'node:assert/strict';
import { inspect } from 'node:util';
import { describe, test } from 'node:test';

import { isConfigError, parseConfig } from '#server/config.ts';
import type { Environment, ReadSecretFile } from '#server/config.ts';

// The server-side configuration of docs/FRONTEND_PLAN.md section 8 (rows of step F.2).

const SECRET = 'dashboard-client-secret-value';
const SECRET_FILE = '/run/secrets/keycloak-dashboard-client-secret';

const PRODUCTION: Environment = {
  HOOKRELAY_DASHBOARD_ORIGIN: 'https://app.example.in',
  HOOKRELAY_BACKEND_INTERNAL_URL: 'http://backend:8080',
  HOOKRELAY_OIDC_ISSUER: 'https://auth.example.in/realms/hookrelay',
  HOOKRELAY_OIDC_INTERNAL_BASE_URL: 'http://keycloak-edge:8080',
  HOOKRELAY_OIDC_CLIENT_ID: 'hookrelay-dashboard',
  HOOKRELAY_KEYCLOAK_ACCOUNT_URL: 'https://auth.example.in/realms/hookrelay/account',
  HOOKRELAY_OIDC_CLIENT_SECRET_FILE: SECRET_FILE,
};

const readSecret: ReadSecretFile = (path) => {
  if (path !== SECRET_FILE) {
    throw Object.assign(new Error(`ENOENT: no such file or directory, open '${path}'`), { code: 'ENOENT' });
  }
  return Buffer.from(`${SECRET}\n`);
};

function invalidVariables(env: Environment, read: ReadSecretFile = readSecret): readonly string[] {
  try {
    parseConfig(env, read);
  } catch (error) {
    assert.ok(isConfigError(error));
    return error.variables;
  }
  return [];
}

// ==================== ACCEPTED CONFIGURATION TESTS ====================

describe('accepted', () => {
  test('givenProductionValues_whenConfigLoaded_thenDefaultsAppliedAndSecretHidden', () => {
    // Given / When
    const config = parseConfig(PRODUCTION, readSecret);

    // Then
    assert.equal(config.dashboardOrigin, 'https://app.example.in');
    assert.equal(config.oidcIssuer, 'https://auth.example.in/realms/hookrelay');
    assert.equal(config.oidcClientSecret.reveal(), SECRET);
    assert.equal(config.sessionIdleSeconds, 1_800);
    assert.equal(config.sessionAbsoluteSeconds, 43_200);
    assert.equal(config.sessionMaxEntries, 10_000);
    assert.equal(config.backendTimeoutMs, 5_000);
    for (const rendering of [JSON.stringify(config), inspect(config), String(config.oidcClientSecret)]) {
      assert.ok(!rendering.includes(SECRET), rendering);
    }
  });

  test('givenHttpLocalhostOrigin_whenConfigLoaded_thenAccepted', () => {
    // Given: the local stack of docs/AUTH_PLAN.md A.1
    const local = {
      ...PRODUCTION,
      HOOKRELAY_DASHBOARD_ORIGIN: 'http://localhost:3001',
      HOOKRELAY_BACKEND_INTERNAL_URL: 'http://localhost:8080',
      HOOKRELAY_OIDC_ISSUER: 'http://localhost:8180/realms/hookrelay',
      HOOKRELAY_OIDC_INTERNAL_BASE_URL: 'http://localhost:8180',
      HOOKRELAY_KEYCLOAK_ACCOUNT_URL: 'http://localhost:8180/realms/hookrelay/account',
    };

    // When
    const config = parseConfig(local, readSecret);

    // Then
    assert.equal(config.dashboardOrigin, 'http://localhost:3001');
    assert.equal(config.oidcIssuer, 'http://localhost:8180/realms/hookrelay');
    assert.equal(config.keycloakAccountUrl, 'http://localhost:8180/realms/hookrelay/account');
  });

  test('givenAccountConsoleBelowIssuer_whenConfigLoaded_thenItIsTheFixedAccountLink', () => {
    // Given / When: docs/FRONTEND_PLAN.md section 8, F.7
    const config = parseConfig(PRODUCTION, readSecret);

    // Then
    assert.equal(config.keycloakAccountUrl, 'https://auth.example.in/realms/hookrelay/account');
  });

  test('givenInvalidIssuer_whenConfigLoaded_thenOnlyTheIssuerNamedForAnAccountUrlThatFollowsTheRules', () => {
    // Given: the account URL cannot be compared with an issuer that is itself refused
    const env = { ...PRODUCTION, HOOKRELAY_OIDC_ISSUER: 'https://auth.example.in/realms/master' };

    // When / Then
    assert.deepEqual(invalidVariables(env), ['HOOKRELAY_OIDC_ISSUER']);
  });

  test('givenSessionMaxEntriesAtHeapBound_whenConfigLoaded_thenAccepted', () => {
    // Given: the largest store that fits the image's 384 MiB heap with headroom (config.ts)
    const env = { ...PRODUCTION, HOOKRELAY_SESSION_MAX_ENTRIES: '25000' };

    // When
    const config = parseConfig(env, readSecret);

    // Then
    assert.equal(config.sessionMaxEntries, 25_000);
  });
});

// ==================== REFUSED CONFIGURATION TESTS ====================

describe('refused', () => {
  test('givenIssuerWithEmptyHost_whenConfigLoaded_thenRefused', () => {
    // Given: the URL parser would read this as host "realms" and path "/hookrelay"
    const env = { ...PRODUCTION, HOOKRELAY_OIDC_ISSUER: 'https:///realms/hookrelay' };

    // When / Then
    assert.deepEqual(invalidVariables(env), ['HOOKRELAY_OIDC_ISSUER']);
  });

  test('givenHttpOriginNotLocalhost_whenConfigLoaded_thenRefused', () => {
    // Given
    const env = { ...PRODUCTION, HOOKRELAY_DASHBOARD_ORIGIN: 'http://app.example.in' };

    // When / Then
    assert.deepEqual(invalidVariables(env), ['HOOKRELAY_DASHBOARD_ORIGIN']);
  });

  test('givenMissingSecretFile_whenConfigLoaded_thenRefusedWithVariableNameOnly', () => {
    // Given
    const env = { ...PRODUCTION, HOOKRELAY_OIDC_CLIENT_SECRET_FILE: '/run/secrets/absent-secret-file' };

    // When
    let message = '';
    try {
      parseConfig(env, readSecret);
    } catch (error) {
      assert.ok(isConfigError(error));
      assert.deepEqual(error.variables, ['HOOKRELAY_OIDC_CLIENT_SECRET_FILE']);
      message = `${error.message} ${inspect(error)}`;
    }

    // Then: the name only; never the path, the file system's message or a value
    assert.match(message, /HOOKRELAY_OIDC_CLIENT_SECRET_FILE/);
    assert.doesNotMatch(message, /absent-secret-file|ENOENT/);
  });

  const values: ReadonlyArray<readonly [variable: string, value: string]> = [
    ['HOOKRELAY_DASHBOARD_ORIGIN', 'https://app.example.in/'],
    ['HOOKRELAY_DASHBOARD_ORIGIN', 'https://app.example.in/dashboard'],
    ['HOOKRELAY_DASHBOARD_ORIGIN', 'https://APP.example.in'],
    ['HOOKRELAY_DASHBOARD_ORIGIN', 'https://app.example.in:443'],
    ['HOOKRELAY_DASHBOARD_ORIGIN', 'https://localhost:3001'],
    ['HOOKRELAY_DASHBOARD_ORIGIN', 'http://localhost'],
    ['HOOKRELAY_DASHBOARD_ORIGIN', 'https://user@app.example.in'],
    ['HOOKRELAY_OIDC_ISSUER', 'https://auth.example.in/realms/hookrelay/'],
    ['HOOKRELAY_OIDC_ISSUER', 'https://auth.example.in/realms/master'],
    ['HOOKRELAY_OIDC_ISSUER', 'http://auth.example.in/realms/hookrelay'],
    ['HOOKRELAY_OIDC_ISSUER', 'https://auth.example.in/realms/hookrelay?x=1'],
    ['HOOKRELAY_BACKEND_INTERNAL_URL', 'http://backend.example.in:8080'],
    ['HOOKRELAY_BACKEND_INTERNAL_URL', 'http://backend:8080/v1'],
    ['HOOKRELAY_BACKEND_INTERNAL_URL', 'ftp://backend'],
    ['HOOKRELAY_OIDC_INTERNAL_BASE_URL', 'http://auth.example.in'],
    ['HOOKRELAY_OIDC_CLIENT_ID', ''],
    ['HOOKRELAY_OIDC_CLIENT_ID', 'hookrelay dashboard'],
    ['HOOKRELAY_SESSION_IDLE_SECONDS', '299'],
    ['HOOKRELAY_SESSION_IDLE_SECONDS', '7201'],
    ['HOOKRELAY_SESSION_ABSOLUTE_SECONDS', '86401'],
    ['HOOKRELAY_SESSION_MAX_ENTRIES', '99'],
    ['HOOKRELAY_SESSION_MAX_ENTRIES', '25001'],
    ['HOOKRELAY_BACKEND_TIMEOUT_MS', '30001'],
    ['HOOKRELAY_BACKEND_TIMEOUT_MS', '5e3'],
    // The account console (F.7): below the issuer, in serialized form, no query, fragment or credentials.
    ['HOOKRELAY_KEYCLOAK_ACCOUNT_URL', ''],
    ['HOOKRELAY_KEYCLOAK_ACCOUNT_URL', 'https://auth.example.in/realms/hookrelay'],
    ['HOOKRELAY_KEYCLOAK_ACCOUNT_URL', 'https://auth.example.in/realms/hookrelay/'],
    ['HOOKRELAY_KEYCLOAK_ACCOUNT_URL', 'https://auth.example.in/realms/master/account'],
    // the issuer as a mere prefix of another realm's path (F.7 tests review T6)
    ['HOOKRELAY_KEYCLOAK_ACCOUNT_URL', 'https://auth.example.in/realms/hookrelay-evil/account'],
    ['HOOKRELAY_KEYCLOAK_ACCOUNT_URL', 'https://evil.example.in/realms/hookrelay/account'],
    ['HOOKRELAY_KEYCLOAK_ACCOUNT_URL', 'http://auth.example.in/realms/hookrelay/account'],
    ['HOOKRELAY_KEYCLOAK_ACCOUNT_URL', 'https://auth.example.in/realms/hookrelay/../master/account'],
    ['HOOKRELAY_KEYCLOAK_ACCOUNT_URL', 'https://auth.example.in/realms/hookrelay/account?redirect=https://evil.example.in'],
    ['HOOKRELAY_KEYCLOAK_ACCOUNT_URL', 'https://auth.example.in/realms/hookrelay/account#x'],
    ['HOOKRELAY_KEYCLOAK_ACCOUNT_URL', 'https://user@auth.example.in/realms/hookrelay/account'],
    ['HOOKRELAY_KEYCLOAK_ACCOUNT_URL', 'https://auth.example.in.evil.example/realms/hookrelay/account'],
    ['HOOKRELAY_KEYCLOAK_ACCOUNT_URL', 'javascript:alert(1)'],
  ];
  for (const [variable, value] of values) {
    test(`givenInvalidValue_whenConfigLoaded_thenRefusedByName (${variable}=${value})`, () => {
      // Given
      const env = { ...PRODUCTION, [variable]: value };

      // When / Then
      assert.deepEqual(invalidVariables(env), [variable]);
    });
  }

  const secrets: ReadonlyArray<readonly [label: string, content: Buffer]> = [
    ['empty', Buffer.from('')],
    ['only a newline', Buffer.from('\n')],
    ['over 256 bytes', Buffer.from('s'.repeat(257))],
    ['inner whitespace', Buffer.from('two words')],
    ['non-ASCII', Buffer.from('sécret')],
  ];
  for (const [label, content] of secrets) {
    test(`givenInvalidSecretFile_whenConfigLoaded_thenRefusedByName (${label})`, () => {
      // Given / When / Then
      assert.deepEqual(invalidVariables(PRODUCTION, () => content), ['HOOKRELAY_OIDC_CLIENT_SECRET_FILE']);
    });
  }

  test('givenEmptyEnvironment_whenConfigLoaded_thenEveryRequiredVariableNamed', () => {
    // Given / When
    const names = invalidVariables({});

    // Then
    assert.deepEqual(names, [
      'HOOKRELAY_DASHBOARD_ORIGIN',
      'HOOKRELAY_BACKEND_INTERNAL_URL',
      'HOOKRELAY_OIDC_ISSUER',
      'HOOKRELAY_OIDC_INTERNAL_BASE_URL',
      'HOOKRELAY_OIDC_CLIENT_ID',
      'HOOKRELAY_KEYCLOAK_ACCOUNT_URL',
      'HOOKRELAY_OIDC_CLIENT_SECRET_FILE',
    ]);
  });
});
