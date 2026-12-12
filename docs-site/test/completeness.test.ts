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

  // ==================== MARKUP TESTS ====================

  test('givenEncodedMarkupInCode_whenRead_thenDecodedAfterTheTagsAreRemoved', () => {
    // Given: code that shows a tag, encoded as the build encodes it (a numeric and a named
    // reference), inside highlighting spans; written directly, not through codeBlock()
    const html = '<pre data-language="html"><code><div class="ec-line"><div class="code">'
      + '<span style="--0:#f00">&#x3C;script&gt;</span>alert(1)<span>&lt;/script&gt;</span></div></div></code></pre>';

    // When / Then: the code text is kept, the spans are gone
    assert.deepEqual(codeTexts(html), ['<script>alert(1)</script>']);
  });

  test('givenAnEncodedAmpersandBeforeAReferenceName_whenRead_thenDecodedOnce', () => {
    // Given: code whose text is literally "&lt;b&gt;" (its ampersands encoded once)
    const html = '<pre><code><div class="ec-line"><div class="code">&#x26;lt;b&#x26;gt;</div></div></code></pre>';

    // When / Then: one pass decodes "&#x26;" to "&" and leaves the rest as text
    assert.deepEqual(codeTexts(html), ['&lt;b&gt;']);
  });

  test('givenNestedOrUnclosedTagInCode_whenRead_thenFailsInsteadOfLeavingATag', () => {
    for (const code of ['<scr<script>ipt>alert(1)', 'x <script', 'a < b']) {
      // When / Then: malformed markup is reported, never misread
      assert.throws(() => codeTexts(codeBlock(code)), /malformed markup/, code);
    }
  });

  test('givenAnElementWithoutItsEndTagInCode_whenRead_thenItsTextIsKept', () => {
    // Given: a span that is never closed, which a scanner (not a parser) reads as text after a tag
    // When / Then
    assert.deepEqual(codeTexts(codeBlock('<span title="x">y')), ['y']);
  });

  test('givenMalformedMarkupOnAPage_whenCompletenessChecked_thenTheProblemNamesThePage', () => {
    // Given: a verification guide and a signatures page that the scanner cannot read
    const malformed = page('<pre><code>x <script</code></pre>');

    // When
    const problems = check(inputs(malformed, page('webhook-id <scr<script>ipt>')));

    // Then: one problem per page, each with its route; no exception escapes
    assert.ok(problems.some((problem) => problem.startsWith(`completeness: ${VERIFY_GUIDE_ROUTE}: malformed markup`)), problems.join('\n'));
    assert.ok(problems.some((problem) => problem.startsWith(`completeness: ${SIGNATURES_ROUTE}: malformed markup`)), problems.join('\n'));
  });
});
