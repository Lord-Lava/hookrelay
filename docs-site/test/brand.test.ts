// Unit tests of the brand module and scripts/check-brand.ts (D-DD29). The product name never
// appears literally in this file: the fixtures build it from src/brand.ts or from two halves, so
// this file passes the check it tests.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { applyBrand, applyBrandTokens, brand, wireContract } from '../src/brand.ts';
import { BRAND_PATTERN, check } from '../scripts/check-brand.ts';
import { tree } from './support.ts';

const NAME = ['Hook', 'Relay'].join('');

describe('brand check', () => {
  test('givenBrandInContentPage_whenBrandChecked_thenFails', () => {
    // Given
    const root = tree({ 'src/brand.ts': `export const name = '${NAME}';`, 'src/content/docs/index.mdx': `Welcome to ${NAME}.\n` });

    // When
    const violations = check(root, { 'src/brand.ts': 'the module' });

    // Then
    assert.equal(violations.length, 1);
    assert.match(violations[0]!, /src\/content\/docs\/index\.mdx:1/);
  });

  test('givenEverySpelling_whenMatched_thenCaught', () => {
    const spellings = [NAME, NAME.toLowerCase(), ['hook', 'relay'].join('-'), ['Hook', 'Relay'].join(' '),
      ['HOOK', 'RELAY'].join('_'), `api.${brand.domain}`];
    for (const spelling of spellings) {
      assert.ok(spelling.match(BRAND_PATTERN), spelling);
    }
    assert.equal(['web', 'hook', ' ', 'relay'].join('').match(BRAND_PATTERN), null);
  });

  test('givenBrandOnlyInBrandModuleAndLockFiles_whenBrandChecked_thenPasses', () => {
    // Given: generated trees are skipped, lock files are excluded
    const root = tree({
      'src/brand.ts': NAME,
      'package-lock.json': NAME,
      'deploy/package-lock.json': NAME,
      'node_modules/x/index.js': NAME,
      'dist/index.html': NAME,
      'src/content/docs/index.mdx': 'import { brand } from "../../brand.ts";\n{brand.productName}\n',
    });

    // When / Then
    assert.deepEqual(check(root, { 'src/brand.ts': 'the module' }), []);
  });
});

describe('brand module', () => {
  test('givenBrandTokens_whenApplied_thenReplacedAndUnknownTokenThrows', () => {
    assert.equal(applyBrandTokens('{productName} at {apiHost}'), `${brand.productName} at ${brand.hosts.api}`);
    assert.throws(() => applyBrandTokens('{nope}'), /unknown brand token/);
  });

  test('givenRebrand_whenContractTextApplied_thenNameReplacedAndWireContractsKept', () => {
    // Given: contract text written under the old name, rendered under a new one
    const source = { productName: 'OldName', domain: 'old.example' };
    const target = { productName: 'NewName', domain: 'new.example' };
    const text = `OldName signs requests; see api.old.example. Errors use ${wireContract.problemTypePrefix}not-found and keys start with ${wireContract.apiKeyPrefix}.`;

    // When
    const branded = applyBrand(text, source, target);

    // Then
    assert.equal(branded, `NewName signs requests; see api.new.example. Errors use ${wireContract.problemTypePrefix}not-found and keys start with ${wireContract.apiKeyPrefix}.`);
  });

  test('givenWireContractContainingTheSourceName_whenApplied_thenUnchanged', () => {
    // Given: a contract whose product name is spelled like the URN namespace
    const namespace = wireContract.problemTypePrefix.split(':')[1]!;
    const text = `${wireContract.problemTypePrefix}conflict from ${namespace}`;

    // When
    const branded = applyBrand(text, { productName: namespace, domain: 'x.example' }, { productName: 'New', domain: 'y.example' });

    // Then
    assert.equal(branded, `${wireContract.problemTypePrefix}conflict from New`);
  });

  test('givenUnchangedBrand_whenContractTextApplied_thenIdentical', () => {
    const text = `${brand.contractSources.productName} at ${brand.contractSources.domain}`;
    assert.equal(applyBrand(text), `${brand.productName} at ${brand.domain}`);
  });
});
