// Visible-text extraction of built pages (scripts/lib/text.ts), shared by the copy, forbidden-phrase,
// programme and code gates.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { codeBlocks, coveredByRegistry, visibleBlocks } from '../scripts/lib/text.ts';

test('givenPageWithInlineMarkupAttributesAndCode_whenExtracted_thenBlocksJoinInlineTextAndCodeIsSeparate', () => {
  const html = '<html><head><title>Home | X</title><meta name="description" content="Desc here"><meta name="viewport" content="width=device-width">'
    + '<script src="/a.js"></script></head><body><p>Hello <b>world</b> again</p><pre><code>curl --data x</code></pre>'
    + '<button aria-label="Copy: Send an event">Copy</button><svg><desc>Figure words</desc><text>200</text></svg></body></html>';
  assert.deepEqual(visibleBlocks(html).map((block) => block.text).sort(),
    ['200', 'Copy', 'Copy: Send an event', 'Desc here', 'Figure words', 'Hello world again', 'Home | X'].sort());
  assert.deepEqual(codeBlocks(html).map((block) => [block.text, block.inline]), [['curl --data x', false]]);
});

test('givenEntitiesAndSpans_whenExtracted_thenDecodedAndSpansRecorded', () => {
  const [block] = visibleBlocks('<p><span data-programme="a">Private beta &middot; Access</span> and &amp; <span data-claim="c">more</span></p>');
  assert.equal(block?.text, 'Private beta · Access and & more');
  assert.deepEqual(block?.spans, [{ kind: 'programme', id: 'a', text: 'Private beta · Access' }, { kind: 'claim', id: 'c', text: 'more' }]);
});

test('givenNestedBlocks_whenExtracted_thenEachBlockKeepsOnlyItsOwnText', () => {
  assert.deepEqual(visibleBlocks('<ul><li>One</li><li>Two <a href="/">link</a></li></ul>').map((block) => block.text), ['One', 'Two link']);
});

test('givenRegistry_whenCoverageChecked_thenWholeEntriesAndPunctuationOnlyCover', () => {
  const registry = ['Copy', 'Send an event', 'A'];
  assert.equal(coveredByRegistry('Copy: Send an event', registry), true);
  assert.equal(coveredByRegistry('Send an', registry), false);
  assert.equal(coveredByRegistry('Accept', registry), false);
});

test('givenAttributeValueWithGreaterThan_whenParsed_thenTagEndsAfterTheQuotedValue', () => {
  const html = '<pre data-source="a.sh" data-copy="if (a >= 0) { b => c }"><code>x</code></pre><p>After</p>';
  const [code] = codeBlocks(html);
  assert.equal(code?.source, 'a.sh');
  assert.equal(code?.text, 'x');
  assert.deepEqual(visibleBlocks(html).map((block) => block.text), ['After']);
});
