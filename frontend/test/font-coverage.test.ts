import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { test } from 'node:test';

// The typefaces are Latin and Latin Extended subsets (brand/tools/fonts/unicode-ranges.txt). The
// dashboard's own interface copy must stay inside the sans subset, so no label falls back to a
// system face glyph by glyph; brand/assets/fonts/coverage.txt lists the code points each built file
// maps. Text the dashboard only displays (organization and project names, event types, payloads) is
// the customer's and may use any script: the font stacks end in the system faces, which draw it
// (the local fallback faces are limited to the subsets' ranges, so they skip it; font-checksum.test.ts).

const SOURCE = new URL('../src/', import.meta.url);
const coverage = readFileSync(new URL('../../brand/assets/fonts/coverage.txt', import.meta.url), 'utf8');

function codePoints(file: string): Set<number> {
  const line = coverage.split('\n').find((entry) => entry.startsWith(`${file} `));
  assert.ok(line, `no coverage line for ${file}`);
  const points = new Set<number>();
  for (const range of line.slice(file.length + 1).split(',')) {
    const [first, last] = range.replace(/U\+/g, '').split('-').map((hex) => Number.parseInt(hex, 16)) as [number, number | undefined];
    for (let point = first; point <= (last ?? first); point += 1) points.add(point);
  }
  return points;
}

/** The source without its comments (block comments, and line comments that are not part of a URL). */
function withoutComments(text: string): string {
  return text.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:'"`])\/\/.*$/gm, '$1');
}

// ==================== FONT COVERAGE TESTS ====================

test('givenInterfaceCopy_whenItsCharactersChecked_thenEveryOneInTheSansSubset', () => {
  // Given
  const sans = codePoints('atkinson-hyperlegible-next-latin-wght.woff2');
  const files = readdirSync(SOURCE, { recursive: true, encoding: 'utf8' }).filter((file) => /\.(tsx|ts)$/.test(file) && !file.endsWith('.gen.ts'));

  // When: every character outside printable ASCII in the source, comments removed
  const outside = files.flatMap((file) =>
    [...new Set(withoutComments(readFileSync(new URL(file, SOURCE), 'utf8')))]
      .filter((character) => (character.codePointAt(0) ?? 0) > 0x7e && !sans.has(character.codePointAt(0) ?? 0))
      .map((character) => `${file}: U+${(character.codePointAt(0) ?? 0).toString(16).toUpperCase().padStart(4, '0')}`),
  );

  // Then
  assert.deepEqual(outside, []);
});

test('givenSubsets_whenCoverageRead_thenBothCoverPrintableAsciiAndTheDashboardsPunctuation', () => {
  // Given: the ellipsis, middle dot, apostrophe, multiplication and minus signs the copy uses
  const required = [...Array.from({ length: 0x7e - 0x20 + 1 }, (_, index) => 0x20 + index), 0x2026, 0x00b7, 0x2019, 0x00d7, 0x2212];

  for (const file of ['atkinson-hyperlegible-next-latin-wght.woff2', 'jetbrains-mono-latin-wght.woff2']) {
    // When
    const points = codePoints(file);

    // Then
    assert.deepEqual(required.filter((point) => !points.has(point)), [], file);
  }
});
