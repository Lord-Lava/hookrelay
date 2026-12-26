// The configuration check (MW-Q15 retention as configurable vars; MW-D23 and MW-D24 environments and
// key prefixes; ADR-042 decision 10's ledger period; MW.4 criterion 5).
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { describe, test } from 'node:test';
import { checkVars, ConfigError, DAY, HOUR, loadConfig, placeholderLegalInUse, type Env } from '../src/config.ts';
import { randomBytes, toBase64Url } from '../src/crypto.ts';
import { Harness } from './harness.ts';

const local = JSON.parse(readFileSync(path.resolve(import.meta.dirname, '..', 'wrangler.local.json'), 'utf8')) as { vars: Record<string, string>; workers_dev: boolean; preview_urls: boolean };

function code(run: () => unknown): string | null {
  try {
    run();
    return null;
  } catch (error) {
    return error instanceof ConfigError ? error.code : 'other';
  }
}

async function asyncCode(env: Env): Promise<string | null> {
  try {
    await loadConfig(env);
    return null;
  } catch (error) {
    return error instanceof ConfigError ? error.code : 'other';
  }
}

describe('retention vars (MW-Q15, decided 2026-12-16)', () => {
  test('givenRetentionVars_whenChecked_thenEqualDecidedValues', () => {
    const vars = checkVars(local.vars as unknown as Env);
    assert.deepEqual(vars.retention, {
      pendingMs: 7 * DAY, confirmedMonths: 12, unsubscribedMs: 30 * DAY, outboxMetadataMs: 30 * DAY,
      idempotencyMs: 24 * HOUR, subjectCounterMs: 24 * HOUR, sendCounterMs: 32 * DAY,
      ledgerWithdrawalMs: 8 * DAY, suppressedMonths: 12, funnelMonths: 24, timeTravelMs: 7 * DAY, capturedMailMs: DAY,
    });
    // The code's defaults are the decided values too, so a missing var cannot weaken the policy.
    const defaults = checkVars({ ENVIRONMENT: 'local', SITE_ORIGIN: 'http://127.0.0.1:8787', MAIL_TRANSPORT: 'capture', CHALLENGE_VERIFIER: 'stub' } as unknown as Env);
    assert.deepEqual(defaults.retention, vars.retention);
    assert.deepEqual(defaults.budgets, vars.budgets);
  });

  test('givenLedgerPeriodShorterThanTimeTravelWindow_whenConfigChecked_thenRejected', () => {
    const base = { ...local.vars };
    assert.equal(code(() => checkVars({ ...base, RETENTION_LEDGER_WITHDRAWAL_DAYS: '7' } as unknown as Env)), 'ledger_period_shorter_than_time_travel_window');
    assert.equal(code(() => checkVars({ ...base, TIME_TRAVEL_WINDOW_DAYS: '30', RETENTION_LEDGER_WITHDRAWAL_DAYS: '30' } as unknown as Env)), 'ledger_period_shorter_than_time_travel_window');
    assert.equal(code(() => checkVars({ ...base, TIME_TRAVEL_WINDOW_DAYS: '30', RETENTION_LEDGER_WITHDRAWAL_DAYS: '31' } as unknown as Env)), null);
  });

  test('givenRetentionOverItsCeiling_whenConfigChecked_thenRejected', () => {
    const base = { ...local.vars };
    assert.equal(code(() => checkVars({ ...base, RETENTION_IDEMPOTENCY_HOURS: '49' } as unknown as Env)), 'idempotency_retention_over_48_hours');
    assert.equal(code(() => checkVars({ ...base, RETENTION_SUBJECT_COUNTER_HOURS: '25' } as unknown as Env)), 'subject_counter_retention_over_24_hours');
    assert.equal(code(() => checkVars({ ...base, RETENTION_SEND_COUNTER_DAYS: '31' } as unknown as Env)), 'send_counter_retention_under_32_days');
    for (const value of ['0', '-1', '1.5', 'x']) assert.match(String(code(() => checkVars({ ...base, RETENTION_PENDING_DAYS: value } as unknown as Env))), /^invalid_/);
  });

  test('givenLocalWranglerConfig_whenChecked_thenWorkersDevAndPreviewUrlsDisabled', () => {
    assert.equal(local.workers_dev, false);
    assert.equal(local.preview_urls, false);
  });
});

