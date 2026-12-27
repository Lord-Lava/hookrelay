// The configuration check (MW-Q15 retention as configurable vars; MW-D23 and MW-D24 environments and
// key prefixes; ADR-042 decision 10's ledger period; MW.4 criterion 5).
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { describe, test } from 'node:test';
import {
  buildConfig, checkVars, ConfigError, DAY, HOUR, loadConfig, placeholderLegalInUse, productionMailProblems, SEND_CEILING, type Env, type ReleaseFacts,
} from '../src/config.ts';
import { listedCountryRules, parseCountryRules } from '../../src/config/waitlist-countries.ts';
import { listedWaitlistEnd, parseWaitlistEnd } from '../../src/config/waitlist-end.ts';
import { RESEND_API } from '../src/resend-credentials.ts';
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
      pendingMs: 7 * DAY, confirmedMonths: 12, unsubscribedMs: DAY, outboxMetadataMs: 30 * DAY,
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
    assert.equal(code(() => checkVars({ ...base, RETENTION_UNSUBSCRIBED_DAYS: '2' } as unknown as Env)), 'unsubscribed_retention_over_1_day');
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

// ==================== REAL MAIL: PRODUCTION ONLY, AND CLOSED UNTIL EVERYTHING IS THERE (MW.6) ====================

const secretOf = (length = 24) => `whsec_${Buffer.from(randomBytes(length)).toString('base64')}`;
const apiKey = () => `re_R${toBase64Url(randomBytes(24)).replace(/[^A-Za-z0-9]/g, 'a')}`;
const MAIL_SECRETS = () => ({
  RESEND_API_KEY: apiKey(), PROVIDER_EVENTS_KEY: secretOf(), MAIL_SENDER_NAME: 'Jane Rivera',
  MAIL_POSTAL_ADDRESS: '12 Harbour Lane, Flat 3, 560001 Springfield, Freedonia', MAIL_REPLY_TO: 'privacy@final-domain.dev',
});
const FINAL: ReleaseFacts = { productionOrigin: 'https://final-domain.dev', placeholderLegal: false };

/** A complete production configuration, as the maintainer sets it on the day everything is ready. */
function production(change: Record<string, unknown> = {}): Env {
  const h = new Harness();
  const env: Record<string, unknown> = {
    ...h.env, ...MAIL_SECRETS(), ENVIRONMENT: 'production', SITE_ORIGIN: FINAL.productionOrigin, MAIL_TRANSPORT: 'resend', CHALLENGE_VERIFIER: 'turnstile', TURNSTILE_SECRET: 'placeholder-for-the-real-secret',
    BUDGET_PREFIX_MAIL_DAY: '5',
  };
  for (const name of ['EMAIL_HASH_KEY', 'EMAIL_ENC_KEY', 'MANAGE_LINK_KEY']) {
    env[`${name}S`] = JSON.stringify({ 'prod-1': (JSON.parse(String(env[`${name}S`])) as Record<string, string>)['dev-1'] });
    env[`${name}_ID`] = 'prod-1';
  }
  delete env.CAPTURE_KEYS;
  delete env.CAPTURE_KEY_ID;
  delete env.END_TEST_HEADER;
  Object.assign(env, change);
  for (const [name, value] of Object.entries(change)) if (value === undefined) delete env[name];
  return env as Env;
}

async function productionCode(change: Record<string, unknown>, facts: ReleaseFacts = FINAL): Promise<string | null> {
  try {
    await buildConfig(production(change), facts);
    return null;
  } catch (error) {
    return error instanceof ConfigError ? error.code : 'other';
  }
}

