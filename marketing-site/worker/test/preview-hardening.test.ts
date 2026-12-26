// MW.5 hardening of the waitlist Worker for the workers.dev preview and for safe rollbacks (the
// maintainer's binding requirements of 2026-12-16 and decision row 370): the preview accepts only
// example.com addresses and no mail provider; Turnstile's test credentials never reach production; a
// Worker version refuses a schema contracted past it, so a rollback never runs against tables it does
// not know; and a failed restore reconciliation keeps the Worker closed until a reconciliation succeeds.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { turnstileVerifier, isTurnstileTestCredential, TURNSTILE_TEST_SECRETS, TURNSTILE_TEST_SITEKEYS } from '../src/challenge.ts';
import { checkVars, ConfigError, DAY, loadConfig, productionCredentialProblems, type Env } from '../src/config.ts';
import { applyAfterRestore, exportForRestore, parseExport } from '../src/restore.ts';
import { CODE_SCHEMA_LEVEL, MIN_SCHEMA_VERSION } from '../src/schema-gate.ts';
import { stubVerifier } from '../src/challenge.ts';
import { bodyOf, Harness } from './harness.ts';
import { DAILY_CRON } from '../src/scheduled.ts';

const PREVIEW_ORIGIN = 'https://marketing-preview.example.workers.dev';

/** A harness configured as the preview: Turnstile (stubbed verifier), prev- key versions, the preview origin. */
function previewHarness(env: Record<string, unknown> = {}): Harness {
  const h = new Harness({ verifier: stubVerifier(), env: {
    ENVIRONMENT: 'preview', SITE_ORIGIN: PREVIEW_ORIGIN, CHALLENGE_VERIFIER: 'turnstile', TURNSTILE_SECRET: 'placeholder-not-a-secret',
    EMAIL_HASH_KEY_ID: 'prev-1', EMAIL_ENC_KEY_ID: 'prev-1', MANAGE_LINK_KEY_ID: 'prev-1', CAPTURE_KEY_ID: 'prev-1', ...env,
  } });
  for (const name of ['EMAIL_HASH_KEYS', 'EMAIL_ENC_KEYS', 'MANAGE_LINK_KEYS', 'CAPTURE_KEYS']) {
    const ring = JSON.parse(String(h.env[name])) as Record<string, string>;
    h.env[name] = JSON.stringify({ 'prev-1': ring['dev-1'] });
  }
  return h;
}

const submitOnPreview = (h: Harness, email: string) =>
  h.post('/api/v1/waitlist', h.submission(email), { Origin: PREVIEW_ORIGIN, 'Idempotency-Key': crypto.randomUUID() });

async function configCode(env: Env): Promise<string | null> {
  try {
    await loadConfig(env);
    return null;
  } catch (error) {
    return error instanceof ConfigError ? error.code : 'other';
  }
}

function varsCode(env: Record<string, unknown>): string | null {
  try {
    checkVars(env as unknown as Env);
    return null;
  } catch (error) {
    return error instanceof ConfigError ? error.code : 'other';
  }
}

const health = async (h: Harness) => {
  const response = await h.fetch(h.request('/api/v1/health', { method: 'GET' }));
  return { status: response.status, body: await bodyOf(response) };
};

// ==================== REQUIREMENT 5: ONLY example.com AND NO MAIL PROVIDER ON THE PREVIEW ====================

describe('the preview accepts example.com addresses only (decision row 370)', () => {
  test('givenPreviewOrigin_whenAddressOutsideExampleCom_thenRejectedAndNothingStored', async () => {
    const h = previewHarness();
    for (const email of ['tester@demo.example', 'tester@demo.test', 'tester@demo.invalid', 'tester@sub.example.com', 'tester@example.com.evil.test',
      'tester@example.net', ['tester', 'notexample-sentinel.com'].join('@'), ['person', 'mail.domain-sentinel.dev'].join('@')]) {
      const response = await submitOnPreview(h, email);
      assert.equal(response.status, 400, email);
      assert.equal((await bodyOf(response)).code, 'invalid-email', email);
    }
    assert.equal(h.db.count('waitlist_entry'), 0);
  });

  test('givenPreviewOrigin_whenExampleComAddressInAnyCase_thenAccepted', async () => {
    const h = previewHarness();
    assert.equal((await submitOnPreview(h, 'tester@example.com')).status, 202);
    assert.equal((await submitOnPreview(h, 'Other.Tester@EXAMPLE.COM')).status, 202);
    assert.equal(h.db.count('waitlist_entry'), 2);
  });
});

