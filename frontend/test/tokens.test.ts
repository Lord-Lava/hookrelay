import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { describe, test } from 'node:test';

// src/styles/tokens.css is section C.1 of docs/design/dashboard.md exactly, and every contrast row
// of section C.3 holds for the token values it names (WCAG 2.x relative luminance, section C.5).

const tokensCss = readFileSync(new URL('../src/styles/tokens.css', import.meta.url), 'utf8');
const designDocument = readFileSync(new URL('../../docs/design/dashboard.md', import.meta.url), 'utf8');

function luminance(hex: string): number {
  const channel = (offset: number): number => {
    const value = Number.parseInt(hex.slice(offset, offset + 2), 16) / 255;
    return value <= 0.04045 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4;
  };
  return 0.2126 * channel(1) + 0.7152 * channel(3) + 0.0722 * channel(5);
}

function contrast(first: string, second: string): number {
  const [high, low] = [luminance(first), luminance(second)].sort((a, b) => b - a) as [number, number];
  return (high + 0.05) / (low + 0.05);
}

/** The hex value of a palette token, `gray-900` or `white` (gray-0). */
function tokenHex(name: string): string {
  const token = name === 'white' ? 'gray-0' : name;
  const match = new RegExp(`--hr-${token}:\\s*(#[0-9a-fA-F]{6});`).exec(tokensCss);
  assert.ok(match, `no palette token --hr-${token} in tokens.css`);
  return (match[1] ?? '').toLowerCase();
}

// ==================== TOKEN TESTS ====================

describe('design tokens', () => {
  test('givenDesignDocument_whenTokensBlockExtracted_thenEqualsTokensCss', () => {
    // Given
    const section = designDocument.slice(designDocument.indexOf('### C.1 `tokens.css`'));
    const block = /```css\n([\s\S]*?)```/.exec(section)?.[1];

    // When / Then
    assert.ok(block, 'no css block in section C.1');
    assert.equal(tokensCss, block);
  });

  test('givenContrastTable_whenRecomputedFromTokens_thenEveryRowHoldsAndMeetsItsRequirement', () => {
    // Given: the rows of section C.3, | # | kind | use | `fg` | `bg` | ratio:1 | required:1 |
    const rows = [...designDocument.matchAll(/^\| (\d+) \| (text|non-text) \| [^|]+ \| `([a-z0-9-]+)` \| `([a-z0-9-]+)` \| ([\d.]+):1 \| ([\d.]+):1 \|$/gm)];

    // When
    const results = rows.map((row) => ({
      row: row[1],
      computed: contrast(tokenHex(row[3] ?? ''), tokenHex(row[4] ?? '')),
      stated: Number(row[5]),
      required: Number(row[6]),
    }));

    // Then
    assert.equal(results.length, 61);
    for (const result of results) {
      assert.ok(Math.abs(result.computed - result.stated) < 0.006, `row ${result.row}: ${result.computed.toFixed(3)} is not ${result.stated}`);
      assert.ok(result.computed >= result.required, `row ${result.row} is below ${result.required}:1`);
    }
  });
});