describe('real mail on production', () => {
  test('givenEveryValueAndTheFinalTexts_whenLoaded_thenTheProvidersFixedAddressAndTheSender', async () => {
    const config = await buildConfig(production(), FINAL);
    assert.equal(config.mailTransport, 'resend');
    assert.equal(config.resend!.baseUrl, RESEND_API);
    assert.equal(config.captureKeys, null);
    assert.deepEqual(config.senderIdentity, { name: 'Jane Rivera', postalAddress: '12 Harbour Lane, Flat 3, 560001 Springfield, Freedonia', replyTo: 'privacy@final-domain.dev' });
    assert.ok(config.providerEventsKey !== null);
  });

  test('givenOnlyTheKeyRings_whenProductionLoaded_thenEnoughForTheToolsAndNeverForTheWorker', async () => {
    const none = { ...Object.fromEntries(Object.keys(MAIL_SECRETS()).map((name) => [name, undefined])), TURNSTILE_SECRET: undefined };
    const tools = await buildConfig(production(none), FINAL, 'tools');
    assert.deepEqual([tools.environment, tools.resend, tools.providerEventsKey, tools.turnstileSecret], ['production', null, null, null]);
    assert.equal(await productionCode(none), 'missing_resend_api_key');
    // Everything else still holds for the tools.
    const code = (change: Record<string, unknown>, facts = FINAL) => buildConfig(production({ ...none, ...change }), facts, 'tools').then(() => null, (error: unknown) => (error instanceof ConfigError ? error.code : 'other'));
    assert.equal(await code({}, { ...FINAL, placeholderLegal: true }), 'placeholder_legal_on_production');
    assert.equal(await code({ CAPTURE_KEYS: '{}' }), 'capture_keys_on_production');
    assert.equal(await code({ EMAIL_ENC_KEYS: undefined }), 'missing_email_enc_keys');
  });

  test('givenTheRepositoryAsItIs_whenProductionLoadedWithEverySecret_thenStillClosedByTheDomainAndTheTexts', async () => {
    const { siteOrigin } = await import('../../src/config/site.ts');
    assert.equal(await asyncCode(production({ SITE_ORIGIN: siteOrigin })), 'placeholder_origin_on_production');
    assert.equal(await productionCode({}, { ...FINAL, placeholderLegal: true }), 'placeholder_legal_on_production');
  });

  const closed: [string, Record<string, unknown>, string][] = [
    ['no API key', { RESEND_API_KEY: undefined }, 'missing_resend_api_key'],
    ['an empty API key', { RESEND_API_KEY: '' }, 'missing_resend_api_key'],
    ['a test API key', { RESEND_API_KEY: `re_test_${'a'.repeat(24)}` }, 'resend_api_key_is_a_test_value'],
    ['the documentation sample key', { RESEND_API_KEY: 're_xxxxxxxxx' }, 'resend_api_key_is_a_test_value'],
    ['something that is no API key', { RESEND_API_KEY: 'sk-0123456789abcdef0123' }, 'invalid_resend_api_key'],
    ['no event key', { PROVIDER_EVENTS_KEY: undefined }, 'missing_provider_events_key'],
    ['a documented event key', { PROVIDER_EVENTS_KEY: ['whsec_', 'MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw'].join('') }, 'provider_events_key_is_a_test_value'],
    ['a short event key', { PROVIDER_EVENTS_KEY: secretOf(8) }, 'invalid_provider_events_key'],
    ['no sender name', { MAIL_SENDER_NAME: undefined }, 'missing_mail_sender_name'],
    ['a placeholder sender name', { MAIL_SENDER_NAME: 'TODO' }, 'mail_sender_name_is_a_test_value'],
    ['no postal address', { MAIL_POSTAL_ADDRESS: undefined }, 'missing_mail_postal_address'],
    ['a placeholder postal address', { MAIL_POSTAL_ADDRESS: 'Example Street 1, 12345 Town' }, 'mail_postal_address_is_a_test_value'],
    ['a postal address that is too short', { MAIL_POSTAL_ADDRESS: 'India' }, 'invalid_mail_postal_address'],
    ['markup in the postal address', { MAIL_POSTAL_ADDRESS: '12 Harbour Lane, <b>Springfield</b>' }, 'invalid_mail_postal_address'],
    ['no reply address', { MAIL_REPLY_TO: undefined }, 'missing_mail_reply_to'],
    ['a reserved reply address', { MAIL_REPLY_TO: 'privacy@example.com' }, 'mail_reply_to_is_a_test_value'],
    ['a reply address that is none', { MAIL_REPLY_TO: 'privacy' }, 'invalid_mail_reply_to'],
    ['another provider address', { RESEND_BASE_URL: 'https://mail.other.dev' }, 'mail_provider_url_on_production'],
    ['the capture transport', { MAIL_TRANSPORT: 'capture' }, 'capture_transport_on_production'],
    ['a mail binding', { MAIL: { send: async () => undefined } }, 'mail_binding_on_production'],
    ['a daily budget over the ceiling', { BUDGET_SEND_24_HOURS: String(SEND_CEILING.hours24 + 1) }, 'send_budget_over_ceiling'],
    ['one network that could use up the day', { BUDGET_PREFIX_MAIL_DAY: '6' }, 'network_mail_budget_too_large'],
    ['no budget for one network', { BUDGET_PREFIX_MAIL_DAY: undefined }, 'network_mail_budget_too_large'],
    ['a hidden change of the reading direction in the name', { MAIL_SENDER_NAME: 'Jane \u202eRivera' }, 'invalid_mail_sender_name'],
    ['a monthly budget over the ceiling', { BUDGET_SEND_31_DAYS: String(SEND_CEILING.days31 + 1) }, 'send_budget_over_ceiling'],
  ];
  for (const [name, change, expected] of closed) {
    test(`givenProductionWithoutARequiredValue_whenLoaded_thenRefused (${name})`, async () => {
      assert.equal(await productionCode(change), expected);
    });
  }

  test('givenNameWithJoinersOfItsScript_whenLoaded_thenAccepted', async () => {
    assert.equal(await productionCode({ MAIL_SENDER_NAME: '\u0936\u0930\u094d\u200d\u092e\u093e' }), null);
  });

  test('givenBudgets_whenAddedToTheBackendsShare_thenWithinTheProvidersFreePlanAlsoAfterAnOutage', () => {
    const { budgets } = checkVars(local.vars as unknown as Env);
    assert.deepEqual([budgets.send24h, budgets.send31d], [20, 500]);
    // The product's backends may use at most 60 a day and 1,500 in 31 days of the same account.
    // Twice the daily budget can leave in the day after an outage of the provider (src/outbox.ts).
    assert.ok(60 + 2 * SEND_CEILING.hours24 <= 100 && 1500 + SEND_CEILING.days31 <= 2500);
  });

  test('givenAProblem_whenReported_thenItsCodeHoldsNoValue', () => {
    const problems = productionMailProblems({ RESEND_API_KEY: 'sentinel-value', PROVIDER_EVENTS_KEY: 'sentinel-value', MAIL_SENDER_NAME: '<sentinel>', MAIL_POSTAL_ADDRESS: '<sentinel>', MAIL_REPLY_TO: 'sentinel' });
    assert.equal(problems.length, 5);
    assert.ok(problems.every((problem) => /^[a-z_]+$/.test(problem) && !problem.includes('sentinel')));
  });
});

