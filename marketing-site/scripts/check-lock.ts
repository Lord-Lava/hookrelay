// The lock-file policy of the marketing site (decision 134's condition): every package entry equals
// an entry already admitted in docs-site/package-lock.json (same version, resolved URL and
// integrity), resolves on https://registry.npmjs.org/, carries a sha512 integrity and a licence on
// the allowlist below, and only the allowlisted optional package declares an install script. The
// "overrides" of package.json equal docs-site's, whose one value scripts/check-docs-site.py reviews.
// The same policy applies to marketing-site/deploy (MW-D32): the waitlist Worker's Wrangler, whose
// lock must equal docs-site/deploy's (DD.5 admitted it) entry for entry, whose manifest holds the one
// dependency and no scripts, and whose .npmrc pins the public registry and ignore-scripts.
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

/** The npm overrides equal docs-site's exactly (none when docs-site has none), so one review covers both. */
export function overrideProblems(manifest: Record<string, unknown>, admitted: Record<string, unknown>): string[] {
  const own = JSON.stringify(manifest.overrides ?? null);
  const other = JSON.stringify(admitted.overrides ?? null);
  return own === other ? [] : [`package.json: overrides ${own} differ from docs-site's ${other}; ${REMEDY}`];
}

/** docs-site/deploy's licences (docs/dependency-review.md, DD.5): the site's plus Wrangler's dual licence. */
export const DEPLOY_LICENCES = new Set([...LICENCES, 'MIT OR Apache-2.0']);
/** The deploy packages that declare an install script; none runs (ignore-scripts), and workerd and
 * esbuild run from their platform packages without it (measured in MW.4, docs/dependency-review.md). */
const DEPLOY_INSTALL_SCRIPTS = new Set(['node_modules/esbuild', 'node_modules/workerd', 'node_modules/fsevents']);

export function deployProblems(lock: Lock, admitted: Lock, manifest: Record<string, unknown>, npmrc: string): string[] {
  const problems: string[] = [];
  for (const [name, entry] of Object.entries(lock.packages)) {
    if (name === '' || entry.link === true) continue;
    const other = admitted.packages[name];
    if (other === undefined || other.version !== entry.version || other.resolved !== entry.resolved || other.integrity !== entry.integrity) {
      problems.push(`${name}: ${String(entry.version ?? '')} is not the entry docs-site/deploy admitted; update both deploy locks in the same change`);
    }
    if (!String(entry.resolved ?? '').startsWith('https://registry.npmjs.org/')) problems.push(`${name}: resolved outside the public registry`);
    if (!String(entry.integrity ?? '').startsWith('sha512-')) problems.push(`${name}: no sha512 integrity`);
    if (!DEPLOY_LICENCES.has(String(entry.license ?? ''))) problems.push(`${name}: licence ${String(entry.license)} is not on the allowlist`);
    if (entry.hasInstallScript === true && !DEPLOY_INSTALL_SCRIPTS.has(name)) problems.push(`${name}: declares an install script`);
  }
  for (const name of Object.keys(admitted.packages)) if (name !== '' && lock.packages[name] === undefined) problems.push(`${name}: in docs-site/deploy's lock only`);
  const dependencies = manifest.dependencies as Record<string, string> | undefined;
  if (JSON.stringify(Object.keys(dependencies ?? {})) !== '["wrangler"]' || 'devDependencies' in manifest || 'optionalDependencies' in manifest) {
    problems.push('deploy/package.json: exactly one dependency, wrangler');
  }
  if ('scripts' in manifest) problems.push('deploy/package.json: has a "scripts" key; the project holds Wrangler only');
  const settings = new Map(npmrc.split('\n').filter((line) => /^[a-z-]+=/.test(line)).map((line) => [line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1)]));
  if (settings.get('ignore-scripts') !== 'true' || settings.get('registry') !== 'https://registry.npmjs.org/') problems.push('deploy/.npmrc: needs ignore-scripts=true and registry=https://registry.npmjs.org/');
  return problems;
}

if (import.meta.main) {
  const site = path.resolve(import.meta.dirname, '..');
  const read = (file: string): Lock => JSON.parse(readFileSync(file, 'utf8')) as Lock;
  const manifest = (file: string): Record<string, unknown> => JSON.parse(readFileSync(file, 'utf8')) as Record<string, unknown>;
  process.exitCode = report('check-lock', [
    ...lockProblems(read(path.join(site, 'package-lock.json')), read(path.join(site, '..', 'docs-site', 'package-lock.json'))),
    ...overrideProblems(manifest(path.join(site, 'package.json')), manifest(path.join(site, '..', 'docs-site', 'package.json'))),
    ...deployProblems(read(path.join(site, 'deploy', 'package-lock.json')), read(path.join(site, '..', 'docs-site', 'deploy', 'package-lock.json')),
      manifest(path.join(site, 'deploy', 'package.json')), readFileSync(path.join(site, 'deploy', '.npmrc'), 'utf8')),
  ]);
}
