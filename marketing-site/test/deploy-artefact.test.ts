// The deploy artefact's layout (MW.5; AR 11.6 step 3): static files, one Worker bundle and the
// rendered configurations, nothing that could run as server code from the static tree, and a
// SHA-256 that the check jobs verify before they read anything.
import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { describe, test } from 'node:test';
import { pack, sha256, type TarEntry } from '../../docs-site/scripts/lib/tar.ts';
import { artefactProblems, unpackArtefact } from '../scripts/deploy-artefact.ts';

const file = (name: string, text = 'x'): TarEntry => ({ path: name, type: 'file', data: Buffer.from(text) });
const dir = (name: string): TarEntry => ({ path: name, type: 'directory' });
const GOOD = [dir('site'), file('site/index.html'), file('site/_headers'), dir('site/early-access'), file('site/early-access/index.html'),
  dir('worker'), file('worker/index.js', 'export default {}'), file('wrangler.preview.json', '{}')];

describe('deploy artefact', () => {
  test('givenPreviewArtefact_whenChecked_thenNoProblem', () => {
    assert.deepEqual(artefactProblems(GOOD, false), []);
    assert.deepEqual(artefactProblems([...GOOD, file('wrangler.production.json', '{}')], true), []);
  });

  test('givenServerCodeOrConfigurationAmongTheStaticFiles_whenChecked_thenRefused', () => {
    for (const name of ['site/_worker.js', 'site/functions/api.js', 'site/_routes.json', 'site/_redirects', 'site/.assetsignore', 'site/wrangler.toml', 'site/a/wrangler.json', 'site/.npmrc',
      'site/.env', 'site/.env.production', 'site/.dev.vars', 'site/node_modules/x.js']) {
      assert.ok(artefactProblems([...GOOD, file(name)]).some((problem) => problem.includes('server code or configuration')), name);
    }
  });

  test('givenUnexpectedFileOrSecondBundleOrMissingPart_whenChecked_thenRefused', () => {
    assert.ok(artefactProblems([...GOOD, file('keys.json')]).length > 0);
    assert.ok(artefactProblems([...GOOD, file('worker/index.js.map')]).length > 0);
    assert.ok(artefactProblems([...GOOD, dir('tools')]).length > 0);
    assert.ok(artefactProblems(GOOD.filter((entry) => entry.path !== 'site/_headers')).some((problem) => problem.includes('site/_headers is missing')));
    assert.ok(artefactProblems(GOOD, true).some((problem) => problem.includes('wrangler.production.json is missing')));
    assert.ok(artefactProblems([...GOOD, file('wrangler.production.json', '{}')], false).some((problem) => problem.includes('preview-only')));
  });

  test('givenBundleWithAnNpmModuleOrOverBudget_whenChecked_thenRefused', () => {
    // SEC-12: no npm module, at most 50 KB gzip (decision row 334).
    const replace = (data: string) => GOOD.map((entry) => (entry.path === 'worker/index.js' ? file('worker/index.js', data) : entry));
    assert.ok(artefactProblems(replace('// node_modules/x/index.js')).some((problem) => problem.includes('npm module')));
    const random = randomBytes(80 * 1024).toString('base64');
    assert.ok(artefactProblems(replace(random)).some((problem) => problem.includes('gzip')));
  });

  test('givenArchiveWithAnotherSha256_whenUnpacked_thenRefusedBeforeAnythingIsWritten', () => {
    const work = mkdtempSync(path.join(tmpdir(), 'artefact-'));
    const archive = pack(GOOD);
    writeFileSync(path.join(work, 'a.tar'), archive);
    assert.throws(() => unpackArtefact(path.join(work, 'a.tar'), '0'.repeat(64), path.join(work, 'out')), /SHA-256/);
    assert.throws(() => unpackArtefact(path.join(work, 'a.tar'), 'not-hex', path.join(work, 'out')), /SHA-256/);
    assert.equal(unpackArtefact(path.join(work, 'a.tar'), sha256(archive), path.join(work, 'out')).length, GOOD.length);
    const bad = pack([...GOOD, file('site/_worker.js')]);
    writeFileSync(path.join(work, 'b.tar'), bad);
    assert.throws(() => unpackArtefact(path.join(work, 'b.tar'), sha256(bad), path.join(work, 'out2')), /server code/);
  });
});
