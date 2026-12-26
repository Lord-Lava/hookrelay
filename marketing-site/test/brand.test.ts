// The rebrand seam (decision MW-Q04, review finding R10): the product name and domain are written
// only in src/config/brand.ts, which scripts/build-brand.py generates from brand/brand.json, so a
// rebrand is one change to the registry.
import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { brand } from '../src/config/site.ts';

const SITE = new URL('..', import.meta.url).pathname;
const SCANNED = ['src', 'public', 'scripts', 'e2e', 'tools', 'legal'];

test('givenSiteSources_whenSearchedForTheBrand_thenOnlyTheGeneratedModuleNamesIt', () => {
  const pattern = new RegExp([brand.productName, brand.domain].map((value) => value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).join('|'), 'i');
  const found: string[] = [];
  for (const directory of SCANNED) {
    // Dirent types come from the directory listing itself, so no separate stat precedes the read.
    for (const entry of readdirSync(path.join(SITE, directory), { recursive: true, withFileTypes: true })) {
      if (!entry.isFile() || /\.(?:woff2|png)$/.test(entry.name)) continue;
      const full = path.join(entry.parentPath, entry.name);
      if (pattern.test(readFileSync(full, 'utf8'))) found.push(path.relative(SITE, full).split(path.sep).join('/'));
    }
  }
  assert.deepEqual(found, ['src/config/brand.ts']);
});