describe('environments, origins and key rings', () => {
  test('givenProductionOriginOrEnvironment_whenStubOrCaptureConfigured_thenRefused', async () => {
    const { siteOrigin } = await import('../../src/config/site.ts');
    assert.equal(code(() => checkVars({ ...local.vars, ENVIRONMENT: 'production', SITE_ORIGIN: 'https://other.example' } as unknown as Env)), 'production_origin_mismatch');
    assert.equal(code(() => checkVars({ ...local.vars, ENVIRONMENT: 'preview', SITE_ORIGIN: siteOrigin } as unknown as Env)), 'production_origin_outside_production');
    assert.equal(code(() => checkVars({ ...local.vars, ENVIRONMENT: 'staging' } as unknown as Env)), 'invalid_environment');
    assert.equal(code(() => checkVars({ ...local.vars, CHALLENGE_VERIFIER: 'none' } as unknown as Env)), 'unknown_challenge_verifier');
    assert.equal(code(() => checkVars({ ...local.vars, ENVIRONMENT: 'production', SITE_ORIGIN: siteOrigin, CHALLENGE_VERIFIER: 'stub' } as unknown as Env)), 'challenge_stub_outside_local');
    // The preview runs Turnstile with Cloudflare's test keys, never the stub (ADR-042 exception A, SEC-2).
    assert.equal(code(() => checkVars({ ...local.vars, ENVIRONMENT: 'preview', SITE_ORIGIN: 'https://marketing-preview.example.workers.dev', CHALLENGE_VERIFIER: 'stub' } as unknown as Env)), 'challenge_stub_outside_local');
  });

  test('givenPlaceholderNoticeOrTemplate_whenChecked_thenReportedForTheProductionRefusal', () => {
    // MW-Q27: the committed texts are placeholders, so production would refuse them.
    assert.equal(placeholderLegalInUse(), true);
  });

  test('givenNonLoopbackHttpOrPathOrigin_whenChecked_thenRefused', () => {
    for (const origin of ['http://site.example', 'https://site.example/path', 'https://site.example/', 'not a url']) {
      assert.equal(code(() => checkVars({ ...local.vars, ENVIRONMENT: 'preview', SITE_ORIGIN: origin } as unknown as Env)), 'invalid_site_origin', origin);
    }
  });

  test('givenKeyVersionOfAnotherEnvironment_whenLoaded_thenRefused', async () => {
    const h = new Harness();
    const ring = JSON.parse(String(h.env.MANAGE_LINK_KEYS)) as Record<string, string>;
    assert.equal(await asyncCode({ ...h.env, MANAGE_LINK_KEYS: JSON.stringify({ 'prod-1': ring['dev-1'] }) }), 'manage_link_keys_version_prefix');
    assert.equal(await asyncCode({ ...h.env, EMAIL_HASH_KEY_ID: 'prev-1' }), 'email_hash_keys_version_prefix');
    assert.equal(await asyncCode({ ...h.env, EMAIL_ENC_KEY_ID: 'dev-2' }), 'missing_email_enc_keys_current');
    assert.equal(await asyncCode({ ...h.env, CAPTURE_KEYS: JSON.stringify({ 'dev-1': toBase64Url(randomBytes(16)) }) }), 'invalid_capture_keys');
    assert.equal(await asyncCode({ ...h.env, RATE_BUCKET_KEY: 'short' }), 'invalid_rate_bucket_key');
    assert.equal(await asyncCode({ ...h.env, EMAIL_HASH_KEYS: undefined }), 'missing_email_hash_keys');
    assert.equal(await asyncCode({ ...h.env, CHALLENGE_VERIFIER: 'turnstile' }), 'missing_turnstile_secret');
    assert.equal(await asyncCode({ ...h.env, MAINTENANCE_MODE: 'yes' }), 'invalid_maintenance_mode');
    assert.equal(await asyncCode(h.env), null);
  });

  test('givenInvalidConfiguration_whenApiCalled_thenServiceUnavailableWithCodeLoggedNotValue', async () => {
    const h = new Harness({ env: { RATE_BUCKET_KEY: 'short' } });
    const response = await h.submit('config@mail.example');
    assert.equal(response.status, 503);
    assert.match(h.logs.at(-1)!, /"code":"config:invalid_rate_bucket_key"/);
    assert.ok(!h.logs.at(-1)!.includes('short'));
  });
});