// ==================== THE END OF THE WAITLIST (MW.8) ====================

describe('the end dates', () => {
  const dates = (signUpsEnd: unknown, deletedBy: unknown) => ({ signUpsEnd, deletedBy });

  test('givenCommittedDates_whenProductionLoaded_thenTheyApplyByTheClock', async () => {
    const config = await buildConfig(production(), FINAL);
    assert.deepEqual(config.end, parseWaitlistEnd(listedWaitlistEnd));
    assert.notEqual(config.end, null);
    assert.equal(config.testEndHeader, false);
  });

  test('givenNoDates_whenLoaded_thenRefusedOnProductionOnly', async () => {
    const waitlistEnd = dates(null, null);
    assert.equal(await productionCode({}, { ...FINAL, waitlistEnd }), 'missing_waitlist_end');
    assert.equal(checkVars(local.vars as unknown as Env, { ...FINAL, waitlistEnd }).end, null);
  });

  test('givenBrokenDates_whenLoaded_thenTheWorkerRefusesToServe', async () => {
    for (const waitlistEnd of [null, {}, dates('2027-04-06', null), dates('2027-04-06T00:00:00', '2027-04-27T00:00:00')]) {
      assert.equal(await productionCode({}, { ...FINAL, waitlistEnd }), 'invalid_waitlist_end', JSON.stringify(waitlistEnd));
    }
  });

  test('givenTestTimeOnProduction_whenLoaded_thenRefusedWhateverItsValue', async () => {
    for (const value of ['on', 'off', '']) assert.equal(await productionCode({ END_TEST_HEADER: value }), 'end_test_header_on_production', value);
    assert.equal(code(() => checkVars({ ...local.vars, END_TEST_HEADER: 'yes' } as unknown as Env)), 'invalid_end_test_header');
    assert.equal(checkVars(local.vars as unknown as Env).testEndHeader, true);
  });
});

// ==================== THE COUNTRY LIST AND THE TEST COUNTRY (MW.8) ====================

