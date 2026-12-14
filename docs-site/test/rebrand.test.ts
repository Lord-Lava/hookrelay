// Unit tests of scripts/rebrand-test.ts (D-DD29). The build itself runs in CI (docs-site job).
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { describe, test } from 'node:test';
import { gzipSync } from 'node:zlib';
import { brand, wireContract } from '../src/brand.ts';
import { SENTINEL, builtText, leftovers, rewriteBrand } from '../scripts/rebrand-test.ts';

const MODULE = readFileSync(new URL('../src/brand.ts', import.meta.url), 'utf8');

describe('rebrand test', () => {
  test('givenBrandModule_whenRewritten_thenEveryValueBeforeContractSourcesIsTheSentinel', () => {
    // When
    const rewritten = rewriteBrand(MODULE);
    const [head, tail] = [rewritten.slice(0, rewritten.indexOf('contractSources:')), rewritten.slice(rewritten.indexOf('contractSources:'))];

    // Then: the brand values are gone from the head, the contract spelling and the wire contracts stay
    assert.deepEqual(leftovers(head.replace(/^\s*\/\/.*$|^\s*\*.*$|\/\*\*[\s\S]*?\*\//gm, '')), []);
    assert.ok(head.includes(SENTINEL.productName) && head.includes(SENTINEL.domain));
    assert.ok(tail.includes(`productName: '${brand.contractSources.productName}'`));
    assert.ok(tail.includes(wireContract.problemTypePrefix));
  });

  test('givenModuleWithoutContractSources_whenRewritten_thenThrows', () => {
    assert.throws(() => rewriteBrand('export const brand = {};'), /contractSources/);
  });

  test('givenBuiltTextNamingTheOldBrand_whenScanned_thenReportedExceptInWireContracts', () => {
    // Given
    const text = `<p>${brand.productName} docs</p> ${wireContract.problemTypePrefix}conflict ApiKey ${wireContract.apiKeyRealm}`;

    // When / Then
    assert.deepEqual(leftovers(text), [brand.productName]);
    assert.deepEqual(leftovers(`${wireContract.problemTypePrefix}x ${wireContract.consoleRealm}`), []);
  });

  test('givenHtmlEscapedChallengeRealm_whenScanned_thenTreatedAsTheWireContract', () => {
    // Given: a reference page shows the WWW-Authenticate value HTML-escaped
    const escaped = wireContract.apiKeyRealm.replaceAll('"', '&quot;');

    // When / Then: the realm is a wire contract, the name next to it is not
    assert.deepEqual(leftovers(`always ApiKey ${escaped}`), []);
    assert.deepEqual(leftovers(`always ApiKey ${escaped} for ${brand.productName}`), [brand.productName]);
    assert.deepEqual(leftovers(`always ApiKey ${wireContract.apiKeyRealm.replaceAll('"', '\\"')}`), []);
  });

  test('givenBuiltFiles_whenRead_thenTextUnpackedAndImagesSkipped', () => {
    // Given: an image whose bytes spell the old brand, a compressed Pagefind fragment, a page
    const image = Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]), Buffer.from(brand.productName)]);

    // When / Then: pixels are not text (the publication scanner refuses an image's text chunks)
    assert.equal(builtText('_astro/api-keys.B7x2kQ.png', image), null);
    assert.equal(builtText('pagefind/fragment/en_1.pf_fragment', gzipSync(Buffer.from(brand.productName))), brand.productName);
    assert.equal(builtText('index.html', Buffer.from(`<p>${brand.productName}</p>`)), `<p>${brand.productName}</p>`);
  });

  test('givenOldBrandInsideIdentifiersOrMarkup_whenScanned_thenReported', () => {
    // Given: a bundle's camelCase identifier and an HTML split, next to the protected contracts
    const split = ['Hook', 'Relay'].join('<wbr>');
    const text = `var use${brand.productName}Client=1; <b>${split}</b> ${wireContract.problemTypePrefix}gone`;

    // When / Then
    assert.deepEqual(leftovers(text), [brand.productName, split]);
  });
});
