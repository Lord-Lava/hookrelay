// scripts/rebrand-test.ts: the sentinel rewrite and the old-brand scan of the built output.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { brand } from '../src/config/site.ts';
import { SENTINEL, findings, rewriteBrand } from '../scripts/rebrand-test.ts';

test('givenBrandModule_whenRewritten_thenOnlyTheBrandObjectTakesTheSentinelValues', () => {
  const source = readFileSync(new URL('../src/config/brand.ts', import.meta.url), 'utf8');
  const rewritten = rewriteBrand(source);
  assert.notEqual(rewritten, source);
  assert.equal(rewritten.includes(`productName: '${SENTINEL.productName}'`), true);
  assert.equal(rewritten.includes(`domain: '${SENTINEL.domain}'`), true);
  assert.equal(rewritten.includes(`repository: '${SENTINEL.repository}'`), true);
  assert.equal(rewritten.slice(rewritten.indexOf('} as const;')), source.slice(source.indexOf('} as const;')));
});

test('givenOldBrandInAnySpelling_whenScanned_thenEachIsReported', () => {
  // The spellings are derived from the generated module: no test of the site writes the name itself.
  const words = brand.productName.split(/(?=[A-Z])/);
  const spellings = [brand.productName, words.join(' '), words.join('-').toLowerCase(), `${words.join('').toUpperCase()}_X`];
  for (const text of [...spellings.map((name) => `<p>${name}</p>`), `x="https://${brand.domain}/"`]) {
    assert.equal(findings('/a.html', text).length > 0, true, text);
  }
});

test('givenOldBrandOnlyInsideAContractListing_whenScanned_thenNotReported', () => {
  const html = `<pre data-source="docs/receiving-webhooks.md"><code><span class="line">User-Agent: ${brand.productName}-Webhooks/1</span></code></pre><p>Sentinelbrand</p>`;
  assert.deepEqual(findings('/a.html', html), []);
});