describe('the countries of new sign-ups', () => {
  test('givenCommittedList_whenChecked_thenInTheConfigurationOfEveryEnvironment', async () => {
    const listed = parseCountryRules(listedCountryRules);
    assert.deepEqual(checkVars(local.vars as unknown as Env).countries, listed);
    assert.deepEqual((await buildConfig(production(), FINAL)).countries, listed);
  });

  test('givenAnotherList_whenChecked_thenNothingElseHasToChange', () => {
    const facts = { ...FINAL, countryRules: { countries: ['LK', 'NP'], unknownCountry: 'accept' } };
    assert.deepEqual(checkVars(local.vars as unknown as Env, facts).countries, facts.countryRules);
  });

  test('givenBrokenOrEmptyList_whenLoaded_thenTheWorkerRefusesToServe', async () => {
    for (const countryRules of [{ countries: [], unknownCountry: 'refuse' }, { countries: ['UK'], unknownCountry: 'refuse' }, { countries: ['IN'] }, null, []]) {
      assert.equal(await productionCode({}, { ...FINAL, countryRules }), 'invalid_waitlist_countries', JSON.stringify(countryRules));
    }
  });

  test('givenTestCountryHeaderOnProduction_whenLoaded_thenRefusedWhateverItsValue', async () => {
    for (const value of ['on', 'off', '', 'false']) assert.equal(await productionCode({ COUNTRY_TEST_HEADER: value }), 'country_test_header_on_production', value);
    assert.equal((await buildConfig(production(), FINAL)).testCountryHeader, false);
  });

  test('givenTestCountryHeaderElsewhere_whenChecked_thenOnOrAbsentOnly', () => {
    const preview = { ...local.vars, ENVIRONMENT: 'preview', SITE_ORIGIN: 'https://marketing-preview.example.workers.dev', CHALLENGE_VERIFIER: 'turnstile' };
    for (const vars of [local.vars, preview]) {
      const without: Record<string, string> = { ...vars };
      delete without.COUNTRY_TEST_HEADER;
      assert.equal(checkVars(without as unknown as Env).testCountryHeader, false);
      assert.equal(checkVars({ ...without, COUNTRY_TEST_HEADER: 'on' } as unknown as Env).testCountryHeader, true);
      assert.equal(code(() => checkVars({ ...without, COUNTRY_TEST_HEADER: 'yes' } as unknown as Env)), 'invalid_country_test_header');
    }
  });
});

describe('the provider outside production', () => {
  const localProvider = { ...local.vars, MAIL_TRANSPORT: 'resend', RESEND_API_KEY: `re_test_${'a'.repeat(24)}`, RESEND_BASE_URL: 'http://127.0.0.1:8790' };

  test('givenLocalWorker_whenTheFakeProviderIsOnLoopback_thenAcceptedAndNothingElse', () => {
    assert.equal(code(() => checkVars(localProvider as unknown as Env)), null);
    for (const url of ['https://api.resend.com', 'http://localhost:8790', 'http://127.0.0.1.other.dev:80', 'http://127.0.0.1:8790/x', '']) {
      assert.equal(code(() => checkVars({ ...localProvider, RESEND_BASE_URL: url } as unknown as Env)), 'mail_provider_not_on_loopback', url);
    }
    assert.equal(code(() => checkVars({ ...localProvider, RESEND_API_KEY: apiKey() } as unknown as Env)), 'real_mail_provider_key_outside_production');
    assert.equal(code(() => checkVars({ ...localProvider, MAIL_SENDER_NAME: 'Jane Rivera' } as unknown as Env)), 'mail_provider_outside_production');
  });

  test('givenPreview_whenAnyProviderSettingIsPresent_thenRefused', () => {
    const preview = { ...local.vars, ENVIRONMENT: 'preview', SITE_ORIGIN: 'https://marketing-preview.example.workers.dev', CHALLENGE_VERIFIER: 'turnstile' };
    assert.equal(code(() => checkVars(preview as unknown as Env)), null);
    assert.equal(code(() => checkVars({ ...preview, MAIL_TRANSPORT: 'resend' } as unknown as Env)), 'mail_provider_outside_production');
    for (const name of ['RESEND_API_KEY', 'RESEND_BASE_URL', 'PROVIDER_EVENTS_KEY', 'MAIL_SENDER_NAME', 'MAIL_POSTAL_ADDRESS', 'MAIL_REPLY_TO']) {
      for (const transport of ['capture', 'resend']) {
        assert.equal(code(() => checkVars({ ...preview, MAIL_TRANSPORT: transport, [name]: 'http://127.0.0.1:8790' } as unknown as Env)), 'mail_provider_outside_production', name);
      }
    }
  });
});
