// The publication scanner (docs/DEVELOPER_DOCS_PLAN.md Section 6.8, D-DD12).
//
// Usage (from docs-site/, after the build): node scripts/scan-dist.ts [--dist DIR] [--no-sources]
//
// Scans every file of the build (gzip-compressed files such as Pagefind's fragments and index are
// decompressed first) and the site's sources (src/content/, samples/, claims.json) and fails on:
// internal document and code paths, ADR numbers and decision, question and step IDs (the patterns
// shared with the public OpenAPI projection); workstation, temporary and local-file paths; internal
// host names (the beta host, Azure host names, localhost, .internal, the container names of
// deploy/compose.prod.yml); IPv4 and IPv6 literals outside the documentation ranges; email
// addresses other than the published contacts; secret-shaped strings (API keys other than the one
// documented placeholder, signing secrets other than the published test vectors, PEM blocks, JWTs,
// cloud keys); template residue ({{...}} and TODO markers).
//
// Content files (HTML, JSON, XML, text, Pagefind data) and every first-party bundle get every rule;
// which bundles are first-party comes from the build's module graph (build/reports/bundle-modules.json),
// and a bundle nothing explains counts as first-party. Third-party bundles (only node_modules code),
// Pagefind's UI and the third-party notices contain authors' addresses, version numbers and template
// syntax of their own, so only the secret, workstation-path and internal-host rules apply to them;
// Pagefind's compiled WebAssembly gets the secret rules only. PNG images (the dashboard tour's
// screenshots in src/assets/, built into _astro/) get the secret rules and the structure check of
// scripts/lib/png.ts: pixels cannot be scanned for text, so an image may hold pixel chunks only. The
// site's own code (src/ outside the pages and the images, astro.config.mjs) is scanned too, with its
// comments and import lines removed.
// Of claims.json only the claims' texts are scanned (they are what pages publish).
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { gunzipSync } from 'node:zlib';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { contacts, wireContract } from '../src/brand.ts';
import { internalReferences } from './lib/internal-references.ts';
import { REPO_ROOT, SITE_ROOT, report } from './lib/paths.ts';
import { pngProblems } from './lib/png.ts';
import { readRegularFile } from './lib/regular-file.ts';
import { loadPublicSources, readCheckOnlyFile, type PublicSources } from './lib/sources.ts';
import { parseVectors } from './lib/vectors.ts';

export interface ScanContext {
  /** Signing secrets that may appear: the published test vectors K1 and K2, both spellings. */
  allowedSecrets: Set<string>;
  /** The one documented API key placeholder. */
  apiKeyPlaceholder: string;
  /** Published repository files: their paths may be named (release.json lists them). */
  publishedPaths: Set<string>;
  /** Container names of deploy/compose.prod.yml. */
  containerNames: string[];
  /** Email addresses that may be published (the published contacts). */
  allowedEmails: Set<string>;
}

type Kind = 'content' | 'third-party' | 'binary' | 'image';

const API_KEY = /\bhr_live_[A-Za-z0-9]{12}_[A-Za-z0-9_-]{43}(?![A-Za-z0-9_-])/g;
const API_KEY_LOOSE = /\bhr_live_[A-Za-z0-9_-]+/g;
const SECRET = /\bwhsec_[A-Za-z0-9+/=_-]+/g;
const SECRET_RULES: readonly (readonly [string, RegExp])[] = [
  ['pem-block', /-----BEGIN [A-Z0-9 ]+-----/g],
  ['jwt', /\beyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}/g],
  ['aws-access-key', /\b(?:AKIA|ASIA)[0-9A-Z]{16}\b/g],
  ['github-token', /\b(?:gh[pousr]_[A-Za-z0-9]{36,}|github_pat_[A-Za-z0-9_]{60,})\b/g],
  ['google-api-key', /\bAIza[0-9A-Za-z_-]{35}\b/g],
  ['slack-token', /\bxox[abprs]-[A-Za-z0-9-]{10,}/g],
  ['private-key-assignment', /\b(?:AccountKey|SharedAccessKey|client_secret|password)\s*[=:]\s*["']?[A-Za-z0-9+/=_-]{16,}/gi],
  ['stripe-key', /\b(?:sk|rk)_live_[A-Za-z0-9]{16,}/g],
];
const WORKSTATION = /(?:\/Users\/|\/home\/|\/tmp\/|\/var\/folders\/|file:\/\/|\b[A-Z]:\\(?:Users|Windows)\\)/g;
const INTERNAL_HOSTS = /\b(?:[\w-]+\.)*cloudapp\.azure\.com\b|\bhr-beta\b|\blocalhost\b|\b[\w-]+\.internal\b/gi;
const IPV4 = /(?<![\w.])(?:\d{1,3}\.){3}\d{1,3}(?![\w.])/g;
const IPV6 = /(?<![\w:.])(?:(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}|(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){0,6})?::(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){0,6})?)(?![\w:])/gi;
const EMAIL = /\b[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}\b/g;
const MUSTACHE = /\{\{[^}\n]*\}\}/g;
const TODO = /(?<![A-Za-z0-9_])(?:TODO|TBD|FIXME|XXX)(?![A-Za-z0-9_])/g;
const DOCUMENTATION_V4 = [[192, 0, 2], [198, 51, 100], [203, 0, 113]];
const IMAGE = /\.png$/i;

