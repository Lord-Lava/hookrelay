// The waitlist Worker's deploy project (MW-D32, MW.4 admission): marketing-site/deploy holds Wrangler
// only, installed with npm ci --ignore-scripts from the public registry, and its lock equals the one
// DD.5 admitted for docs-site/deploy entry for entry, so one review covers both.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { deployProblems, type Lock } from '../scripts/check-lock.ts';

const site = path.resolve(import.meta.dirname, '..');
const read = (file: string) => readFileSync(path.join(site, file), 'utf8');
const entry = { version: '4.173.1', resolved: 'https://registry.npmjs.org/wrangler/-/wrangler-4.173.1.tgz', integrity: 'sha512-AAA', license: 'MIT OR Apache-2.0' };
const admitted: Lock = { packages: { '': {}, 'node_modules/wrangler': entry } };
const manifest = { name: 'marketing-site-deploy', dependencies: { wrangler: '4.173.1' } };
const npmrc = 'registry=https://registry.npmjs.org/\nignore-scripts=true\n';

test('givenCommittedDeployProject_whenChecked_thenNoProblem', () => {
  assert.deepEqual(deployProblems(JSON.parse(read('deploy/package-lock.json')) as Lock, JSON.parse(read('../docs-site/deploy/package-lock.json')) as Lock,
    JSON.parse(read('deploy/package.json')) as Record<string, unknown>, read('deploy/.npmrc')), []);
});

test('givenDeployEntryNotInDocsDeployLock_whenChecked_thenFails', () => {
  const problems = deployProblems({ packages: { '': {}, 'node_modules/wrangler': { ...entry, version: '4.174.0' } } }, admitted, manifest, npmrc);
  assert.equal(problems.length, 1);
  assert.match(problems[0]!, /node_modules\/wrangler: 4\.174\.0 is not the entry docs-site\/deploy admitted/);
});

test('givenDeployManifestWithScriptsOrAnotherDependency_whenChecked_thenFails', () => {
  assert.equal(deployProblems(admitted, admitted, { ...manifest, scripts: { postinstall: 'x' } }, npmrc).length, 1);
  assert.equal(deployProblems(admitted, admitted, { ...manifest, dependencies: { wrangler: '4.173.1', other: '1.0.0' } }, npmrc).length, 1);
  assert.equal(deployProblems(admitted, admitted, { ...manifest, devDependencies: { x: '1' } }, npmrc).length, 1);
});

test('givenDeployNpmrcWithoutIgnoreScriptsOrPublicRegistry_whenChecked_thenFails', () => {
  assert.equal(deployProblems(admitted, admitted, manifest, 'registry=https://registry.npmjs.org/\n').length, 1);
  assert.equal(deployProblems(admitted, admitted, manifest, 'registry=https://mirror.example/\nignore-scripts=true\n').length, 1);
});

test('givenUnlistedInstallScriptInDeployLock_whenChecked_thenFails', () => {
  const lock: Lock = { packages: { '': {}, 'node_modules/wrangler': entry, 'node_modules/evil': { ...entry, hasInstallScript: true } } };
  const problems = deployProblems(lock, lock, manifest, npmrc);
  assert.ok(problems.some((problem) => problem === 'node_modules/evil: declares an install script'));
});
