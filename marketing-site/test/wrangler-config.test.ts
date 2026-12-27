// The deployed wrangler.json, generated from the reviewed template worker/wrangler.template.json by
// scripts/wrangler-config.ts (MW.5; MW-D23 to MW-D25, SEC-18, SEC-19; requirements 3 and 5 of
// 2026-12-16): a key allowlist, the preview on workers.dev with its own database, production with
// workers_dev and preview_urls off, the MW.4 bindings and crons, and no test credential, preview key,
// mail binding or secret in a configuration that must not have one.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { existsSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { describe, test } from 'node:test';
import { configProblems, loadTemplate, renderConfig, type WranglerConfig } from '../scripts/wrangler-config.ts';
import { checkVars, type Env } from '../worker/src/config.ts';
import { DAILY_CRON } from '../worker/src/scheduled.ts';

const SITE = path.resolve(import.meta.dirname, '..');
const PREVIEW_ORIGIN = 'https://marketing-preview.acct-label.workers.dev';
const PREVIEW_ID = '0f1e2d3c-4b5a-4968-8776-655443322110';
const PRODUCTION_ID = '11111111-2222-4333-8444-555555555555';

function preview(): WranglerConfig {
  const { config, problems } = renderConfig(loadTemplate(), { environment: 'preview', siteOrigin: PREVIEW_ORIGIN, databaseId: PREVIEW_ID });
  assert.deepEqual(problems, []);
  return config;
}

const clone = (config: WranglerConfig): WranglerConfig => JSON.parse(JSON.stringify(config)) as WranglerConfig;
const has = (problems: string[], fragment: RegExp) => assert.ok(problems.some((problem) => fragment.test(problem)), `expected ${fragment} in ${JSON.stringify(problems)}`);

describe('the preview configuration', () => {
  test('givenCommittedTemplate_whenPreviewRendered_thenTheMw4BindingsCronsAndPreviewVars', () => {
    const config = preview();
    assert.equal(config.name, 'marketing-preview');
    assert.equal(config.workers_dev, true);
    assert.equal(config.preview_urls, false);
    assert.deepEqual(config.d1_databases, [{ binding: 'DB', database_name: 'waitlist-preview', database_id: PREVIEW_ID, migrations_dir: 'migrations' }]);
    assert.deepEqual(config.ratelimits.map((limit) => limit.name), ['RL_SUBMIT', 'RL_CONFIRM', 'RL_FOLLOW_UP', 'RL_MANAGE', 'RL_ONE_CLICK', 'RL_PROVIDER_EVENTS']);
    assert.deepEqual(config.triggers.crons, ['* * * * *', DAILY_CRON]);
    assert.equal(config.vars.ENVIRONMENT, 'preview');
    assert.equal(config.vars.CHALLENGE_VERIFIER, 'turnstile');
    assert.equal(config.vars.MAIL_TRANSPORT, 'capture');
    assert.equal(config.vars.SITE_ORIGIN, PREVIEW_ORIGIN);
    for (const name of ['EMAIL_HASH_KEY_ID', 'EMAIL_ENC_KEY_ID', 'MANAGE_LINK_KEY_ID', 'CAPTURE_KEY_ID']) assert.match(config.vars[name]!, /^prev-\d+$/, name);
    assert.equal(config.observability.logs?.invocation_logs, false);
    assert.equal(JSON.stringify(config).includes('${'), false);
    assert.equal('account_id' in config, false);
  });

  test('givenPreviewConfiguration_whenRendered_thenTheDailyPurgeIsScheduled', () => {
    // The purge itself: worker/test/retention.test.ts (MW.4). Here: the deployed preview runs it daily.
    const config = preview();
    assert.ok(config.triggers.crons.includes(DAILY_CRON));
    assert.equal(config.vars.ENVIRONMENT, 'preview');
    const without = clone(config);
    without.triggers.crons = ['* * * * *'];
    has(configProblems(without, 'preview'), /crons/);
  });

  test('givenTemplateVars_whenComparedWithTheLocalConfig_thenRetentionAndBudgetsEqual', () => {
    const local = JSON.parse(readFileSync(path.join(SITE, 'worker', 'wrangler.local.json'), 'utf8')) as { vars: Record<string, string>; ratelimits: unknown; triggers: unknown };
    const config = preview();
    for (const [name, value] of Object.entries(local.vars)) {
      if (/^(?:RETENTION_|BUDGET_|PROVIDER_|SEND_|TIME_TRAVEL_)/.test(name)) assert.equal(config.vars[name], value, name);
    }
    assert.deepEqual(config.ratelimits, local.ratelimits);
    assert.deepEqual(config.triggers, local.triggers);
  });

  test('givenPreviewOriginNotThePreviewWorkersOnWorkersDev_whenRendered_thenRefused', () => {
    for (const origin of ['https://marketing.acct.workers.dev', 'https://marketing-preview.acct.workers.dev/', 'https://evil.test', '', 'https://marketing-site.invalid']) {
      const { problems } = renderConfig(loadTemplate(), { environment: 'preview', siteOrigin: origin, databaseId: PREVIEW_ID });
      has(problems, /SITE_ORIGIN/);
    }
  });
});

