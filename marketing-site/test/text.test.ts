// Visible-text extraction of built pages (scripts/lib/text.ts), shared by the copy, forbidden-phrase
// and programme checks.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { visibleFragments } from '../scripts/lib/text.ts';

test('givenPageWithCodeAndScript_whenExtracted_thenOnlyVisibleProseAndLabelsRemain', () => {
  const html = '<html><head><title>Home | X</title><meta name="description" content="Desc here"><script src="/a.js"></script></head>'
    + '<body><p>Hello <b>world</b></p><pre><code>curl --data x</code></pre><code>whsec_x</code>'
    + '<button aria-label="Copy: Send an event">Copy</button><svg><desc>Figure words</desc><text>200</text></svg></body></html>';
  const texts = visibleFragments(html).map((fragment) => fragment.text);
  assert.deepEqual(texts.sort(), ['Copy', 'Copy', 'Desc here', 'Figure words', 'Hello', 'Home', 'Send an event', 'X', 'world', '200'].sort());
});

test('givenEntitiesAndProgrammeSpan_whenExtracted_thenDecodedAndMarked', () => {
  const fragments = visibleFragments('<p><span data-programme="a">Private beta &middot; Access</span> and &amp; more</p>');
  assert.deepEqual(fragments.map((fragment) => [fragment.text, fragment.programme]), [['Private beta · Access', 'a'], ['and & more', null]]);
});