/** True for an address in 192.0.2.0/24, 198.51.100.0/24 or 203.0.113.0/24. */
function documentationIpv4(octets: number[]): boolean {
  return DOCUMENTATION_V4.some((prefix) => prefix.every((value, index) => octets[index] === value));
}

function scanText(file: string, text: string, kind: Kind, context: ScanContext): string[] {
  const problems: string[] = [];
  const add = (rule: string, match: string) => problems.push(`scanner: ${file}: ${rule}: ${match.slice(0, 120)}`);
  for (const [rule, pattern] of SECRET_RULES) {
    for (const match of text.matchAll(pattern)) add(rule, match[0]);
  }
  for (const match of text.matchAll(API_KEY)) {
    if (match[0] !== context.apiKeyPlaceholder) add('api-key', match[0]);
  }
  for (const match of text.matchAll(API_KEY_LOOSE)) {
    if (!context.apiKeyPlaceholder.startsWith(match[0]) && !API_KEY.test(match[0])) add('api-key-token', match[0]);
    API_KEY.lastIndex = 0;
  }
  for (const match of text.matchAll(SECRET)) {
    const value = match[0];
    if (value !== wireContract.signingSecretPrefix && !context.allowedSecrets.has(value)) add('signing-secret', value);
  }
  if (kind === 'binary' || kind === 'image') {
    // Compiled third-party code (Pagefind's WebAssembly) embeds its own build paths, and an image's
    // compressed pixels are not text; only the secret rules above apply to them.
    return problems;
  }
  for (const match of text.matchAll(WORKSTATION)) add('workstation-path', match[0]);
  for (const match of text.matchAll(INTERNAL_HOSTS)) add('internal-host', match[0]);
  for (const name of context.containerNames) {
    // Service names are ordinary words (backend, postgres); only their use as a host is internal.
    const escaped = name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    for (const match of text.matchAll(new RegExp(`//${escaped}(?=[:/"'\\s]|$)|(?<![\\w.-])${escaped}:\\d{2,5}\\b`, 'g'))) {
      add('internal-host', match[0]);
    }
  }
  if (kind !== 'content') {
    return problems;
  }
  for (const finding of internalReferences(text)) {
    if (finding.rule === 'internal-path' && context.publishedPaths.has(finding.match)) continue;
    add(finding.rule, finding.match);
  }
  for (const match of text.matchAll(IPV4)) {
    const octets = match[0].split('.').map(Number);
    if (octets.every((octet) => octet <= 255) && !documentationIpv4(octets)) add('ipv4-literal', match[0]);
  }
  for (const match of text.matchAll(IPV6)) {
    const value = match[0];
    if (/[0-9a-f]/i.test(value) && !/^2001:db8:/i.test(value)) add('ipv6-literal', value);
  }
  for (const match of text.matchAll(EMAIL)) {
    if (!context.allowedEmails.has(match[0].toLowerCase())) add('email-address', match[0]);
  }
  for (const match of text.matchAll(MUSTACHE)) add('template-residue', match[0]);
  for (const match of text.matchAll(TODO)) add('todo-marker', match[0]);
  return problems;
}

/** The text of a file; gzip data (Pagefind) is decompressed first. */
export function fileText(bytes: Buffer): string {
  const data = bytes.length > 2 && bytes[0] === 0x1f && bytes[1] === 0x8b ? gunzipSync(bytes) : bytes;
  return data.toString('utf8');
}

export interface BundleRecord {
  environment: string;
  fileName: string;
  modules: string[];
  importedCss: string[];
}

/** A module the site itself wrote: a path in docs-site/ outside node_modules (not a virtual module). */
export function isFirstPartyModule(id: string): boolean {
  const normalised = id.replaceAll('\\', '/');
  return !normalised.startsWith('\0') && !normalised.includes('/node_modules/') && /(?:^|\/)docs-site\//.test(normalised);
}

const STYLE_MODULE = /(?:\.css$|[?&]type=style\b|\.css\?)/;