describe('no mail provider outside production (requirement 5)', () => {
  test('givenMailBindingOnThePreview_whenConfigLoaded_thenRefused', async () => {
    const h = previewHarness();
    const binding = { send: async () => undefined };
    assert.equal(await configCode({ ...h.env, MAIL: binding } as Env), 'mail_binding_outside_production');
    assert.equal(await configCode({ ...h.env, SEB: binding } as Env), 'mail_binding_outside_production');
    assert.equal(await configCode(h.env), null);
  });

  test('givenRpcStubAssetsBinding_whenConfigLoaded_thenAcceptedAsTheWorkersOwnBinding', async () => {
    // workerd's Fetcher is an RPC stub: every property, `send` included, reads as a function (found by
    // the workerd integration suite). The Worker's own bindings are not mail bindings.
    const h = previewHarness();
    const stub = new Proxy({}, { get: () => () => undefined });
    assert.equal(await configCode({ ...h.env, ASSETS: stub } as unknown as Env), null);
    assert.equal(await configCode({ ...h.env, OTHER: stub } as unknown as Env), 'mail_binding_outside_production');
  });

  test('givenProviderCredentialOrTransportOnThePreview_whenVarsChecked_thenRefused', () => {
    const base = { ENVIRONMENT: 'preview', SITE_ORIGIN: PREVIEW_ORIGIN, MAIL_TRANSPORT: 'capture', CHALLENGE_VERIFIER: 'turnstile' };
    for (const name of ['RESEND_API_KEY', 'SES_ACCESS_KEY_ID', 'AWS_SECRET_ACCESS_KEY', 'PROVIDER_EVENTS_KEY', 'MAIL_PROVIDER_TOKEN', 'SENDGRID_API_KEY', 'POSTMARK_TOKEN', 'MAILGUN_KEY']) {
      assert.equal(varsCode({ ...base, [name]: 'placeholder-not-a-secret' }), 'mail_provider_outside_production', name);
    }
    for (const transport of ['cloudflare', 'ses', 'resend']) assert.notEqual(varsCode({ ...base, MAIL_TRANSPORT: transport }), null, transport);
    assert.equal(varsCode(base), null);
  });
});

// ==================== REQUIREMENT 3: NO TEST CREDENTIAL OR PREVIEW KEY ON PRODUCTION ====================