describe('the key allowlist (SEC-19, plan 15 MW.5)', () => {
  test('givenWranglerConfigWithUnlistedKey_whenBuilt_thenRefused', () => {
    const mutations: [string, (config: WranglerConfig) => void, RegExp][] = [
      ['a route', (config) => { (config as unknown as Record<string, unknown>).routes = [{ pattern: 'x.example/*' }]; }, /routes/],
      ['an account id', (config) => { (config as unknown as Record<string, unknown>).account_id = '0'.repeat(32); }, /account_id/],
      ['a tail consumer', (config) => { (config as unknown as Record<string, unknown>).tail_consumers = [{ service: 'x' }]; }, /tail_consumers/],
      ['a service binding', (config) => { (config as unknown as Record<string, unknown>).services = [{ binding: 'X', service: 'y' }]; }, /services/],
      ['an assets option', (config) => { (config.assets as unknown as Record<string, unknown>).run_worker_first = true; (config.assets as unknown as Record<string, unknown>).serve_directly = true; }, /assets/],
      ['a D1 option', (config) => { (config.d1_databases[0] as unknown as Record<string, unknown>).preview_database_id = PREVIEW_ID; }, /d1_databases/],
      ['an observability option', (config) => { (config.observability as unknown as Record<string, unknown>).destinations = ['x']; }, /observability/],
      ['a compatibility flag', (config) => { (config as unknown as Record<string, unknown>).compatibility_flags = ['nodejs_compat']; }, /compatibility_flags/],
    ];
    for (const [name, mutate, fragment] of mutations) {
      const config = clone(preview());
      mutate(config);
      has(configProblems(config, 'preview'), fragment);
      assert.ok(configProblems(config, 'preview').length > 0, name);
    }
  });

  test('givenSecretOrKeyMaterialInVars_whenChecked_thenRefused', () => {
    for (const name of ['EMAIL_HASH_KEYS', 'EMAIL_ENC_KEYS', 'MANAGE_LINK_KEYS', 'CAPTURE_KEYS', 'RATE_BUCKET_KEY', 'TURNSTILE_SECRET', 'MAINTENANCE_MODE',
      'RESEND_API_KEY', 'PROVIDER_EVENTS_KEY', 'MAIL_SENDER_NAME', 'MAIL_POSTAL_ADDRESS', 'MAIL_REPLY_TO']) {
      const config = clone(preview());
      config.vars[name] = 'placeholder-not-a-secret';
      has(configProblems(config, 'preview'), new RegExp(name));
    }
  });

  test('givenPreviewConfigWithMailBindingOrProviderCredential_whenChecked_thenRefused', () => {
    const binding = clone(preview());
    (binding as unknown as Record<string, unknown>).send_email = [{ name: 'MAIL' }];
    has(configProblems(binding, 'preview'), /send_email/);
    const credential = clone(preview());
    credential.vars.RESEND_API_KEY = 'placeholder-not-a-secret';
    has(configProblems(credential, 'preview'), /mail_provider_outside_production/);
    const transport = clone(preview());
    transport.vars.MAIL_TRANSPORT = 'cloudflare';
    has(configProblems(transport, 'preview'), /unknown_mail_transport/);
    const provider = clone(preview());
    provider.vars.MAIL_TRANSPORT = 'resend';
    has(configProblems(provider, 'preview'), /mail_provider_outside_production/);
  });
});

