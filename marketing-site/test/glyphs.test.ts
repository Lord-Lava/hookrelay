// scripts/check-glyphs.ts: every character shown has a glyph in the face that sets it.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { glyphProblems, MONO, parseCoverage, SANS } from '../scripts/check-glyphs.ts';

const coverage = parseCoverage(`# test\n${SANS} U+0020-007E,U+00B1\n${MONO} U+0020-007E\n`);

test('givenCoverageLines_whenParsed_thenRangesAndSinglePointsExpand', () => {
  assert.equal(coverage.get(SANS)?.has(0x41), true);
  assert.equal(coverage.get(SANS)?.has(0xb1), true);
  assert.equal(coverage.get(SANS)?.has(0x2248), false);
});

test('givenCharacterOutsideTheSansSubset_whenChecked_thenFails', () => {
  assert.equal(glyphProblems({ '/a.html': '<p>About ≈ 17.6 hours</p>' }, coverage).length, 1);
});

test('givenCharacterOutsideTheMonoSubsetInCode_whenChecked_thenFails', () => {
  assert.equal(glyphProblems({ '/a.html': '<p>Within ± 50</p><pre data-source="x"><code>a ± b</code></pre>' }, coverage).length, 1);
});

test('givenCommittedCoverage_whenRead_thenBothSubsetsMapTheScheduleOperators', () => {
  const committed = parseCoverage(readFileSync(new URL('../tools/fonts/coverage.txt', import.meta.url), 'utf8'));
  for (const file of [SANS, MONO]) {
    for (const point of [0x2248, 0x2264, 0x2265, 0xb1, 0xd7]) assert.equal(committed.get(file)?.has(point), true, `${file} U+${point.toString(16)}`);
  }
});
