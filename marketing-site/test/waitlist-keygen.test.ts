// The preview key-ring generator (MW.5; plan 11.10, decision row 329's format): every ring and key in
// its own 0600 file in a new 0700 directory outside the work tree, values never printed, and rings the
// Worker's own configuration check accepts for the preview.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readdirSync, readFileSync, statSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { describe, test } from 'node:test';
import { SITE } from '../tools/waitlist/lib.ts';
import { loadConfig, type Env } from '../worker/src/config.ts';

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
    for (const environment of ['production', 'local', 'staging']) {
      const refused = run('--environment', environment, '--out', path.join(existing, environment));
      assert.equal(refused.status, 1, environment);
    }
    const noTestSecretOutsidePreview = run('--environment', 'production', '--out', path.join(existing, 'p2'), '--turnstile-test-secret');
    assert.equal(noTestSecretOutsidePreview.status, 1);
  });
});
