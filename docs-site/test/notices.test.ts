// Unit tests of scripts/third-party-notices.ts.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { attribute, notices, packageOf } from '../scripts/third-party-notices.ts';
import { tree } from './support.ts';

const LOCK = JSON.stringify({ packages: { 'node_modules/lib': { version: '1.0.0', license: 'MIT' },
  'node_modules/nolicence': { version: '2.0.0', license: 'MIT' } } });

describe('third-party notices', () => {
  test('givenModuleIds_whenPackageRead_thenScopedAndPlainNames', () => {
    assert.equal(packageOf('/repo/docs-site/node_modules/@astrojs/starlight/dist/x.js'), '@astrojs/starlight');
    assert.equal(packageOf('/repo/docs-site/node_modules/a/node_modules/b/i.js'), 'a');
    assert.equal(packageOf('/repo/docs-site/src/components/Claim.astro'), null);
  });

  test('givenShippedClientChunk_whenAttributed_thenItsPackagesListed', () => {
    const records = [{ environment: 'client', fileName: '_astro/a.js', modules: ['/r/node_modules/lib/i.js'], importedCss: [] }];
    const { packages, unattributed } = attribute(records, ['_astro/a.js', 'index.html']);
    assert.deepEqual([...packages.keys()].sort(), ['@astrojs/starlight', 'astro', 'lib']);
    assert.deepEqual(unattributed, []);
  });

  test('givenUnattributedAsset_whenNoticesBuilt_thenFails', () => {
    // Given: a shipped script that no chunk and no asset rule explains
    const root = tree({ 'package-lock.json': LOCK });

    // When
    const { problems } = notices(root, [], ['_astro/unknown.js']);

    // Then
    assert.ok(problems.some((problem) => problem.includes('_astro/unknown.js is attributed to no package')), problems.join('\n'));
  });

  test('givenPackageWithoutLicenceFile_whenNoticesBuilt_thenFails', () => {
    // Given
    const root = tree({
      'package-lock.json': LOCK,
      'node_modules/lib/package.json': '{"version":"1.0.0","license":"MIT"}',
      'node_modules/lib/LICENSE': 'MIT text',
      'node_modules/nolicence/package.json': '{"version":"2.0.0","license":"MIT"}',
    });
    const records = [{ environment: 'client', fileName: '_astro/a.js', modules: ['/r/node_modules/lib/i.js', '/r/node_modules/nolicence/i.js'], importedCss: [] }];

    // When
    const { entries, problems } = notices(root, records, ['_astro/a.js']);

    // Then
    assert.ok(problems.some((problem) => problem.includes('nolicence@2.0.0 ships no licence file')), problems.join('\n'));
    assert.equal(entries.find((entry) => entry.name === 'lib')?.licenceFiles[0]?.text, 'MIT text');
  });
});
