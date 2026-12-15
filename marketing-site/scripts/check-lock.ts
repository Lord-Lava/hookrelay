// The lock-file policy of the marketing site (decision 134's condition): every package entry equals
// an entry already admitted in docs-site/package-lock.json (same version, resolved URL and
// integrity), resolves on https://registry.npmjs.org/, carries a sha512 integrity and a licence on
// the allowlist below, and only the allowlisted optional package declares an install script.
// Usage (from marketing-site/): node scripts/check-lock.ts
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { report } from './lib/dist.ts';

export interface Lock {
  packages: Record<string, Record<string, unknown>>;
}

/** The licences docs-site's admission accepted (docs/dependency-review.md, DD.1 and DD.2 records). */
export const LICENCES = new Set(['MIT', 'ISC', 'Apache-2.0', 'BSD-2-Clause', 'BSD-3-Clause', '0BSD', 'BlueOak-1.0.0', 'CC0-1.0',
  'MPL-2.0', 'LGPL-3.0-or-later', 'Apache-2.0 AND LGPL-3.0-or-later', 'Apache-2.0 AND LGPL-3.0-or-later AND MIT', 'CC-BY-4.0', 'Python-2.0', '(MIT OR CC0-1.0)']);
const INSTALL_SCRIPTS = new Set(['node_modules/fsevents']);
/** What to do about a parity failure, as the README's "Dependency updates" section explains. */
const REMEDY = 'update docs-site/package-lock.json and marketing-site/package-lock.json in the same change (README, "Dependency updates")';

export function lockProblems(lock: Lock, admitted: Lock): string[] {
  const problems: string[] = [];
  for (const [name, entry] of Object.entries(lock.packages)) {
    if (name === '' || entry.link === true) continue;
    const version = String(entry.version ?? '');
    const other = admitted.packages[name];
    if (other === undefined || other.version !== entry.version || other.resolved !== entry.resolved || other.integrity !== entry.integrity) {
      const has = other === undefined ? 'no entry' : String(other.version ?? 'no version');
      problems.push(`${name}: ${version} is not the admitted docs-site entry (docs-site has ${has}); ${REMEDY}`);
    }
    if (!String(entry.resolved ?? '').startsWith('https://registry.npmjs.org/')) problems.push(`${name}: resolved outside the public registry`);
    if (!String(entry.integrity ?? '').startsWith('sha512-')) problems.push(`${name}: no sha512 integrity`);
    if (!LICENCES.has(String(entry.license ?? ''))) problems.push(`${name}: licence ${String(entry.license)} is not on the allowlist`);
    if (entry.hasInstallScript === true && !INSTALL_SCRIPTS.has(name)) problems.push(`${name}: declares an install script`);
  }
  return problems;
}

if (import.meta.main) {
  const site = path.resolve(import.meta.dirname, '..');
  const read = (file: string): Lock => JSON.parse(readFileSync(file, 'utf8')) as Lock;
  process.exitCode = report('check-lock', lockProblems(read(path.join(site, 'package-lock.json')), read(path.join(site, '..', 'docs-site', 'package-lock.json'))));
}
