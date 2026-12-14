import assert from 'node:assert/strict';
import { test } from 'node:test';
import { PAIRS, contrast, resolve, themes } from '../scripts/lib-tokens.ts';

test('givenTokenThemes_whenEveryRecordedPairMeasured_thenEachMeetsItsMinimum', () => {
  const all = themes();
  const failures: string[] = [];
  for (const name of ['dark', 'light'] as const) {
    for (const pair of PAIRS) {
      const ratio = contrast(resolve(all[name], pair.fg), resolve(all[name], pair.bg));
      if (ratio < pair.min) failures.push(`${name}: ${pair.fg} on ${pair.bg} = ${ratio.toFixed(2)} < ${pair.min}`);
    }
  }
  assert.deepEqual(failures, []);
});

test('givenLowContrastPair_whenMeasured_thenFallsBelowTextMinimum', () => {
  // The rule the suite relies on: neutral-500 text on the dark page is below 4.5:1.
  assert.ok(contrast('#7f7a6f', '#151412') < 4.5);
  assert.ok(contrast('#f4f2ec', '#151412') > 16);
});