describe('preview and production are separate (MW-D24)', () => {
  test('givenPreviewBoundToProductionDatabase_whenChecked_thenFails', () => {
    const byName = clone(preview());
    byName.d1_databases[0]!.database_name = 'waitlist';
    has(configProblems(byName, 'preview'), /waitlist-preview/);
    const { problems } = renderConfig(loadTemplate(), { environment: 'preview', siteOrigin: PREVIEW_ORIGIN, databaseId: PRODUCTION_ID, productionDatabaseId: PRODUCTION_ID });
    has(problems, /production database/);
    const two = clone(preview());
    two.d1_databases.push({ ...two.d1_databases[0]!, binding: 'PROD', database_name: 'waitlist' });
    has(configProblems(two, 'preview'), /exactly one D1 database/);
  });

  test('givenProductionWranglerConfig_whenChecked_thenWorkersDevAndPreviewUrlsDisabled', () => {
    const template = loadTemplate();
    assert.equal(template.production.workers_dev, false);
    assert.equal(template.production.preview_urls, false);
    // A production configuration with either on is refused.
    const { config } = renderConfig(template, { environment: 'production', siteOrigin: 'https://final-domain.dev', databaseId: PRODUCTION_ID });
    for (const key of ['workers_dev', 'preview_urls'] as const) {
      const on = clone(config);
      on[key] = true;
      has(configProblems(on, 'production'), new RegExp(key));
    }
    // And today every production configuration is refused: the site has no domain, no Turnstile widget
    // of its own and no final texts yet.
    const today = renderConfig(template, { environment: 'production', databaseId: PRODUCTION_ID });
    has(today.problems, /placeholder_origin_on_production/);
    has(today.problems, /needs the final texts, accepted by the maintainer/);
    has(today.problems, /needs its own widget's sitekey/);
  });

  test('givenProductionConfigWithTestCredentialOrPreviewKey_whenChecked_thenRefused', () => {
    const { config } = renderConfig(loadTemplate(), { environment: 'production', siteOrigin: 'https://final-domain.dev', databaseId: PRODUCTION_ID });
    const previewKey = clone(config);
    previewKey.vars.EMAIL_ENC_KEY_ID = 'prev-1';
    has(configProblems(previewKey, 'production'), /email_enc_key_id_not_production/);
    const testSitekey = clone(config);
    testSitekey.vars.TURNSTILE_SITEKEY = '1x00000000000000000000AA';
    has(configProblems(testSitekey, 'production'), /turnstile_test_sitekey_on_production/);
    // The site build's sitekey (src/config/waitlist.ts) is Cloudflare's test key today, so a
    // production build is refused for it as well.
    has(configProblems(config, 'production', { siteSitekey: '1x00000000000000000000AA' }), /the site's Turnstile sitekey is a Cloudflare test key/);
    assert.equal(configProblems(config, 'preview', { siteSitekey: '1x00000000000000000000AA' }).some((problem) => /sitekey/.test(problem)), false);
  });

  test('givenTestCountryAndTestTimeHeaders_whenRendered_thenOnThePreviewOnlyAndRefusedOnProduction', () => {
    assert.equal(preview().vars.COUNTRY_TEST_HEADER, 'on');
    const { config } = renderConfig(loadTemplate(), { environment: 'production', siteOrigin: 'https://final-domain.dev', databaseId: PRODUCTION_ID });
    assert.equal('COUNTRY_TEST_HEADER' in config.vars, false);
    assert.equal(preview().vars.END_TEST_HEADER, 'on');
    assert.equal('END_TEST_HEADER' in config.vars, false);
    // The Worker's own check, on a production origin that is not a placeholder.
    const facts = { productionOrigin: 'https://final-domain.dev', placeholderLegal: false };
    assert.doesNotThrow(() => checkVars(config.vars as unknown as Env, facts));
    assert.throws(() => checkVars({ ...config.vars, COUNTRY_TEST_HEADER: 'on' } as unknown as Env, facts), /country_test_header_on_production/);
    assert.throws(() => checkVars({ ...config.vars, END_TEST_HEADER: 'on' } as unknown as Env, facts), /end_test_header_on_production/);
  });

  test('givenProductionTemplate_whenRendered_thenTheProviderTransportTheSendBudgetsAndNoMailBinding', () => {
    const { config } = renderConfig(loadTemplate(), { environment: 'production', siteOrigin: 'https://final-domain.dev', databaseId: PRODUCTION_ID });
    assert.equal(config.vars.MAIL_TRANSPORT, 'resend');
    assert.deepEqual([config.vars.BUDGET_SEND_24_HOURS, config.vars.BUDGET_SEND_31_DAYS], ['20', '500']);
    const binding = clone(config);
    (binding as unknown as Record<string, unknown>).send_email = [{ name: 'MAIL' }];
    has(configProblems(binding, 'production'), /send_email/);
    const secret = clone(config);
    secret.vars.MAIL_POSTAL_ADDRESS = 'somewhere';
    has(configProblems(secret, 'production'), /MAIL_POSTAL_ADDRESS: a secret is set with wrangler secret put/);
  });

  test('givenPlaceholderProduction_whenMaintainerPurposeRendered_thenRefused', () => {
    for (const purpose of ['tools', 'migrations'] as const) {
      const { problems } = renderConfig(loadTemplate(), { environment: 'production', databaseId: PRODUCTION_ID, purpose });
      has(problems, /placeholder_origin_on_production/);
      has(problems, /needs the final texts, accepted by the maintainer/);
      has(problems, /needs its own widget's sitekey/);
    }
  });

  test('givenEarlierRenderedFile_whenRenderingIsRefused_thenTheOldFileIsGone', () => {
    const out = path.join(mkdtempSync(path.join(tmpdir(), 'wrangler-config-')), 'wrangler.json');
    writeFileSync(out, '{}');
    const result = spawnSync(process.execPath, [path.join(SITE, 'scripts', 'wrangler-config.ts'), '--environment', 'production', '--purpose', 'tools', '--database-id', PRODUCTION_ID, '--out', out]);
    assert.equal(result.status, 1);
    assert.equal(existsSync(out), false);
  });

  test('givenMaintainerPurposesForProduction_whenRendered_thenOwnDatabaseMigrationsAndNoAssets', () => {
    const render = (options: { databaseId?: string; previewDatabaseId?: string; purpose: 'tools' | 'migrations' | 'migrations-preview' }) => renderConfig(loadTemplate(), { environment: 'production', ...options });
    for (const purpose of ['tools', 'migrations'] as const) {
      const { config, problems } = render({ databaseId: PRODUCTION_ID, previewDatabaseId: PREVIEW_ID, purpose });
      assert.deepEqual(config.d1_databases, [{ binding: 'DB', database_name: 'waitlist', database_id: PRODUCTION_ID, migrations_dir: path.join(SITE, 'worker', 'migrations'), migrations_table: 'd1_migrations' }]);
      assert.equal(config.assets, undefined);
      assert.equal(problems.some((problem) => /preview database|database id/.test(problem)), false);
    }
    has(render({ purpose: 'tools' }).problems, /needs the database id/);
    has(render({ databaseId: PREVIEW_ID, previewDatabaseId: PREVIEW_ID, purpose: 'tools' }).problems, /must never bind the preview database/);
    // The capture sink exists on the preview only (MW-D23).
    has(render({ databaseId: PRODUCTION_ID, purpose: 'migrations-preview' }).problems, /for the preview only/);
  });

  test('givenMaintainerPurposesForThePreview_whenRendered_thenTheirOwnMigrationsDirAndTableAndNoAssets', () => {
    const migrations = renderConfig(loadTemplate(), { environment: 'preview', siteOrigin: PREVIEW_ORIGIN, databaseId: PREVIEW_ID, purpose: 'migrations' });
    assert.deepEqual(migrations.problems, []);
    assert.equal(migrations.config.d1_databases[0]!.migrations_dir, path.join(SITE, 'worker', 'migrations'));
    assert.equal(migrations.config.d1_databases[0]!.migrations_table, 'd1_migrations');
    assert.equal(migrations.config.assets, undefined);
    const sink = renderConfig(loadTemplate(), { environment: 'preview', siteOrigin: PREVIEW_ORIGIN, databaseId: PREVIEW_ID, purpose: 'migrations-preview' });
    assert.deepEqual(sink.problems, []);
    assert.equal(sink.config.d1_databases[0]!.migrations_dir, path.join(SITE, 'worker', 'migrations-preview'));
    assert.equal(sink.config.d1_databases[0]!.migrations_table, 'd1_migrations_preview');
    const noId = renderConfig(loadTemplate(), { environment: 'preview', siteOrigin: PREVIEW_ORIGIN, purpose: 'tools' });
    has(noId.problems, /needs the database id/);
  });

  test('givenObservabilityWithInvocationLogs_whenChecked_thenRefused', () => {
    // Invocation logs record request URLs, and a one-click path holds a token.
    const config = clone(preview());
    config.observability.logs!.invocation_logs = true;
    has(configProblems(config, 'preview'), /invocation_logs/);
  });
});
