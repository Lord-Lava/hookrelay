// scripts/rebrand-test.ts: the sentinel rewrite and the old-brand scan of the built output.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { SENTINEL, findings, rewriteBrand } from '../scripts/rebrand-test.ts';

test('givenSiteConfig_whenRewritten_thenOnlyTheBrandObjectTakesTheSentinelValues', () => {
  const source = readFileSync(new URL('../src/config/site.ts', import.meta.url), 'utf8');
  const rewritten = rewriteBrand(source);
  assert.notEqual(rewritten, source);
  assert.equal(rewritten.includes(`productName: '${SENTINEL.productName}'`), true);
  assert.equal(rewritten.includes(`domain: '${SENTINEL.domain}'`), true);
  assert.equal(rewritten.slice(rewritten.indexOf('} as const;')), source.slice(source.indexOf('} as const;')));
});

test('givenOldBrandInAnySpelling_whenScanned_thenEachIsReported', () => {
  for (const text of ['<p>HookRelay</p>', '<p>Hook Relay</p>', '<p>hook-relay</p>', 'x="https://hook-relay.dev/"', 'HOOKRELAY_X']) {
    assert.equal(findings('/a.html', text).length > 0, true, text);
  }
});

test('givenOldBrandOnlyInsideAContractListing_whenScanned_thenNotReported', () => {
  const html = '<pre data-source="docs/receiving-webhooks.md"><code><span class="line">User-Agent: HookRelay-Webhooks/1</span></code></pre><p>Sentinelbrand</p>';
  assert.deepEqual(findings('/a.html', html), []);
});