/**
 * The provenance of each emitted JavaScript and CSS file, from the build's module graph
 * (build/reports/bundle-modules.json): a client chunk is first-party when any of its modules is
 * the site's own, and a stylesheet when any style module of a chunk that imports it is.
 */
export function provenance(records: readonly BundleRecord[]): Map<string, 'first-party' | 'third-party'> {
  const result = new Map<string, 'first-party' | 'third-party'>();
  const mark = (file: string, firstParty: boolean) => {
    if (firstParty) result.set(file, 'first-party');
    else if (!result.has(file)) result.set(file, 'third-party');
  };
  for (const record of records) {
    if (record.environment === 'client') {
      mark(record.fileName, record.modules.some(isFirstPartyModule));
    }
    for (const css of record.importedCss) {
      mark(css, record.modules.some((module) => STYLE_MODULE.test(module) && isFirstPartyModule(module)));
    }
  }
  return result;
}

// Files that other tools emit outside the module graph and whose code is third-party only (the
// asset rules of scripts/third-party-notices.ts): Expressive Code's assets, Starlight's print
// stylesheet, Pagefind's UI. Everything else that the graph does not explain gets every rule.
// Names of third-party files the module graph does not report. A first-party file cannot take one
// of these names: dist/ gets nothing from docs-site/public/ but the favicon (scripts/check-allowlist.ts,
// PUBLIC_FILES), and every first-party chunk is in the module graph.
const THIRD_PARTY_ASSETS = [/^_astro\/ec\.[\w-]+\.(?:js|css)$/, /^_astro\/print\.[\w-]+\.css$/, /^pagefind\/[^/]+\.(?:js|css)$/];

/**
 * The rules a built file gets (see the header comment). A JavaScript or CSS file is third-party only
 * when the module graph says so or a THIRD_PARTY_ASSETS pattern names it; a first-party chunk, and
 * any file nothing explains, is content.
 */
export function kindOf(relative: string, origins: Map<string, 'first-party' | 'third-party'> = new Map(),
  olderPrefixes: ReadonlySet<string> = new Set()): Kind {
  // A kept older version of a combined tree (step DD.4: under /vX.Y/, listed in versions.json). Its
  // bundles were classified by its own module graph and fully scanned in its own release build, and
  // its bytes are pinned by two SHA-256 records since (scripts/assemble-versions.ts); here its
  // scripts and styles get the secret rules, and everything else of it every rule.
  const older = /^(v\d+\.\d+)\/(.+)$/.exec(relative);
  if (older !== null && olderPrefixes.has(older[1]!)) {
    const rest = older[2]!;
    if (IMAGE.test(rest)) return 'image';
    if (/^pagefind\/wasm\.[\w-]+\.pagefind$/.test(rest)) return 'binary';
    if (rest === 'third-party-notices.txt' || /^(?:_astro|pagefind)\/.+\.(?:js|css)$/.test(rest)) return 'third-party';
    return 'content';
  }
  if (relative === 'third-party-notices.txt') return 'third-party';
  if (IMAGE.test(relative)) return 'image';
  if (/^pagefind\/wasm\.[\w-]+\.pagefind$/.test(relative)) return 'binary';
  if (/\.(?:js|css)$/.test(relative)) {
    const origin = origins.get(relative);
    if (origin === 'third-party' || (origin === undefined && THIRD_PARTY_ASSETS.some((pattern) => pattern.test(relative)))) {
      return 'third-party';
    }
  }
  return 'content';
}

/**
 * Source code without what never reaches the output: whole-line and block comments, import and
 * re-export lines (build-time module paths) and the "#" comments of headers.template.
 */
export function publishableCode(text: string): string {
  return text.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\{\/\*[\s\S]*?\*\/\}/g, '')
    .split('\n').filter((line) => !/^\s*(?:\/\/|#|import\s|export\s+\{[^}]*\}\s+from\s|export\s+\*\s+from\s)/.test(line)
      && !/^\s*\}?\s*from\s+['"][^'"]+['"];?\s*$/.test(line))
    .join('\n');
}

export function scanFiles(files: { name: string; bytes: Buffer; kind?: Kind }[], context: ScanContext,
  origins: Map<string, 'first-party' | 'third-party'> = new Map(), olderPrefixes: ReadonlySet<string> = new Set()): string[] {
  return files.flatMap((file) => {
    const kind = file.kind ?? kindOf(file.name, origins, olderPrefixes);
    const structure = kind === 'image' ? pngProblems(file.bytes).map((problem) => `scanner: ${file.name}: ${problem.rule}: ${problem.message}`) : [];
    return [...structure, ...scanText(file.name, fileText(file.bytes), kind, context)];
  });
}

function walk(directory: string): string[] {
  return existsSync(directory) ? readdirSync(directory, { withFileTypes: true, recursive: true })
    .filter((entry) => entry.isFile()).map((entry) => path.join(entry.parentPath, entry.name)) : [];
}

