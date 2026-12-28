// SEC-12: the Worker bundle holds no npm module. Every import of worker/src resolves to a file of
// worker/src or to the site's configuration, its generated brand module and its lists of countries and end dates; a bare specifier (a package), node:* or a file outside
// those fails. The integration suite also measures the bundle Wrangler builds (at most 50 KB, no
// node_modules input): `givenWorkerBundle_whenBuilt_thenNoNpmModuleAndUnder50KB`.
import assert from 'node:assert/strict';
import { readdirSync, readFileSync, statSync } from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';

const SRC = path.resolve(import.meta.dirname, '..', 'src');
const ALLOWED_OUTSIDE = ['site.ts', 'brand.ts', 'waitlist-countries.ts', 'waitlist-countries.json', 'waitlist-end.ts', 'waitlist-end.json'].map((name) => path.resolve(SRC, '..', '..', 'src', 'config', name));

function files(directory: string): string[] {
  return readdirSync(directory).flatMap((name) => {
    const full = path.join(directory, name);
    return statSync(full).isDirectory() ? files(full) : full.endsWith('.ts') ? [full] : [];
  });
}

export function importProblems(file: string, text: string): string[] {
  const problems: string[] = [];
  for (const match of text.matchAll(/\b(?:import|export)\b[^'"]*?\bfrom\s*['"]([^'"]+)['"]|\bimport\s*\(\s*['"]([^'"]+)['"]\s*\)|^\s*import\s+['"]([^'"]+)['"]/gm)) {
    const specifier = match[1] ?? match[2] ?? match[3]!;
    if (!specifier.startsWith('.')) {
      problems.push(`${path.relative(SRC, file)}: imports "${specifier}", not a file of the Worker`);
      continue;
    }
    const target = path.resolve(path.dirname(file), specifier);
    if (!target.startsWith(SRC + path.sep) && !ALLOWED_OUTSIDE.includes(target)) problems.push(`${path.relative(SRC, file)}: imports ${specifier} from outside worker/src`);
  }
  return problems;
}

test('givenWorkerSources_whenImportsResolved_thenNoNpmModuleOrOutsideFile', () => {
  const all = [...files(SRC), ...ALLOWED_OUTSIDE];
  assert.ok(all.length > 10);
  assert.deepEqual(all.flatMap((file) => importProblems(file, readFileSync(file, 'utf8'))), []);
});

test('givenBareOrOutsideImport_whenScanned_thenReported', () => {
  const file = path.join(SRC, 'x.ts');
  assert.equal(importProblems(file, "import { z } from 'zod';").length, 1);
  assert.equal(importProblems(file, "import { readFileSync } from 'node:fs';").length, 1);
  assert.equal(importProblems(file, "import x from '../../scripts/lib/dist.ts';").length, 1);
  assert.equal(importProblems(file, "const m = await import('hono');").length, 1);
  assert.deepEqual(importProblems(file, "import { q } from './sql.ts';\nimport { brand } from '../../src/config/site.ts';"), []);
});
