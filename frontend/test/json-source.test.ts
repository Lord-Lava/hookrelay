import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { formatJsonWithin, parsePreservingNumbers, previewUtf8, utf8Bytes } from '#lib/json-source.ts';

// docs/FRONTEND_PLAN.md F.6 H.3 (number fidelity, R5.5) and design D.14 (the 64 KiB preview): event
// data keeps every number's original digits through parse and format, on the pinned Node.js
// (26.13.0, `.nvmrc`), which supports JSON.parse source text access and JSON.rawJSON.

function roundTrip(text: string): string {
  return JSON.stringify(parsePreservingNumbers(text));
}

// ==================== NUMBER FIDELITY TESTS ====================

describe('number fidelity', () => {
  test('givenPinnedNode_whenSourceTextAccessUsed_thenRuntimeSupportsIt', () => {
    // Given / When: the runtime this suite runs on (CI and the container use Node.js 26.13.0)
    const version = process.versions.node;

    // Then
    assert.equal(typeof (JSON as unknown as { rawJSON?: unknown }).rawJSON, 'function', `Node.js ${version} lacks JSON.rawJSON`);
    assert.equal(roundTrip('[0.10,1E+400,-0]'), '[0.10,1E+400,-0]');
  });

  test('givenNumberWith40Digits_whenParsed_thenSourceTextPreserved', () => {
    // Given
    const amount = '1234567890123456789012345678901234567890';

    // When
    const { text: formatted } = formatJsonWithin(parsePreservingNumbers(`{"amount":${amount},"fraction":0.1234567890123456789012345678901234567890}`));

    // Then
    assert.equal(formatted, `{\n  "amount": ${amount},\n  "fraction": 0.1234567890123456789012345678901234567890\n}`);
    assert.notEqual(String(Number(amount)), amount, 'a plain number would have lost digits');
  });

  test('givenExponentLiteral_whenParsedAndStringified_thenExactDigitsUnquoted', () => {
    // Given / When
    const { text: formatted } = formatJsonWithin(parsePreservingNumbers('{"big":1E+400,"small":2.5e-7}'));

    // Then: the literal itself, not Infinity, null or a quoted string
    assert.equal(formatted, '{\n  "big": 1E+400,\n  "small": 2.5e-7\n}');
  });

  test('givenTrailingZero_whenParsedAndStringified_thenKept', () => {
    // Given / When / Then
    assert.equal(roundTrip('{"amount":1499.10,"rate":0.10}'), '{"amount":1499.10,"rate":0.10}');
  });

  test('givenNegativeZero_whenParsedAndStringified_thenKept', () => {
    // Given / When / Then
    assert.equal(roundTrip('{"balance":-0,"delta":-0.0}'), '{"balance":-0,"delta":-0.0}');
  });

  test('givenNestedArrays_whenParsed_thenStructurePreserved', () => {
    // Given
    const text = '{"matrix":[[1,2.50],[[-0],[]],{"deep":[1E+2,{"x":null}]}],"flag":true,"text":"1.0"}';

    // When
    const value = parsePreservingNumbers(text);

    // Then: arrays stay arrays, strings stay strings, every number keeps its literal
    assert.equal(JSON.stringify(value), text);
    const matrix = (value as { matrix: unknown[] }).matrix;
    assert.ok(Array.isArray(matrix) && Array.isArray(matrix[0]) && Array.isArray(matrix[1]));
    assert.equal((value as { text: unknown }).text, '1.0');
  });

  test('givenObjectWithProtoMember_whenParsedAndFormatted_thenMemberShownAndPrototypeUntouched', () => {
    // Given: a member named __proto__ is data like any other
    const text = '{"__proto__":{"polluted":1},"a":1}';

    // When
    const value = parsePreservingNumbers(text) as Record<string, unknown>;

    // Then
    assert.equal(JSON.stringify(value), text);
    assert.equal(Object.getPrototypeOf(value), Object.prototype);
    assert.equal(({} as Record<string, unknown>)['polluted'], undefined);
  });

  test('givenMalformedText_whenParsed_thenSyntaxError', () => {
    // Given / When / Then
    assert.throws(() => parsePreservingNumbers('{"a":01}'), SyntaxError);
  });
});

