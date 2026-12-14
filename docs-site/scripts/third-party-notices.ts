// Third-party notices of the JavaScript and CSS that the built site ships (docs/DEVELOPER_DOCS_PLAN.md
// Section 7.5, AGENTS.md section 4.1).
//
// Usage (from docs-site/, after the build): node scripts/third-party-notices.ts [--dist DIR] [--manifest]
//
// The packages are read from the build's module graph (build/reports/bundle-modules.json, written by
// src/integrations/module-report.ts): every module of a client chunk that ships in dist/, and the
// style modules of every chunk whose CSS ships. Files that other tools emit outside that graph are
// attributed by ASSET_SOURCES (Expressive Code's assets, Pagefind's UI and index, and the inline
// scripts of Starlight's and Astro's components). The site's own images (byte-identical copies of
// files under src/assets/, which the passthrough image service emits into _astro/ unchanged) carry
// no package's code and are left out. The script writes dist/third-party-notices.txt
// with each package's name, version, licence and the full text of its licence files, and fails
// (writing nothing) when a shipped _astro/ or pagefind/ file is attributed to nothing, a package is
// not installed at its lock-file version, or a package ships no licence file. --manifest prints the
// package list as JSON instead. Standard library only.
import { createHash } from 'node:crypto';
import { existsSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { SITE_ROOT, report } from './lib/paths.ts';
import { readRegularFile } from './lib/regular-file.ts';

interface BundleRecord {
  environment: string;
  fileName: string;
  modules: string[];
  importedCss: string[];
}

export interface NoticeEntry {
  name: string;
  version: string;
  license: string;
  licenceFiles: { file: string; text: string }[];
  reasons: string[];
}

/** Emitted files outside the Vite module graph, with the packages whose code they carry. */
export const ASSET_SOURCES: readonly { pattern: RegExp; packages: string[]; reason: string }[] = [
  { pattern: /^_astro\/ec\.[\w-]+\.(?:js|css)$/, reason: "Expressive Code's code-block script and styles",
    packages: ['astro-expressive-code', '@expressive-code/core', '@expressive-code/plugin-frames',
      '@expressive-code/plugin-shiki', '@expressive-code/plugin-text-markers'] },
  { pattern: /^pagefind\//, reason: "Pagefind's search UI, index and WebAssembly", packages: ['pagefind'] },
  { pattern: /^_astro\/print\.[\w-]+\.css$/, reason: "Starlight's print stylesheet (imported with ?url)", packages: ['@astrojs/starlight'] },
  { pattern: /\.html$/, reason: "the inline scripts of Starlight's and Astro's components", packages: ['@astrojs/starlight', 'astro'] },
];
const LICENCE_FILE = /^(?:licen[cs]e|copying|notice)(?:[.-][^/]*)?$/i;
// Packages published without a licence file: the reviewed source of their licence text, recorded in
// docs/dependency-review.md ("Developer documentation site", third-party notices).
export const LICENCE_TEXT_FROM: Readonly<Record<string, { file: string; reason: string }>> = {
  '@pagefind/default-ui': {
    file: 'node_modules/pagefind/LICENSE/LICENSE',
    reason: 'published from the same repository as pagefind (github.com/Pagefind/pagefind, MIT) without a licence file; the MIT licence that pagefind ships',
  },
};
const STYLE_MODULE = /(?:\.css$|[?&]type=style\b|\.css\?)/;

/** The package of a module ID inside node_modules/, or null for the site's own and virtual modules. */
export function packageOf(moduleId: string): string | null {
  const match = /node_modules\/((?:@[^/]+\/)?[^/]+)\//.exec(moduleId.replaceAll('\\', '/'));
  return match ? match[1]! : null;
}

/** Package -> reasons, and the shipped asset files that nothing explains. */
export function attribute(records: BundleRecord[], shipped: string[]): { packages: Map<string, Set<string>>; unattributed: string[] } {
  const packages = new Map<string, Set<string>>();
  const add = (name: string, reason: string) => packages.set(name, (packages.get(name) ?? new Set()).add(reason));
  const explained = new Set<string>();
  const shippedSet = new Set(shipped);
  for (const record of records) {
    if (record.environment === 'client' && shippedSet.has(record.fileName)) {
      explained.add(record.fileName);
      for (const module of record.modules) {
        const name = packageOf(module);
        if (name) add(name, `bundled into ${record.fileName}`);
      }
    }
    for (const css of record.importedCss.filter((file) => shippedSet.has(file))) {
      explained.add(css);
      for (const module of record.modules.filter((module) => STYLE_MODULE.test(module))) {
        const name = packageOf(module);
        if (name) add(name, `styles in ${css}`);
      }
    }
  }
  for (const source of ASSET_SOURCES) {
    const files = shipped.filter((file) => source.pattern.test(file));
    files.forEach((file) => explained.add(file));
    if (files.length > 0) source.packages.forEach((name) => add(name, source.reason));
  }
  const unattributed = shipped.filter((file) => /^(?:_astro|pagefind)\//.test(file) && !explained.has(file));
  return { packages, unattributed };
}

function walk(directory: string): string[] {
  return existsSync(directory) ? readdirSync(directory, { withFileTypes: true, recursive: true })
    .filter((entry) => entry.isFile())
    .map((entry) => path.relative(directory, path.join(entry.parentPath, entry.name)).split(path.sep).join('/')) : [];
}

/** The shipped _astro/ images that are byte-identical copies of a file under `assets` (src/assets/). */
export function siteImages(dist: string, assets: string, shipped: string[]): string[] {
  const digest = (file: string) => createHash('sha256').update(readFileSync(file)).digest('hex');
  const own = new Set(walk(assets).map((file) => digest(path.join(assets, file))));
  return shipped.filter((file) => /^_astro\/[^/]+\.png$/.test(file) && own.has(digest(path.join(dist, file))));
}

export function notices(root: string, records: BundleRecord[], shipped: string[]): { entries: NoticeEntry[]; problems: string[] } {
  const lock = JSON.parse(readFileSync(path.join(root, 'package-lock.json'), 'utf8')) as { packages: Record<string, { version?: string; license?: string }> };
  const { packages, unattributed } = attribute(records, shipped);
  const problems = unattributed.map((file) => `notices: the shipped file ${file} is attributed to no package`);
  const entries: NoticeEntry[] = [];
  for (const [name, reasons] of [...packages].sort(([first], [second]) => first.localeCompare(second))) {
    const directory = path.join(root, 'node_modules', name);
    const locked = lock.packages[`node_modules/${name}`];
    const manifest = readRegularFile(path.join(directory, 'package.json'));
    if (manifest === null || locked === undefined) {
      problems.push(`notices: ${name} is not installed or not in the lock file`);
      continue;
    }
    const installed = JSON.parse(manifest.toString('utf8')) as { version: string; license?: string };
    if (installed.version !== locked.version) {
      problems.push(`notices: ${name} is installed at ${installed.version}, the lock file has ${locked.version}`);
      continue;
    }
    // A licence entry may be a directory of licence files (pagefind ships LICENSE/ with one per component).
    const licenceFiles = readdirSync(directory, { withFileTypes: true }).filter((entry) => LICENCE_FILE.test(entry.name))
      .flatMap((entry) => (entry.isDirectory()
        ? readdirSync(path.join(directory, entry.name)).sort().map((inner) => `${entry.name}/${inner}`)
        : entry.isFile() ? [entry.name] : []))
      .sort().map((file) => ({ file, text: readFileSync(path.join(directory, file), 'utf8').trim() }));
    const borrowed = LICENCE_TEXT_FROM[name];
    if (licenceFiles.length === 0 && borrowed) {
      licenceFiles.push({ file: `${borrowed.file} (${borrowed.reason})`, text: readFileSync(path.join(root, borrowed.file), 'utf8').trim() });
    }
    if (licenceFiles.length === 0) {
      problems.push(`notices: ${name}@${installed.version} ships no licence file`);
    }
    entries.push({ name, version: installed.version, license: installed.license ?? locked.license ?? '', licenceFiles,
      reasons: [...reasons].sort() });
  }
  return { entries, problems };
}

export function render(entries: NoticeEntry[]): string {
  const rule = '-'.repeat(78);
  const parts = ['Third-party notices', '', 'The JavaScript and CSS of this site include the following packages. Each is listed',
    'with its version, its licence and the licence text it ships.', ''];
  for (const entry of entries) {
    parts.push(rule, `${entry.name} ${entry.version} (${entry.license})`, ...entry.reasons.map((reason) => `  ${reason}`), '');
    for (const file of entry.licenceFiles) parts.push(`${file.file}:`, '', file.text, '');
  }
  return parts.join('\n') + '\n';
}

export function main(argv: string[] = process.argv.slice(2)): number {
  const { values } = parseArgs({ args: argv, options: {
    dist: { type: 'string', default: path.join(SITE_ROOT, 'dist') },
    manifest: { type: 'boolean', default: false },
  } });
  const reportFile = path.join(SITE_ROOT, 'build', 'reports', 'bundle-modules.json');
  const bundleReport = readRegularFile(reportFile);
  if (bundleReport === null) {
    return report('notices', [`notices: ${reportFile} is missing; build the site first`]);
  }
  const records = JSON.parse(bundleReport.toString('utf8')) as BundleRecord[];
  const files = walk(values.dist).filter((file) => file !== 'third-party-notices.txt');
  const own = new Set(siteImages(values.dist, path.join(SITE_ROOT, 'src', 'assets'), files));
  const { entries, problems } = notices(SITE_ROOT, records, files.filter((file) => !own.has(file)));
  if (values.manifest) {
    console.log(JSON.stringify(entries.map(({ licenceFiles, ...entry }) => ({ ...entry, licenceFiles: licenceFiles.map((file) => file.file) })), null, 2));
  } else if (problems.length === 0) {
    writeFileSync(path.join(values.dist, 'third-party-notices.txt'), render(entries));
    console.log(`notices: ${entries.length} packages written to third-party-notices.txt`);
  }
  return report('notices', problems);
}

if (import.meta.main) {
  process.exitCode = main();
}