describe("Turnstile's test credentials and preview keys never reach production (requirement 3)", () => {
  test('givenCloudflareDocumentedTestKeys_whenClassified_thenEveryOneIsATestCredential', () => {
    // Cloudflare's documented dummy keys (developers.cloudflare.com/turnstile/troubleshooting/testing/, read 2026-12-16).
    assert.deepEqual([...TURNSTILE_TEST_SITEKEYS].sort(), ['1x00000000000000000000AA', '1x00000000000000000000BB', '2x00000000000000000000AB', '2x00000000000000000000BB', '3x00000000000000000000FF']);
    assert.deepEqual([...TURNSTILE_TEST_SECRETS].sort(), ['1x0000000000000000000000000000000AA', '2x0000000000000000000000000000000AA', '3x0000000000000000000000000000000AA']);
    for (const value of [...TURNSTILE_TEST_SITEKEYS, ...TURNSTILE_TEST_SECRETS, ' 1x0000000000000000000000000000000AA\n']) assert.equal(isTurnstileTestCredential(value), true, value);
    assert.equal(isTurnstileTestCredential('0x4AAAAAAAAAAAAAAAAAAAAA'), false);
  });

  test('givenTurnstileTestSecretOrPreviewKeyVersion_whenProductionCredentialsChecked_thenEachRefused', () => {
    const clean = { TURNSTILE_SECRET: 'placeholder-real-secret', EMAIL_HASH_KEY_ID: 'prod-1', EMAIL_ENC_KEY_ID: 'prod-1', MANAGE_LINK_KEY_ID: 'prod-1' };
    assert.deepEqual(productionCredentialProblems(clean), []);
    assert.deepEqual(productionCredentialProblems({ ...clean, TURNSTILE_SECRET: '1x0000000000000000000000000000000AA' }), ['turnstile_test_secret_on_production']);
    assert.deepEqual(productionCredentialProblems({ ...clean, TURNSTILE_SITEKEY: '1x00000000000000000000AA' }), ['turnstile_test_sitekey_on_production']);
    assert.deepEqual(productionCredentialProblems({ ...clean, EMAIL_ENC_KEY_ID: 'prev-1' }), ['email_enc_key_id_not_production']);
    assert.deepEqual(productionCredentialProblems({ ...clean, EMAIL_HASH_KEYS: JSON.stringify({ 'prod-1': 'x', 'prev-1': 'y' }) }), ['email_hash_keys_holds_non_production_version']);
    assert.deepEqual(productionCredentialProblems({ ...clean, MANAGE_LINK_KEY_ID: 'dev-1' }), ['manage_link_key_id_not_production']);
    // The preview-only capture ring, even with a prod- version, is refused on production (plan 11.10).
    assert.deepEqual(productionCredentialProblems({ ...clean, CAPTURE_KEYS: JSON.stringify({ 'prod-1': 'x' }) }), ['capture_keys_on_production']);
    assert.deepEqual(productionCredentialProblems({ ...clean, CAPTURE_KEY_ID: 'prod-1' }), ['capture_key_id_on_production']);
  });

  test('givenTestSecretAnswerNamingExampleCom_whenVerifiedOutsideProduction_thenOkButRefusedOnProduction', async () => {
    // Cloudflare: "A successful validation with a test secret key always returns example.com as the hostname".
    const fetcher = (async () => new Response(JSON.stringify({ success: true, hostname: 'example.com', 'error-codes': [] }))) as typeof fetch;
    const input = { token: 'XXXX.DUMMY.TOKEN.XXXX', remoteIp: '203.0.113.9', idempotencyKey: '00000000-0000-8000-8000-000000000000' };
    assert.equal(await turnstileVerifier('placeholder-not-a-secret', 'marketing-preview.example.workers.dev', fetcher, false).verify(input), 'ok');
    assert.equal(await turnstileVerifier('placeholder-not-a-secret', 'site.example', fetcher, true).verify(input), 'failed');
  });
});

// ==================== REQUIREMENT 1: A ROLLED-BACK VERSION AND THE APPLIED SCHEMA ====================

