// The marketing site's part of the rebrand rehearsal (plan MW.2 scope and MW.1 acceptance criterion 3;
// maintainer review F05): builds the site with a sentinel brand and proves that the built output no
// longer names the current product or its domain in any spelling. The repository-wide rehearsal
// (scripts/build-brand.py --rehearse) proves that the generated brand module follows the registry;
// this test, in the gates' job, proves that the built site follows the module.
//
// Usage (from marketing-site/, after npm ci): node scripts/rebrand-test.ts
//
// It copies marketing-site/ (without its installed and generated trees) into build/rebrand/, links
// node_modules, rewrites the copy's src/config/brand.ts to the sentinel values (the brand object
// only), runs `astro build` there and scans every text file of the result. Indexing is off, so the
// sentinel build publishes no llms.txt; the index the launch would publish (scripts/llms-txt.ts
// --preview, decision MW-Q30) is generated beside it and scanned the same way. It fails when the old
// brand appears, when the sentinel does not (in the build or in that index), or when the rewrite
// changed nothing. The only spellings
// allowed to stay are those inside a contract listing (data-source), whose bytes are the released
// contract's own and change only with a newer contract release. Binary output (the fonts and the
// Open Graph image) and file names are not scanned: the image is covered by `og.ts --check`, whose
// input hash includes the brand strings, so a rebrand fails the gates until the image is rendered
// again.
import { spawnSync } from 'node:child_process';
import { cpSync, existsSync, mkdirSync, readdirSync, readFileSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { brand } from '../src/config/site.ts';
import { codeBlocks } from './lib/text.ts';
import { report } from './lib/dist.ts';

export const SENTINEL = { productName: 'Sentinelbrand', wordmark: 'Sentinelbrand', domain: 'sentinel-brand.example', repository: 'sentinel-repository' };

const SITE = path.resolve(import.meta.dirname, '..');
const SKIPPED = new Set(['node_modules', 'dist', 'build', '.astro', 'test-results']);
const TEXT = /\.(?:html|js|css|json|svg|txt|xml)$|\/_headers$/;

/** brand.ts with the brand object's current values replaced by the sentinel's. */
export function rewriteBrand(source: string): string {
  const start = source.indexOf('export const brand = {');
  const end = source.indexOf('} as const;', start);
  if (start < 0 || end < 0) throw new Error('src/config/brand.ts has no brand object');
  const block = source.slice(start, end)
    .replace(`productName: '${brand.productName}'`, `productName: '${SENTINEL.productName}'`)
    .replace(`wordmark: '${brand.wordmark}'`, `wordmark: '${SENTINEL.wordmark}'`)
    .replace(`domain: '${brand.domain}'`, `domain: '${SENTINEL.domain}'`)
    .replace(`repository: '${brand.github.repository}'`, `repository: '${SENTINEL.repository}'`);
  return source.slice(0, start) + block + source.slice(end);
}

/** Every spelling of the current brand: the name, its hyphenated, spaced and joined forms, the domain. */
export function oldBrandPattern(): RegExp {
  const words = brand.productName.split(/(?=[A-Z])/).map((word) => word.toLowerCase());
  const name = words.join('[\\s_-]?');
  const domain = brand.domain.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  return new RegExp(`${name}|${domain}`, 'gi');
}

/** Old-brand findings in one built file; text inside contract listings is the contract's own. */
export function findings(file: string, text: string): string[] {
  let scanned = text;
  if (file.endsWith('.html')) {
    for (const block of codeBlocks(text).filter((code) => code.source !== null)) scanned = scanned.split(block.text).join(' ');
  }
  return [...scanned.matchAll(oldBrandPattern())].map((match) => `${file}: old brand "${match[0]}"`);
}

function files(directory: string, root = directory): string[] {
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    const full = path.join(directory, entry.name);
    return entry.isDirectory() ? files(full, root) : [`/${path.relative(root, full).split(path.sep).join('/')}`];
  });
}

if (import.meta.main) {
  const work = path.join(SITE, 'build', 'rebrand');
  const copy = path.join(work, 'marketing-site');
  rmSync(work, { recursive: true, force: true });
  mkdirSync(copy, { recursive: true });
  for (const entry of readdirSync(SITE)) {
    if (!SKIPPED.has(entry)) cpSync(path.join(SITE, entry), path.join(copy, entry), { recursive: true });
  }
  symlinkSync(path.join(SITE, 'node_modules'), path.join(copy, 'node_modules'), 'dir');
  // The publication scanner, which the llms.txt step runs, reads the docs-site's shared patterns.
  symlinkSync(path.join(SITE, '..', 'docs-site'), path.join(work, 'docs-site'), 'dir');
  const config = path.join(copy, 'src', 'config', 'brand.ts');
  const original = readFileSync(config, 'utf8');
  const rewritten = rewriteBrand(original);
  const problems: string[] = [];
  if (rewritten === original) problems.push('rebrand-test: the rewrite changed nothing in src/config/brand.ts');
  writeFileSync(config, rewritten);
  const build = spawnSync(path.join(copy, 'node_modules', '.bin', 'astro'), ['build', '--silent'], { cwd: copy, stdio: 'inherit', env: { ...process.env, ASTRO_TELEMETRY_DISABLED: '1' } });
  if (build.status !== 0) problems.push(`rebrand-test: the sentinel build failed (${build.status})`);
  const dist = path.join(copy, 'dist');
  let sentinelSeen = false;
  if (existsSync(dist)) {
    for (const file of files(dist).filter((name) => TEXT.test(name))) {
      const text = readFileSync(path.join(dist, file), 'utf8');
      if (text.includes(SENTINEL.productName)) sentinelSeen = true;
      problems.push(...findings(file, text));
    }
  }
  if (!sentinelSeen) problems.push('rebrand-test: the sentinel brand appears nowhere in the build');
  if (build.status === 0) {
    const preview = path.join(work, 'llms-preview.txt');
    const step = spawnSync(process.execPath, [path.join('scripts', 'llms-txt.ts'), '--preview', preview], { cwd: copy, stdio: 'inherit' });
    if (step.status !== 0 || !existsSync(preview)) problems.push(`rebrand-test: the would-be llms.txt failed in the sentinel copy (${step.status})`);
    else {
      const index = readFileSync(preview, 'utf8');
      problems.push(...findings('llms.txt (would-be)', index));
      if (!index.includes(SENTINEL.productName)) problems.push('rebrand-test: the would-be llms.txt does not name the sentinel brand');
    }
  }
  process.exitCode = report('rebrand-test', problems);
}