// ==================== PREVIEW TESTS ====================

describe('64 KiB preview', () => {
  test('givenTextWithinLimit_whenPreviewed_thenWholeText', () => {
    // Given / When
    const preview = previewUtf8('{"a":"é"}', 64 * 1024);

    // Then
    assert.deepEqual(preview, { preview: '{"a":"é"}', truncated: false, totalBytes: 10 });
  });

  test('givenTextOverLimit_whenPreviewed_thenCutAtCodePointBoundary', () => {
    // Given: 3 one-byte characters, then a 4-byte emoji that would cross a 5-byte limit
    const text = 'abc🚀def';

    // When
    const preview = previewUtf8(text, 5);

    // Then: the emoji is not split into a lone surrogate
    assert.deepEqual(preview, { preview: 'abc', truncated: true, totalBytes: 10 });
  });

  test('givenTextOf65KiB_whenPreviewed_thenFirst64KiBShown', () => {
    // Given
    const text = 'x'.repeat(65 * 1024);

    // When
    const preview = previewUtf8(text, 64 * 1024);

    // Then
    assert.equal(preview.preview.length, 64 * 1024);
    assert.equal(preview.truncated, true);
    assert.equal(preview.totalBytes, 65 * 1024);
  });
});

// ==================== FORMAT BUDGET TESTS ====================

describe('formatting within a budget', () => {
  const shapes: ReadonlyArray<readonly [name: string, text: string]> = [
    ['givenNestedObjectsAndArrays_whenFormatted_thenSameTextAsJsonStringify', '{"a":[1,[2,[]],{}],"b":{"c":{"d":[{"e":null}]}},"f":true,"g":"x"}'],
    ['givenProtoKeyAndEscapes_whenFormatted_thenSameTextAsJsonStringify', '{"__proto__":{"x":1},"quote":"\\"<b>\\"","line":"a\\nb","emoji":"🚀","lone":"\\ud800"}'],
    ['givenTopLevelArrayOfRawNumbers_whenFormatted_thenSameTextAsJsonStringify', '[0.10,1E+400,-0,1234567890123456789012345678901234567890]'],
  ];
  for (const [name, text] of shapes) {
    test(name, () => {
      // Given
      const value = parsePreservingNumbers(text);

      // When
      const formatted = formatJsonWithin(value);

      // Then
      assert.deepEqual(formatted, { text: JSON.stringify(value, null, 2), indented: true });
    });
  }

  test('givenTextOfExactlyTheBudget_whenFormatted_thenIndented', () => {
    // Given: the indented text's own UTF-8 length as the budget
    const value = parsePreservingNumbers('{"a":[1,2],"é":"🚀"}');
    const budget = utf8Bytes(JSON.stringify(value, null, 2));

    // When / Then: at the budget it is indented; one byte less and it is compact
    assert.equal(formatJsonWithin(value, budget).indented, true);
    assert.deepEqual(formatJsonWithin(value, budget - 1), { text: '{"a":[1,2],"é":"🚀"}', indented: false });
  });

  test('givenDeeplyNestedPayload_whenFormatted_thenCompactSourceWithEveryDigit', () => {
    // Given: 256 KiB of compact JSON nested 500 deep, whose indented form is about 131 MB
    const leaves = Array.from({ length: 128 * 1024 }, (_, index) => (index === 0 ? '0.10' : '1')).join(',');
    const text = `{"a":${'['.repeat(499)}${leaves}${']'.repeat(499)}}`;

    // When
    const formatted = formatJsonWithin(parsePreservingNumbers(text));

    // Then: the compact text, which keeps 0.10, never more than the source
    assert.equal(formatted.indented, false);
    assert.equal(formatted.text, text);
  });
});
