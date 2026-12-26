// The lock-file parity and policy check (decision 134's condition): every entry of the marketing
// lock equals an entry docs-site has admitted, resolves on the public registry, carries an
// integrity hash and a licence on the allowlist.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { lockProblems, overrideProblems, type Lock } from '../scripts/check-lock.ts';

const entry = { version: '1.0.0', resolved: 'https://registry.npmjs.org/a/-/a-1.0.0.tgz', integrity: 'sha512-AAA', license: 'MIT' };
const admitted: Lock = { packages: { '': {}, 'node_modules/a': entry } };

test('givenLockEqualToAdmittedEntries_whenChecked_thenNoProblem', () => {
  assert.deepEqual(lockProblems({ packages: { '': {}, 'node_modules/a': entry } }, admitted), []);
});

test('givenEntryNotAdmittedByDocsSite_whenChecked_thenFails', () => {
  const problems = lockProblems({ packages: { '': {}, 'node_modules/a': { ...entry, version: '1.0.1', integrity: 'sha512-BBB' } } }, admitted);
  assert.deepEqual(problems, [
    'node_modules/a: 1.0.1 is not the admitted docs-site entry (docs-site has 1.0.0); update docs-site/package-lock.json and marketing-site/package-lock.json in the same change (README, "Dependency updates")',
  ]);
});

test('givenEntryDocsSiteDoesNotHave_whenChecked_thenFailsNamingTheMissingEntry', () => {
  const problems = lockProblems({ packages: { '': {}, 'node_modules/b': entry } }, admitted);
  assert.equal(problems[0], 'node_modules/b: 1.0.0 is not the admitted docs-site entry (docs-site has no entry); update docs-site/package-lock.json and marketing-site/package-lock.json in the same change (README, "Dependency updates")');
});

test('givenMirrorUrlOrMissingIntegrityOrLicence_whenChecked_thenEachFails', () => {
  const problems = lockProblems({ packages: { '': {}, 'node_modules/a': { ...entry, resolved: 'https://mirror.example/a.tgz', integrity: '', license: 'SSPL-1.0' } } },
    { packages: { 'node_modules/a': { ...entry, resolved: 'https://mirror.example/a.tgz', integrity: '', license: 'SSPL-1.0' } } });
  assert.equal(problems.length, 3);
});

test('givenOverridesEqualToOrDifferentFromDocsSite_whenChecked_thenOnlyADifferenceFails', () => {
  const reviewed = { overrides: { 'svgo@4.1.0': { 'css-select': '7.0.0' } } };
  assert.deepEqual(overrideProblems(reviewed, reviewed), []);
  assert.deepEqual(overrideProblems({}, {}), []);
  for (const [own, other] of [[reviewed, {}], [{}, reviewed], [{ overrides: { 'svgo@4.1.0': { 'css-select': '8.0.0' } } }, reviewed]] as const) {
    assert.match(overrideProblems(own, other).join('\n'), /^package\.json: overrides .* differ from docs-site's /);
  }
});