/** The host names of deploy/compose.prod.yml's containers: service names, hostnames, aliases, container names. */
export function containerNames(compose: string): string[] {
  const services = compose.match(/^services:\n([\s\S]*?)(?=^\S|(?![\s\S]))/m)?.[1] ?? '';
  const names = [...services.matchAll(/^ {2}([a-z0-9][\w.-]*):\s*$/gm)].map((match) => match[1]!);
  names.push(...[...compose.matchAll(/^\s*(?:hostname|container_name):\s*["']?([\w.-]+)["']?\s*$/gm)].map((match) => match[1]!));
  for (const match of compose.matchAll(/aliases:\s*\[([^\]]*)\]/g)) {
    names.push(...match[1]!.split(',').map((alias) => alias.trim().replace(/^["']|["']$/g, '')).filter(Boolean));
  }
  return [...new Set(names)].sort();
}

export function context(sources: PublicSources = loadPublicSources()): ScanContext {
  const vectors = parseVectors(readCheckOnlyFile('docs/receiving-webhooks.md', sources));
  return {
    allowedSecrets: new Set([vectors.k1Secret, vectors.k1LegacySecret, vectors.k2Secret, vectors.k2LegacySecret]),
    apiKeyPlaceholder: wireContract.apiKeyPlaceholder,
    publishedPaths: new Set(sources.published),
    containerNames: containerNames(readCheckOnlyFile('deploy/compose.prod.yml', sources)),
    allowedEmails: new Set(Object.values(contacts as Record<string, string | null>)
      .filter((value): value is string => typeof value === 'string' && value.includes('@') && !value.startsWith('http'))
      .map((value) => value.toLowerCase())),
  };
}

export function main(argv: string[] = process.argv.slice(2)): number {
  const { values } = parseArgs({ args: argv, options: {
    dist: { type: 'string', default: path.join(SITE_ROOT, 'dist') },
    'no-sources': { type: 'boolean', default: false },
  } });
  const built = walk(values.dist);
  if (built.length === 0) {
    return report('scanner', [`scanner: no files under ${values.dist}; build the site first`]);
  }
  const files: { name: string; bytes: Buffer; kind?: Kind }[] = built.map((file) => ({
    name: path.relative(values.dist, file).split(path.sep).join('/'), bytes: readFileSync(file) }));
  const reportFile = path.join(SITE_ROOT, 'build', 'reports', 'bundle-modules.json');
  const bundleReport = readRegularFile(reportFile);
  if (bundleReport === null) {
    return report('scanner', [`scanner: ${reportFile} is missing; build the site first (it decides which bundles are first-party)`]);
  }
  const origins = provenance(JSON.parse(bundleReport.toString('utf8')) as BundleRecord[]);
  if (!values['no-sources']) {
    // The site's own code: its strings can reach the pages and the bundles, so every rule applies.
    // Its images get the image rules.
    const code = [...walk(path.join(SITE_ROOT, 'src')).filter((file) => !file.includes(`${path.sep}content${path.sep}`)),
      path.join(SITE_ROOT, 'astro.config.mjs')];
    for (const file of code) {
      const name = path.relative(REPO_ROOT, file);
      files.push(IMAGE.test(file) ? { name, bytes: readFileSync(file), kind: 'image' }
        : { name, bytes: Buffer.from(publishableCode(readFileSync(file, 'utf8'))), kind: 'content' });
    }
    for (const directory of ['src/content', 'samples']) {
      for (const file of walk(path.join(SITE_ROOT, directory))) {
        files.push({ name: path.relative(REPO_ROOT, file), bytes: readFileSync(file) });
      }
    }
    // Only the claims' texts are published; the register's metadata names internal evidence.
    const register = JSON.parse(readFileSync(path.join(SITE_ROOT, 'claims.json'), 'utf8')) as { claims: { text: string }[] };
    files.push({ name: 'docs-site/claims.json (texts)', bytes: Buffer.from(register.claims.map((claim) => claim.text).join('\n')) });
  }
  // The older versions of a combined tree (step DD.4), from its versions.json; none in a single build.
  const manifest = readRegularFile(path.join(values.dist, 'versions.json'));
  const olderPrefixes = new Set(manifest === null ? [] : ((JSON.parse(manifest.toString('utf8')) as { versions?: { prefix: string }[] }).versions ?? [])
    .map((entry) => entry.prefix.replace(/^\/|\/$/g, '')));
  const problems = scanFiles(files, context(), origins, olderPrefixes);
  console.log(`scanner: ${files.length} files (${built.length} built)`);
  return report('scanner', problems);
}

if (import.meta.main) {
  process.exitCode = main();
}
