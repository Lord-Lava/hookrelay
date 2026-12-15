// Unit tests of the brand module and scripts/check-brand.ts (D-DD29). The product name never
// appears literally in this file: the fixtures build it from src/brand.ts or from two halves, so
// this file passes the check it tests.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { describe, test } from 'node:test';
import { applyBrand, applyBrandTokens, brand, wireContract } from '../src/brand.ts';
import { brandNames, brandPatterns, check, findings, normalise } from '../scripts/check-brand.ts';
import { REPO_ROOT } from '../scripts/lib/paths.ts';
import { tree } from './support.ts';

/** The cases the repository-wide check's matcher (scripts/brand_registry.py) runs too. */
interface MatcherFixture {
  names: { names: string[]; domains: string[] };
  cases: { name: string; text: string; findings: [number, string][] }[];
}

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

  test('givenCamelCaseCompounds_whenMatched_thenCaught', () => {
    // Given: the canonical forms inside identifiers (built from the two halves)
    const [first, second] = ['Hook', 'Relay'];
    const compounds = [
      `${first}${second}Client`, `use${first}${second}`, `${first.toLowerCase()}${second.toLowerCase()}Sdk`,
      `${first.toLowerCase()}${second}Options`, `create${first.toUpperCase()}${second.toUpperCase()}_URL`,
      `${first}${second}2`,
    ];
    for (const compound of compounds) {
      // When / Then
      assert.equal(findings(`const x = ${compound};`).length, 1, compound);
    }
    // A longer word is not a compound: the form runs on into a lower-case letter, or a lower-case
    // form follows a letter
    for (const word of [`${first}${second.toLowerCase()}ed`, `web${first.toLowerCase()}${second.toLowerCase()}`]) {
      assert.deepEqual(findings(word), [], word);
    }
  });

  test('givenMarkupOrEntityBetweenTheWords_whenMatched_thenCaught', () => {
    // Given: the words joined by markup that renders as nothing, emphasis markers or named entities
    const [first, second] = ['Hook', 'Relay'];
    const spellings = [
      `${first}<wbr>${second}`, `${first}<wbr/>${second}`, `${first}<span></span>${second}`,
      `${first}<span class="x"> </span>${second}`, `**${first}**${second}`, `_${first}_${second}`,
      `${first}&ZeroWidthSpace;${second}`, `${first}&NoBreak;${second}`, `${first}&ensp;${second}`,
    ];
    for (const spelling of spellings) {
      // When / Then
      assert.equal(findings(spelling).length, 1, spelling);
    }
  });

  test('givenWireContractsOutsideTheModule_whenChecked_thenStillReported', () => {
    // Given: a page that spells a wire contract itself instead of importing wireContract
    const root = tree({ 'src/brand.ts': '', 'src/content/docs/a.mdx': `Type ${wireContract.problemTypePrefix}conflict.\n`,
      'src/content/docs/b.mdx': `ApiKey ${wireContract.apiKeyRealm}\n`, 'src/content/docs/c.mdx': `Keys start with ${wireContract.apiKeyPrefix}.\n` });

    // When
    const violations = check(root, { 'src/brand.ts': 'the module' });

    // Then: the two contracts that contain the name are reported; the key prefix has none
    assert.deepEqual(violations.map((violation) => violation.split(':')[1]!.trim()).sort(),
      ['docs-site/src/content/docs/a.mdx', 'docs-site/src/content/docs/b.mdx']);
  });

  test('givenNumericReferenceBeyondUnicode_whenNormalised_thenKeptAsWritten', () => {
    // Given: references a test file may hold literally (no code point beyond U+10FFFF exists)
    // When / Then: no exception, and the text stays
    assert.equal(normalise('&#x110000; &#9999999;'), '&#x110000; &#9999999;');
    assert.equal(normalise('&constructor; &ToString;'), '&constructor; &ToString;');
    assert.deepEqual(findings('&#x110000;'), []);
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

describe('shared matcher cases', () => {
  test('givenSharedFixture_whenMatched_thenEveryCaseAgreesWithTheRepositoryCheck', () => {
    // Given: brand/test-fixtures/brand-matcher.json, a fictitious brand
    const fixture = JSON.parse(readFileSync(path.join(REPO_ROOT, 'brand', 'test-fixtures', 'brand-matcher.json'), 'utf8')) as MatcherFixture;
    const patterns = brandPatterns(fixture.names);
    for (const entry of fixture.cases) {
      // When
      const found = findings(entry.text, patterns).map((finding) => [finding.line, finding.match]);

      // Then
      assert.deepEqual(found, entry.findings, entry.name);
    }
    assert.ok(fixture.cases.length >= 20);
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
