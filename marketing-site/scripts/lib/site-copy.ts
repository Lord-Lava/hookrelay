// A copy of the site's sources under build/, to build it with one source file changed: the rebrand
// rehearsal (scripts/rebrand-test.ts) and the test of the switched-on screenshots
// (scripts/screenshots-test.ts). The installed tree and the sibling directories the checks read are linked.
import { cpSync, mkdirSync, readdirSync, rmSync, symlinkSync } from 'node:fs';
import path from 'node:path';

export const SITE = path.resolve(import.meta.dirname, '../..');
const SKIPPED = new Set(['node_modules', 'dist', 'build', '.astro', 'test-results']);

/** Copies the site to build/<name>/marketing-site and returns that path. */
export function copySite(name: string, siblings: readonly string[]): string {
  const work = path.join(SITE, 'build', name);
  const copy = path.join(work, 'marketing-site');
  rmSync(work, { recursive: true, force: true });
  mkdirSync(copy, { recursive: true });
  for (const entry of readdirSync(SITE)) {
    if (!SKIPPED.has(entry)) cpSync(path.join(SITE, entry), path.join(copy, entry), { recursive: true });
  }
  symlinkSync(path.join(SITE, 'node_modules'), path.join(copy, 'node_modules'), 'dir');
  for (const sibling of siblings) symlinkSync(path.join(SITE, '..', sibling), path.join(work, sibling), 'dir');
  return copy;
}
