// The key-ring generator (MW.5, MW.6; plan 11.10, decision row 329's format): every ring and key in
// its own 0600 file in a new 0700 directory outside the work tree, values never printed, and rings the
// Worker's own configuration check accepts for that environment and no other.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readdirSync, readFileSync, statSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { describe, test } from 'node:test';
import { SITE } from '../tools/waitlist/lib.ts';
import { buildConfig, ConfigError, loadConfig, type Env } from '../worker/src/config.ts';

const TOOL = path.join(SITE, 'tools', 'waitlist-keygen.ts');
const run = (...args: string[]) => spawnSync(process.execPath, [TOOL, ...args], { encoding: 'utf8' });
const RINGS = ['EMAIL_HASH_KEYS', 'EMAIL_ENC_KEYS', 'MANAGE_LINK_KEYS', 'CAPTURE_KEYS'];

describe('waitlist-keygen.ts', () => {
  test('givenPreviewEnvironment_whenGenerated_thenPrevRingsInPrivateFilesThatThePreviewConfigAccepts', async () => {
    // Given
    const out = path.join(mkdtempSync(path.join(tmpdir(), 'keygen-')), 'rings');

    // When
    const result = run('--environment', 'preview', '--out', out, '--turnstile-test-secret');

    // Then
    assert.equal(result.status, 0, result.stderr);
    assert.equal(statSync(out).mode & 0o777, 0o700);
    assert.deepEqual(readdirSync(out).sort(), [...RINGS, 'RATE_BUCKET_KEY', 'TURNSTILE_SECRET', 'keys.json'].sort());
    const values: string[] = [];
    for (const name of readdirSync(out)) {
      assert.equal(statSync(path.join(out, name)).mode & 0o777, 0o600, name);
      const text = readFileSync(path.join(out, name), 'utf8');
      assert.ok(!text.endsWith('\n'), `${name} has no trailing newline (wrangler secret put reads it whole)`);
      if (name !== 'keys.json' && name !== 'TURNSTILE_SECRET') values.push(text);
    }
    for (const name of RINGS) assert.deepEqual(Object.keys(JSON.parse(readFileSync(path.join(out, name), 'utf8')) as object), ['prev-1']);
    assert.equal(readFileSync(path.join(out, 'TURNSTILE_SECRET'), 'utf8'), '1x0000000000000000000000000000000AA');
    // No value reaches the output: only names and key ids.
    for (const value of values) {
      for (const fragment of Object.values(JSON.parse(value.startsWith('{') ? value : JSON.stringify({ v: value })) as Record<string, string>)) {
        assert.ok(!result.stdout.includes(fragment) && !result.stderr.includes(fragment));
      }
    }
    assert.match(result.stdout, /EMAIL_HASH_KEY_ID=prev-1/);
    // The rings load under the Worker's own check for the preview.
    const keys = JSON.parse(readFileSync(path.join(out, 'keys.json'), 'utf8')) as Record<string, unknown>;
    const env = {
      ENVIRONMENT: 'preview', SITE_ORIGIN: 'https://marketing-preview.example.workers.dev', MAIL_TRANSPORT: 'capture', CHALLENGE_VERIFIER: 'turnstile',
      EMAIL_HASH_KEY_ID: 'prev-1', EMAIL_ENC_KEY_ID: 'prev-1', MANAGE_LINK_KEY_ID: 'prev-1', CAPTURE_KEY_ID: 'prev-1',
      ...Object.fromEntries(Object.entries(keys).map(([name, value]) => [name, typeof value === 'string' ? value : JSON.stringify(value)])),
    };
    const config = await loadConfig(env as unknown as Env);
    assert.equal(config.environment, 'preview');
    assert.equal(config.captureKeys?.current, 1);
  });

  test('givenOutputInsideWorkTreeOrExistingOrAnotherEnvironment_whenGenerating_thenRefusedAndNothingWritten', () => {
    const inside = path.join(SITE, 'build', 'keygen-should-not-exist');
    const refusedInside = run('--environment', 'preview', '--out', inside);
    assert.equal(refusedInside.status, 1);
    assert.match(refusedInside.stderr, /must be outside the git work tree/);
    const existing = mkdtempSync(path.join(tmpdir(), 'keygen-existing-'));
    mkdirSync(path.join(existing, 'rings'));
    assert.equal(run('--environment', 'preview', '--out', path.join(existing, 'rings')).status, 1);
    assert.deepEqual(readdirSync(path.join(existing, 'rings')), []);
    for (const environment of ['local', 'staging', 'Production']) {
      const refused = run('--environment', environment, '--out', path.join(existing, environment));
      assert.equal(refused.status, 1, environment);
    }
    const testSecret = run('--environment', 'production', '--out', path.join(existing, 'p2'), '--turnstile-test-secret');
    assert.equal(testSecret.status, 1);
    assert.match(testSecret.stderr, /test secret is never used on production/);
    // Production's keys stay out of every work tree, not only this one.
    mkdirSync(path.join(existing, 'other', '.git'), { recursive: true });
    const otherTree = run('--environment', 'production', '--out', path.join(existing, 'other', 'rings'));
    assert.equal(otherTree.status, 1);
    assert.match(otherTree.stderr, /outside every git work tree/);
    assert.deepEqual(readdirSync(existing).sort(), ['other', 'rings']);
    assert.deepEqual(readdirSync(path.join(existing, 'other')), ['.git']);
  });

  test('givenProductionEnvironment_whenGenerated_thenOnlyProductionsProdRingsInPrivateFiles', async () => {
    // Given
    const out = path.join(mkdtempSync(path.join(tmpdir(), 'keygen-')), 'rings');

    // When
    const result = run('--environment', 'production', '--out', out);

    // Then: no capture ring, no Turnstile secret, no mail secret
    assert.equal(result.status, 0, result.stderr);
    assert.equal(statSync(out).mode & 0o777, 0o700);
    assert.deepEqual(readdirSync(out).sort(), ['EMAIL_ENC_KEYS', 'EMAIL_HASH_KEYS', 'MANAGE_LINK_KEYS', 'RATE_BUCKET_KEY', 'keys.json']);
    for (const name of readdirSync(out)) assert.equal(statSync(path.join(out, name)).mode & 0o777, 0o600, name);
    const keys = JSON.parse(readFileSync(path.join(out, 'keys.json'), 'utf8')) as Record<string, string | Record<string, string>>;
    assert.deepEqual(Object.keys(keys).sort(), ['EMAIL_ENC_KEYS', 'EMAIL_HASH_KEYS', 'MANAGE_LINK_KEYS', 'RATE_BUCKET_KEY']);
    const values = Object.values(keys).flatMap((value) => (typeof value === 'string' ? [value] : Object.values(value)));
    assert.equal(new Set(values).size, 4);
    assert.ok(values.every((value) => !result.stdout.includes(value) && !result.stderr.includes(value)), 'no value is printed');
    assert.deepEqual(result.stdout.trim().split('\n').slice(1), ['EMAIL_HASH_KEY_ID=prod-1', 'EMAIL_ENC_KEY_ID=prod-1', 'MANAGE_LINK_KEY_ID=prod-1']);

    // And the rings open production only.
    const env = (environment: string, prefix: string, origin: string, more: Record<string, string>) => ({
      ENVIRONMENT: environment, SITE_ORIGIN: origin, CHALLENGE_VERIFIER: 'turnstile', BUDGET_PREFIX_MAIL_DAY: '5',
      EMAIL_HASH_KEY_ID: `${prefix}-1`, EMAIL_ENC_KEY_ID: `${prefix}-1`, MANAGE_LINK_KEY_ID: `${prefix}-1`, ...more,
      ...Object.fromEntries(Object.entries(keys).map(([name, value]) => [name, typeof value === 'string' ? value : JSON.stringify(value)])),
    }) as unknown as Env;
    const facts = { productionOrigin: 'https://site.example', placeholderLegal: false };
    const config = await buildConfig(env('production', 'prod', facts.productionOrigin, { MAIL_TRANSPORT: 'resend' }), facts, 'tools');
    assert.equal(config.environment, 'production');
    await assert.rejects(buildConfig(env('preview', 'prev', 'https://marketing-preview.example.workers.dev', { MAIL_TRANSPORT: 'capture', CAPTURE_KEY_ID: 'prev-1' }), facts, 'tools'),
      (error) => error instanceof ConfigError && error.code === 'email_hash_keys_version_prefix');
  });
});
