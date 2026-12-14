// The rebrand seam (decision MW-Q04, review finding R10): the product name and domain are written
// only in src/config/site.ts, so a rebrand is one change there (and MW.1's brand/brand.json later).
import assert from 'node:assert/strict';
import { readdirSync, readFileSync, statSync } from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { brand } from '../src/config/site.ts';

const SITE = new URL('..', import.meta.url).pathname;
const SCANNED = ['src', 'public', 'scripts', 'e2e', 'tools', 'legal'];

test('givenSiteSources_whenSearchedForTheBrand_thenOnlyTheSiteConfigNamesIt', () => {
  const pattern = new RegExp([brand.productName, brand.domain].map((value) => value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).join('|'), 'i');
  const found: string[] = [];
  for (const directory of SCANNED) {
    for (const file of readdirSync(path.join(SITE, directory), { recursive: true }) as string[]) {
      const full = path.join(SITE, directory, file);
      if (/\.(?:woff2|png)$/.test(file)) continue;
      if (statSync(full).isFile() && pattern.test(readFileSync(full, 'utf8'))) found.push(`${directory}/${file}`);
    }
  }
  assert.deepEqual(found, ['src/config/site.ts']);
});
