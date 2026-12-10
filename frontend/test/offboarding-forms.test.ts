import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { javaStrip, parseTypedConfirmation } from '#server/offboarding-forms.ts';

// The typed confirmations' parsing (docs/FRONTEND_PLAN.md F.7 O; CodeRabbit on #71): javaStrip
// removes exactly what Java's String.strip() removes, in one linear scan, and a text longer than the
// field is refused before any stripping. The previous regular expression took 0.7 s for 40,000
// inner spaces in the pinned Node.js image (2.2 s in the reviewer's measurement) and 16 s for 200,000;
// a test timeout cannot stop synchronous code, so the long inputs assert a generous bound of 2 s on
// their elapsed time instead, which the linear scan meets by three orders of magnitude.

const GENEROUS_BOUND_MS = 2_000;

/** `run`'s result and how long it took, in milliseconds. */
function timed<T>(run: () => T): [T, number] {
  const started = performance.now();
  const result = run();
  return [result, performance.now() - started];
}

function form(confirmation: string): FormData {
  const data = new FormData();
  data.set('confirmation', confirmation);
  return data;
}

// ==================== STRIP TESTS ====================

describe('javaStrip', () => {
  test('givenEveryJavaWhitespaceAtBothEnds_whenStripped_thenOnlyTheInnerTextRemains', () => {
    // Given: Character.isWhitespace: U+0009..U+000D, U+001C..U+0020, U+1680, U+2000..U+2006,
    // U+2008..U+200A, U+2028, U+2029, U+205F and U+3000
    const ends = '\t\n\u000B\f\r\u001C\u001D\u001E\u001F \u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2008\u2009\u200A\u2028\u2029\u205F\u3000';

    // When / Then: inner white space is kept
    assert.equal(javaStrip(`${ends}Acme \t Payments${ends}`), 'Acme \t Payments');
  });

  test('givenNoBreakSpacesAndByteOrderMarkAtTheEnds_whenStripped_thenKeptAsJavaKeepsThem', () => {
    // When / Then
    assert.equal(javaStrip('\u00A0Acme\u2007'), '\u00A0Acme\u2007');
    assert.equal(javaStrip('Acme\u202F'), 'Acme\u202F');
    assert.equal(javaStrip('\uFEFFAcme'), '\uFEFFAcme');
  });

  test('givenOnlyWhiteSpaceOrNothing_whenStripped_thenEmpty', () => {
    // When / Then
    assert.equal(javaStrip(' \t\u3000 '), '');
    assert.equal(javaStrip(''), '');
  });

  test('givenLongInnerRunOfSpaces_whenStripped_thenUnchangedWithinAGenerousBound', () => {
    // Given: 200,000 spaces between two letters, the quadratic case of the previous expression
    const text = `x${' '.repeat(200_000)}x`;

    // When
    const [stripped, elapsed] = timed(() => javaStrip(text));

    // Then
    assert.equal(stripped, text);
    assert.ok(elapsed < GENEROUS_BOUND_MS, `javaStrip took ${Math.round(elapsed)} ms for 200,000 inner spaces`);
  });
});

// ==================== CONFIRMATION LENGTH TESTS ====================

describe('typed confirmation length', () => {
  test('givenFortyThousandSpacesAroundThePhrase_whenParsed_thenRefusedBeforeStripping', () => {
    // Given: a text that fits under Caddy's 1 MB body limit, far over the field's 240 units
    const typed = `x${' '.repeat(40_000)}delete my account`;

    // When
    const [parsed, elapsed] = timed(() => parseTypedConfirmation(form(typed), 'delete my account'));

    // Then: the field error, and the text kept to what the field takes
    assert.equal(parsed.ok, false);
    assert.deepEqual(parsed.ok ? null : parsed.state.fieldErrors, { confirmation: 'Type the text exactly as shown.' });
    assert.equal(parsed.ok ? 0 : (parsed.state.values?.['confirmation'] ?? '').length, 240);
    assert.ok(elapsed < GENEROUS_BOUND_MS, `the parse took ${Math.round(elapsed)} ms`);
  });

  test('givenPhraseWithinTheFieldLength_whenParsed_thenAcceptedAsTyped', () => {
    // When / Then
    assert.deepEqual(parseTypedConfirmation(form(' delete my account\u3000'), 'delete my account'), { ok: true, value: ' delete my account\u3000' });
  });
});
