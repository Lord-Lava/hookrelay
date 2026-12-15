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

test('givenStyles_whenEveryForegroundTokenListed_thenEachHasARecordedPair', async () => {
  const { readdirSync, readFileSync } = await import('node:fs');
  const path = await import('node:path');
  const root = new URL('../src/', import.meta.url).pathname;
  const files = (readdirSync(root, { recursive: true }) as string[]).filter((file) => /\.(?:css|astro)$/.test(file));
  const used = new Set<string>();
  for (const file of files) {
    for (const match of readFileSync(path.join(root, file), 'utf8').matchAll(/var\(--hr-color-((?:text|code|status)-[a-z-]+)\)/g)) used.add(match[1]!);
  }
  const recorded = new Set(PAIRS.flatMap((pair) => [pair.fg, pair.bg]));
  assert.deepEqual([...used].filter((token) => !recorded.has(token)).sort(), []);
});
