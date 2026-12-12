// Unit tests of scripts/check-completeness.ts (Section 6.7, DD.1 scope).
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { SIGNATURES_ROUTE, VERIFY_GUIDE_ROUTE, check, codeTexts, contractHeaders } from '../scripts/check-completeness.ts';
import { page, sources } from './support.ts';

const CONTRACT = '## 2. Headers\n\n| Header | Value |\n|---|---|\n| `webhook-id` | id |\n| `webhook-signature` | sig |\n\n## 3. Body\n';

function codeBlock(code: string): string {
  const lines = code.split('\n').map((line) => `<div class="ec-line"><div class="code">${line === '' ? '\n' : line.replaceAll('&', '&#x26;')}</div></div>`);
  return `<pre data-language="js"><code>${lines.join('')}</code></pre>`;
}

function inputs(guide: string, signatures = page('webhook-id and webhook-signature')) {
  return {
    sources: sources({ pages: [{ file: 'x', route: VERIFY_GUIDE_ROUTE }, { file: 'y', route: SIGNATURES_ROUTE }] }),
    pages: { [VERIFY_GUIDE_ROUTE]: guide, [SIGNATURES_ROUTE]: signatures },
    verifySamples: { node: 'a && b\n\nc\n' },
    receiverContract: CONTRACT,
  };
}

describe('completeness', () => {
  test('givenGuideWithEverySampleAndPageNamingEveryHeader_whenChecked_thenPasses', () => {
    assert.deepEqual(check(inputs(page(codeBlock('a && b\n\nc')))), []);
  });

  test('givenMissingSampleLanguage_whenCompletenessChecked_thenFails', () => {
    // Given: the guide shows no sample
    const problems = check(inputs(page('<p>No code</p>')));

    // Then
    assert.ok(problems.some((problem) => problem.includes('does not show the node verify sample')), problems.join('\n'));
  });

  test('givenSampleShownDifferentlyFromTheTestedFile_whenCompletenessChecked_thenFails', () => {
    assert.ok(check(inputs(page(codeBlock('a && b\nc')))).length > 0);
  });

  test('givenHeaderMissingFromSignaturesPage_whenCompletenessChecked_thenFails', () => {
    // When
    const problems = check(inputs(page(codeBlock('a && b\n\nc')), page('only webhook-id')));

    // Then
    assert.ok(problems.some((problem) => problem.includes('delivery header webhook-signature')), problems.join('\n'));
  });

  test('givenPageWithoutDescription_whenCompletenessChecked_thenFails', () => {
    const guide = '<html><head><title>T</title></head><body></body></html>';
    assert.ok(check(inputs(guide)).some((problem) => problem.includes('no meta description')));
  });

  test('givenContractAndCode_whenRead_thenHeadersAndLinesExtracted', () => {
    assert.deepEqual(contractHeaders(CONTRACT), ['webhook-id', 'webhook-signature']);
    assert.deepEqual(codeTexts(codeBlock('x\n\ny')), ['x\n\ny']);
  });
});
