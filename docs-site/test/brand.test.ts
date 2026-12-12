// Unit tests of the brand module and scripts/check-brand.ts (D-DD29). The product name never
// appears literally in this file: the fixtures build it from src/brand.ts or from two halves, so
// this file passes the check it tests.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { applyBrand, applyBrandTokens, brand, wireContract } from '../src/brand.ts';
import { brandNames, check, findings } from '../scripts/check-brand.ts';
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
    // Given: the two words of the name, joined every way a page or component can join them
    const [first, second] = ['Hook', 'Relay'];
    const spellings = [
      first + second, (first + second).toLowerCase(), [first, second].join('-'), [first, second].join(' '),
      [first.toUpperCase(), second.toUpperCase()].join('_'), `api.${brand.domain}`,
      `${first}\u00a0${second}`, `${first}&nbsp;${second}`, `${first}{' '}${second}`, `${first}{" "}${second}`,
      `${first}&#x52;elay`, `${first}&#82;elay`, `${first}&shy;${second}`, `${first}\u00ad${second}`,
      `${first}\u200b${second}`, `${first}\n  ${second}`,
    ];
    for (const spelling of spellings) {
      // When / Then
      assert.equal(findings(spelling).length, 1, JSON.stringify(spelling));
    }
    assert.deepEqual(findings(['web', 'hook', ' ', 'relay'].join('')), []);
  });

  test('givenNameSplitAcrossLines_whenChecked_thenReportedOnItsFirstLine', () => {
    // Given
    const root = tree({ 'src/brand.ts': '', 'src/content/docs/a.mdx': `Intro\nWelcome to Hook\n  Relay today.\n` });

    // When
    const violations = check(root, { 'src/brand.ts': 'the module' });

    // Then
    assert.equal(violations.length, 1);
    assert.match(violations[0]!, /a\.mdx:2/);
  });

  test('givenSentinelBrand_whenBrandChecked_thenNewNameAndContractSourceNameAreGuarded', () => {
    // Given: the check under a rebrand: product Acme Widget on acme-widget.example, contract sources unchanged
    const sentinel = { ...brand, productName: 'AcmeWidget', shortName: 'Acme', domain: 'acme-widget.example' };
    const names = brandNames(sentinel);
    const root = tree({
      'src/brand.ts': '',
      'src/content/docs/new.mdx': 'Welcome to Acme Widget.\n',
      'src/content/docs/short.mdx': 'Acme sends events.\n',
      'src/content/docs/domain.mdx': 'See api.acme-widget.example.\n',
      'src/content/docs/old.mdx': `Formerly ${NAME}.\n`,
      'src/content/docs/clean.mdx': 'Acmes and widgets are unrelated words.\n',
    });

    // When
    const violations = check(root, { 'src/brand.ts': 'the module' }, names);

    // Then
    const files = violations.map((violation) => violation.split(':')[1]!.trim()).sort();
    assert.deepEqual(files, ['docs-site/src/content/docs/domain.mdx', 'docs-site/src/content/docs/new.mdx',
      'docs-site/src/content/docs/old.mdx', 'docs-site/src/content/docs/short.mdx']);
  });

  test('givenCurrentBrand_whenNamesRead_thenTheyComeFromTheBrandModule', () => {
    const names = brandNames();
    assert.ok(names.names.includes(brand.productName) && names.names.includes(brand.contractSources.productName));
    assert.ok(names.domains.includes(brand.domain));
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

  test('givenChallengeRealms_whenAppliedWithTheirSpelling_thenUnchanged', () => {
    // Given: the source name spelled as in the realms (docs/openapi.yaml's WWW-Authenticate examples)
    // (built at run time, so this file does not spell the name)
    const namespace = wireContract.problemTypePrefix.split(':')[1]!;
    const realms = `ApiKey realm="${namespace}"; Bearer realm="${namespace}-console"`;
    const text = `WWW-Authenticate: ${realms}; product ${namespace}`;

    // When
    const branded = applyBrand(text, { productName: namespace, domain: 'x.example' }, { productName: 'acme', domain: 'y.example' });

    // Then: both realms are wire contracts and keep their spelling; the product name is rebranded
    assert.equal(wireContract.apiKeyRealm, `realm="${namespace}"`);
    assert.equal(wireContract.consoleRealm, `realm="${namespace}-console"`);
    assert.equal(branded, `WWW-Authenticate: ${realms}; product acme`);
  });

  test('givenUnchangedBrand_whenContractTextApplied_thenIdentical', () => {
    const text = `${brand.contractSources.productName} at ${brand.contractSources.domain}`;
    assert.equal(applyBrand(text), `${brand.productName} at ${brand.domain}`);
  });
});