describe('schema compatibility, expand and contract (requirement 1, MW-D25)', () => {
  test('givenMigrationsFromEmpty_whenApplied_thenSchemaAtThisCodesLevelAndHealthOk', async () => {
    const h = new Harness();
    assert.deepEqual(JSON.parse(JSON.stringify(h.db.rows('schema_version'))), [{ id: 1, version: CODE_SCHEMA_LEVEL, min_code_level: 1 }]);
    assert.ok(MIN_SCHEMA_VERSION <= CODE_SCHEMA_LEVEL);
    assert.deepEqual(await health(h), { status: 200, body: { status: 'ok', schemaCurrent: true, maintenance: false } });
  });

  test('givenLaterExpandMigration_whenThisCodeServes_thenStillCurrentSoARollbackToItIsSafe', async () => {
    const h = new Harness();
    // A later expand migration raises the version and keeps min_code_level: older code still runs.
    h.db.sqlite.exec(`UPDATE schema_version SET version = ${CODE_SCHEMA_LEVEL + 3}`);
    assert.equal((await health(h)).status, 200);
    assert.equal((await h.submit('expand@mail.example')).status, 202);
  });

  test('givenContractMigrationPastThisCode_whenHealthCheckedOrSubmitting_thenSchemaNotCurrentAndNothingStored', async () => {
    const h = new Harness();
    // A contract migration states the lowest code level that still runs against it.
    h.db.sqlite.exec(`UPDATE schema_version SET version = ${CODE_SCHEMA_LEVEL + 2}, min_code_level = ${CODE_SCHEMA_LEVEL + 1}`);
    assert.deepEqual(await health(h), { status: 503, body: { status: 'unavailable', schemaCurrent: false, maintenance: false } });
    assert.equal((await h.submit('contract@mail.example')).status, 503);
    assert.equal(h.db.count('waitlist_entry'), 0);
    await h.cron();
    assert.match(h.logs.at(-1)!, /"outcome":"skipped"/);
  });

  test('givenSchemaOfTheFirstMigrationOnly_whenHealthChecked_thenSchemaNotCurrent', async () => {
    const h = new Harness({ migrate: false });
    h.db.sqlite.exec('CREATE TABLE schema_version (id INTEGER PRIMARY KEY CHECK (id = 1), version INTEGER NOT NULL CHECK (version > 0)) STRICT; INSERT INTO schema_version VALUES (1, 1)');
    assert.equal((await health(h)).body.schemaCurrent, false);
  });
});

// ==================== REQUIREMENT 7: A FAILED RECONCILIATION KEEPS THE WORKER CLOSED ====================

describe('restore reconciliation failure (requirement 7, PRIV-9)', () => {
  test('givenReconciliationFailsMidway_whenWorkerServesAndCronRuns_thenMaintenanceStaysOnUntilASuccessfulApply', async () => {
    // Given: an entry, an export, and an apply that fails after it has started
    const h = new Harness();
    await h.submit('lock@mail.example');
    const config = await loadConfig(h.env);
    const exported = parseExport(JSON.parse(JSON.stringify(await exportForRestore(h.db, h.clock.now))));
    h.db.failStatement = /^DELETE FROM waitlist_entry WHERE/;

    // When
    await assert.rejects(applyAfterRestore(h.db, config, exported, h.clock.now - DAY, h.clock.now));
    h.db.failStatement = null;

    // Then: the Worker reports maintenance and refuses every mutating route although MAINTENANCE_MODE is off
    assert.deepEqual(await health(h), { status: 503, body: { status: 'unavailable', schemaCurrent: true, maintenance: true } });
    const refused = await h.submit('after-failure@mail.example');
    assert.equal(refused.status, 503);
    assert.equal(h.db.count('waitlist_entry'), 1);
    await h.cron(DAILY_CRON);
    assert.match(h.logs.at(-1)!, /"outcome":"skipped"/);

    // And: a successful apply with the same export re-opens it
    await applyAfterRestore(h.db, config, exported, h.clock.now - DAY, h.clock.now);
    assert.deepEqual(await health(h), { status: 200, body: { status: 'ok', schemaCurrent: true, maintenance: false } });
    assert.equal(h.db.count('restore_lock'), 0);
  });

  test('givenSuccessfulReconciliation_whenFinished_thenNoLockLeftBehind', async () => {
    const h = new Harness();
    await h.submit('unlocked@mail.example');
    const exported = parseExport(JSON.parse(JSON.stringify(await exportForRestore(h.db, h.clock.now))));
    await applyAfterRestore(h.db, await loadConfig(h.env), exported, h.clock.now - DAY, h.clock.now);
    assert.equal(h.db.count('restore_lock'), 0);
  });

  test('givenPreviewPurge_whenALockIsHeld_thenTheLockSurvivesThePurge', async () => {
    const h = previewHarness();
    h.db.sqlite.exec(`INSERT INTO restore_lock (id, started_at) VALUES (1, ${h.clock.now})`);
    await h.cron(DAILY_CRON);
    assert.equal(h.db.count('restore_lock'), 1);
  });
});
