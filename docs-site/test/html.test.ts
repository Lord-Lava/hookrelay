// Unit tests of scripts/lib/html.ts, the markup scanner of the completeness and claims checks.
// Red first: nested and unclosed tags must fail, and no output may hold a "<".
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { MalformedMarkupError, decodeEntities, stripMarkup } from '../scripts/lib/html.ts';
import { htmlText, readBuilt } from '../scripts/check-claims.ts';
import { tree } from './support.ts';

// U+0130 (capital I with dot above) lower-cases to two code units, so lower-casing a whole page
// shifts every later offset.
const DOTTED_CAPITAL_I = '\u0130';

describe('markup scanner', () => {
  // ==================== WELL-FORMED MARKUP ====================

  test('givenTagsCommentsAndQuotedAttributes_whenStripped_thenOnlyTextRemains', () => {
    // Given
    const html = '<!doctype html><p class="a">one</p><!-- a > b --><span title="x>y" data-q=\'"\'>two</span>';

    // When / Then
    assert.equal(stripMarkup(html), 'onetwo');
    assert.equal(stripMarkup(html, (name) => `[${name}]`), '[p]one[p][span]two[span]');
  });

  test('givenScriptAndStyleElements_whenStripped_thenRemovedWithTheirContent', () => {
    // Given: raw text that holds "<" and a closing tag in another case
    const html = '<p>a</p><script type="module">if (x < y) { z(); }</SCRIPT><style>p > a { }</style><p>b</p>';

    // When / Then
    assert.equal(stripMarkup(html), 'ab');
    assert.equal(htmlText(html).replace(/\s+/g, ' ').trim(), 'a b');
  });

  test('givenEncodedMarkup_whenStrippedThenDecoded_thenTheCodeTextSurvives', () => {
    assert.equal(htmlText('<code>&#x3C;script&gt;x&lt;/script&gt;</code>').trim(), '<script>x</script>');
  });

  test('givenTextWhoseLowerCaseIsLonger_whenRawTextElementsFollow_thenOffsetsStayRight', () => {
    // Given: characters before a raw-text element whose lower case has more code units
    const style = `${DOTTED_CAPITAL_I.repeat(7)}<style>p { color: red }</style>after`;
    const script = `${DOTTED_CAPITAL_I.repeat(8)}<script>if (a < b) {}</script>after`;

    // When / Then: well-formed, so no exception, and the raw text is gone
    assert.equal(stripMarkup(style), `${DOTTED_CAPITAL_I.repeat(7)}after`);
    assert.equal(stripMarkup(script), `${DOTTED_CAPITAL_I.repeat(8)}after`);
  });

  test('givenALongerNameAfterTheEndTagPrefix_whenStripped_thenTheScriptDoesNotEndThere', () => {
    // Given: "</scriptx" is not an end tag of the script, so its text must not leak
    const html = '<script>var a = "</scriptx>";leaked();</script>shown';

    // When / Then
    assert.equal(stripMarkup(html), 'shown');
    assert.throws(() => stripMarkup('<script>a</scriptx>b'), /an unclosed script element/);
  });

  test('givenSelfClosingSyntaxOnAScript_whenStripped_thenItsTextIsStillRawText', () => {
    // Given: "/>" does not close a script element in HTML
    // When / Then
    assert.equal(stripMarkup('<script/>alert(1)</script>after'), 'after');
  });

  // ==================== CHARACTER REFERENCES ====================

  test('givenReferences_whenDecoded_thenOnePassDecodesNumericAndNamedAlike', () => {
    assert.equal(decodeEntities('&#x3C;&#60;&lt;&LT;&gt;&quot;&#39;&apos;&amp;&nbsp;'), '<<<<>"\'\'&\u00a0');
    // A decoded "&" never starts a second reference
    assert.equal(decodeEntities('&#x26;lt;b&#x26;gt;'), '&lt;b&gt;');
    assert.equal(decodeEntities('&amp;lt;'), '&lt;');
    // Unknown names and invalid code points stay as written
    assert.equal(decodeEntities('&unknown; &#0; &#xD800; &#x110000; &#9999999;'), '&unknown; &#0; &#xD800; &#x110000; &#9999999;');
    // Names an object inherits are unknown names too
    assert.equal(decodeEntities('&constructor; &toString; &valueOf; &hasOwnProperty;'), '&constructor; &toString; &valueOf; &hasOwnProperty;');
  });

  // ==================== MALFORMED MARKUP ====================

  test('givenNestedOrUnclosedMarkup_whenStripped_thenThrows', () => {
    const cases: [string, RegExp][] = [
      ['<scr<script>ipt>alert(1)</script>', /a "<" inside a tag/],
      ['<<script>script>alert(1)', /a "<" inside a tag/],
      ['text <script', /an unclosed tag/],
      ['text <', /an unclosed tag/],
      ['a < b >', /a "<" that opens no tag/],
      ['<p title="unterminated>x</p>', /an unclosed tag/],
      ['<!-- never closed', /an unclosed comment/],
      ['<script>alert(1)', /an unclosed script element/],
      ['<style>p {}', /an unclosed style element/],
    ];
    for (const [html, reason] of cases) {
      // When / Then
      assert.throws(() => stripMarkup(html), (error: unknown) => error instanceof MalformedMarkupError && reason.test(error.message), html);
      assert.throws(() => htmlText(html), MalformedMarkupError, html);
    }
  });

  test('givenMalformedBuiltPage_whenClaimsReadTheBuild_thenTheProblemNamesThePage', () => {
    // Given: a build with one readable and one malformed page (tree() removes the directory afterwards)
    const dist = tree({ 'good.html': '<p>fine</p>', 'bad.html': '<p>x <script</p>' });

    // When
    const { built, unreadable } = readBuilt(dist);

    // Then
    assert.deepEqual(Object.keys(built), ['good.html']);
    assert.equal(unreadable.length, 1);
    assert.match(unreadable[0]!, /^claims: bad\.html: malformed markup at offset 5: a "<" inside a tag/);
  });

  test('givenAnyInput_whenStripped_thenTheResultHoldsNoAngleBracketOrTheScanThrows', () => {
    // Given: tricky inputs, well-formed and not
    const inputs = ['<a><b>', '<<>>', '<a href="<">x</a>', '<sCrIpT>x</sCrIpT>y', '<<a>script>', '<a/><br/>z',
      '<script/>after', '</>', '<!>', '<?xml?>t', '<-->', '<!---->q'];
    for (const html of inputs) {
      // When
      let text: string | undefined;
      try {
        text = stripMarkup(html);
      } catch (error) {
        assert.ok(error instanceof MalformedMarkupError, html);
      }

      // Then
      if (text !== undefined) assert.ok(!text.includes('<'), `${html} -> ${text}`);
    }
  });
});
