// The rebrand test of decision D-DD29: builds the site with a sentinel brand and proves that the
// built output (every file of dist/ but its images, Pagefind's compressed data unpacked) no longer
// names the current product or its domain in any spelling, except inside the wire contracts.
//
// Usage (from docs-site/, after npm ci): node scripts/rebrand-test.ts
//
// It copies docs-site/ (without its installed and generated trees) into a throwaway repository
// layout under build/, hard-links node_modules, links the repository inputs the build reads,
// rewrites the copy's src/brand.ts to the sentinel values (everything before `contractSources`,
// which keeps the contract files' spelling), runs the steps of `npm run build` there (astro build,
// the third-party notices, the CSP step that writes _headers) and scans the result with both passes
// of the brand check (scripts/check-brand.ts). The sentinel build is not indexable, so it publishes no
// llms.txt; the index it would publish after the launch (scripts/llms-txt.ts --preview, decision
// MW-Q30) is generated beside it and scanned the same way. It fails when the old brand appears, when
// the sentinel does not (in the build or in that index), when _headers or the notices are missing,
// or when the rewrite changed nothing.
import { spawnSync } from 'node:child_process';
import { cpSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import { gunzipSync } from 'node:zlib';
import path from 'node:path';
import { brand, wireContract } from '../src/brand.ts';
import { findings } from './check-brand.ts';
import { REPO_ROOT, SITE_ROOT, report } from './lib/paths.ts';

export const SENTINEL = {
  productName: 'Sentinelbrand',
  domain: 'sentinel-brand.example',
  pagesProject: 'sentinelbrand-docs',
  repository: 'sentinel-repository',
};

const SKIPPED = new Set(['node_modules', 'dist', 'build', '.astro', 'test-results']);
const REPOSITORY_INPUTS = ['docs', 'deploy', 'backend', 'SECURITY.md', 'LICENSE'];

/** brand.ts with every current brand value before `contractSources` replaced by the sentinel's. */
export function rewriteBrand(source: string): string {
  const cut = source.indexOf('contractSources:');
  if (cut < 0) throw new Error('src/brand.ts has no contractSources block');
  const replacements: [string, string][] = [
    [brand.domain, SENTINEL.domain],
    [brand.pagesProject, SENTINEL.pagesProject],
    [`repository: '${brand.github.repository}'`, `repository: '${SENTINEL.repository}'`],
    [brand.productName, SENTINEL.productName],
    [brand.shortName, SENTINEL.productName],
  ];
  let head = source.slice(0, cut);
  for (const [from, to] of replacements) head = head.split(from).join(to);
  if (head === source.slice(0, cut)) throw new Error('the sentinel rewrite changed nothing in src/brand.ts');
  return head + source.slice(cut);
}

/**
 * The old-brand findings of one built file's text, wire contracts removed first. A page shows the
 * challenge realms HTML-escaped (realm=&quot;...&quot;) and Pagefind's JSON data JSON-escaped
 * (realm=\"...\"), so both spellings of a quotation mark are read as one before the wire contracts
 * are cut out.
 */
export function leftovers(text: string): string[] {
  const protectedTokens = [wireContract.problemTypePrefix, wireContract.apiKeyRealm, wireContract.consoleRealm];
  let stripped = text.replace(/&quot;|&#34;|&#x22;|\\"/gi, '"');
  for (const token of protectedTokens) stripped = stripped.split(token).join('');
  return findings(stripped).map((found) => found.match);
}

/**
 * The text of one built file, Pagefind's compressed data unpacked; null for an image, whose pixels are
 * not text (the publication scanner refuses an image's text chunks, scripts/lib/png.ts). A screenshot
 * that shows the brand is regenerated after a rebrand (README, "Dashboard tour screenshots").
 */
export function builtText(relative: string, bytes: Buffer): string | null {
  if (/\.png$/i.test(relative)) return null;
  return (bytes[0] === 0x1f && bytes[1] === 0x8b ? gunzipSync(bytes) : bytes).toString('utf8');
}

function walk(directory: string): string[] {
  return existsSync(directory) ? readdirSync(directory, { withFileTypes: true, recursive: true })
    .filter((entry) => entry.isFile()).map((entry) => path.join(entry.parentPath, entry.name)) : [];
}

export function main(): number {
  // Under build/ (ignored by git), so node_modules can be hard-linked on the same file system.
  mkdirSync(path.join(SITE_ROOT, 'build'), { recursive: true });
  const work = mkdtempSync(path.join(SITE_ROOT, 'build', 'rebrand-'));
  const site = path.join(work, 'docs-site');
  mkdirSync(site, { recursive: true });
  for (const entry of readdirSync(SITE_ROOT)) {
    if (!SKIPPED.has(entry)) cpSync(path.join(SITE_ROOT, entry), path.join(site, entry), { recursive: true });
  }
  // A real tree, not a link: Astro resolves its own components through their real paths. Hard links
  // (cp -al) make the copy cheap; a plain copy is the fallback where cp cannot link.
  const linked = spawnSync('cp', ['-al', path.join(SITE_ROOT, 'node_modules'), path.join(site, 'node_modules')]);
  if (linked.status !== 0) cpSync(path.join(SITE_ROOT, 'node_modules'), path.join(site, 'node_modules'), { recursive: true });
  for (const input of REPOSITORY_INPUTS) symlinkSync(path.join(REPO_ROOT, input), path.join(work, input));
  const brandFile = path.join(site, 'src', 'brand.ts');
  writeFileSync(brandFile, rewriteBrand(readFileSync(brandFile, 'utf8')));
  // The whole `npm run build`: astro build, then the third-party notices and the CSP step, which
  // writes _headers. The copy's csp-inline.json is rewritten first (--write-expected): a sentinel
  // name may change an inline script's hash, which is a review matter, not a leftover brand.
  const llmsPreview = path.join(work, 'llms-preview.txt');
  const steps: [string, string[]][] = [
    ['astro build', [path.join('node_modules', 'astro', 'bin', 'astro.mjs'), 'build']],
    ['llms.txt', [path.join('scripts', 'llms-txt.ts')]],
    ['third-party notices', [path.join('scripts', 'third-party-notices.ts')]],
    ['CSP and _headers', [path.join('scripts', 'csp.ts'), '--write-expected']],
    ['the would-be llms.txt', [path.join('scripts', 'llms-txt.ts'), '--preview', llmsPreview]],
  ];
  const problems: string[] = [];
  let built = true;
  for (const [label, args] of steps) {
    const step = spawnSync(process.execPath, args,
      { cwd: site, encoding: 'utf8', env: { ...process.env, ASTRO_TELEMETRY_DISABLED: '1' }, timeout: 300_000 });
    if (step.status !== 0) {
      problems.push(`rebrand: ${label} failed in the sentinel copy (exit status ${step.status}): ${(step.stderr || step.stdout).slice(-2000)}`);
      built = false;
      break;
    }
  }
  const dist = path.join(site, 'dist');
  let sentinelSeen = false;
  for (const file of walk(dist)) {
    const text = builtText(path.relative(dist, file), readFileSync(file));
    if (text === null) continue;
    sentinelSeen ||= text.includes(SENTINEL.productName);
    for (const match of leftovers(text)) {
      problems.push(`rebrand: ${path.relative(dist, file)} still names "${match}" under the sentinel brand`);
    }
  }
  if (built) {
    const index = readFileSync(llmsPreview, 'utf8');
    for (const match of leftovers(index)) problems.push(`rebrand: the would-be llms.txt still names "${match}" under the sentinel brand`);
    if (!index.includes(SENTINEL.productName) || !index.includes(SENTINEL.domain)) {
      problems.push('rebrand: the would-be llms.txt does not name the sentinel brand and its domain');
    }
  }
  for (const required of ['_headers', 'third-party-notices.txt']) {
    if (built && !existsSync(path.join(dist, required))) problems.push(`rebrand: the sentinel build wrote no ${required}`);
  }
  if (built && !sentinelSeen) {
    problems.push('rebrand: the sentinel name appears nowhere in the build');
  }
  console.log(`rebrand: ${walk(dist).length} built files scanned under the sentinel brand`);
  if (problems.length === 0) rmSync(work, { recursive: true, force: true });
  return report('rebrand', problems);
}

if (import.meta.main) {
  process.exitCode = main();
}
