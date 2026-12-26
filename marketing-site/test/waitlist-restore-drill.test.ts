// The restore drill's refusals (MW.5 acceptance criterion 3): it runs against the preview or a local
// Worker only, keeps its state outside the work tree, never overwrites an earlier drill's state, and
// reaches no remote database but the dedicated preview database. Its full run is in the workerd
// integration suite (scripts/worker-integration.ts, step 6).
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import { SITE } from '../tools/waitlist/lib.ts';
import { randomBytes, toBase64Url } from '../worker/src/crypto.ts';

const TOOL = path.join(SITE, 'tools', 'waitlist-restore-drill.ts');
const run = (args: string[], env: Record<string, string> = {}) => spawnSync(process.execPath, [TOOL, ...args], { encoding: 'utf8', env: { ...process.env, ...env } });
/** Fresh dev- rings for the local configuration, outside the work tree. */
const keys = () => {
  const file = path.join(mkdtempSync(path.join(tmpdir(), 'drill-keys-')), 'keys.json');
  const ring = () => ({ 'dev-1': toBase64Url(randomBytes(32)) });
  writeFileSync(file, JSON.stringify({ EMAIL_HASH_KEYS: ring(), EMAIL_ENC_KEYS: ring(), MANAGE_LINK_KEYS: ring(), CAPTURE_KEYS: ring(), RATE_BUCKET_KEY: toBase64Url(randomBytes(32)) }), { mode: 0o600 });
  return file;
};

test('givenStateInsideTheWorkTree_whenDrillRuns_thenRefusedAndNothingPrinted', () => {
  const result = run(['verify', '--keys', keys(), '--state', path.join(SITE, 'build', 'drill.json'), '--expect', 'restored']);
  assert.equal(result.status, 1);
  assert.match(result.stderr, /the drill state must be outside the git work tree/);
  assert.equal(result.stdout, '');
});

test('givenRemoteFlagWithTheLocalConfig_whenDrillRuns_thenRefusedBeforeAnyWranglerCall', () => {
  const state = path.join(mkdtempSync(path.join(tmpdir(), 'drill-state-')), 'state.json');
  const result = run(['seed', '--keys', keys(), '--remote', '--origin', 'https://marketing-preview.example.workers.dev', '--state', state],
    { MARKETING_PREVIEW_D1_DATABASE_ID: '0f1e2d3c-4b5a-4968-8776-655443322110' });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /only the preview database waitlist-preview/);
  assert.equal(result.stdout, '');
});

test('givenUnknownCommandOrMissingState_whenDrillRuns_thenUsage', () => {
  for (const args of [['erase', '--keys', keys(), '--state', '/tmp/x'], ['seed', '--keys', keys()]]) {
    const result = run(args);
    assert.equal(result.status, 1, args.join(' '));
    assert.match(result.stderr, /usage: waitlist-restore-drill\.ts/);
  }
});
