// Release-aligned documentation versions (docs/DEVELOPER_DOCS_PLAN.md Sections 5.8 and 8.3, step DD.4).
//
// Usage (from docs-site/; docs-deploy.yml's build job runs these, DD.5):
//   node scripts/assemble-versions.ts select --release vX.Y.Z (--available v0.2.4,v0.2.3,v0.1.9 | --served-manifest FILE)
//       prints the older releases whose artefacts the combined tree keeps (one per line): of the
//       given tags, or of the tags that the served versions.json names (what the build job downloads)
//   node scripts/assemble-versions.ts assemble --latest dist --archive DIR [--older DIR]
//       [--served-manifest FILE] --out DIR --artefact FILE
//       packs R's archived copy (DIR) as R's release artefact (FILE and FILE.sha256), and writes the
//       combined tree to --out: latest at the root, each kept older version under /vX.Y/
//   node scripts/assemble-versions.ts check --dir DIR
//       checks a combined tree (also run by assemble on its output)
//   node scripts/assemble-versions.ts served --out FILE
//       writes the versions.json that production serves (servedManifest), or nothing before any; it is
//       parsed strictly (parseVersionsManifest) and only the validated values are written
//   node scripts/assemble-versions.ts unpack --archive FILE --sha256 HEX --out DIR
//       checks an upload's SHA-256, unpacks it into an empty DIR and refuses server code
//   node scripts/assemble-versions.ts pack --dir DIR --out FILE
//       packs a tree deterministically into FILE and FILE.sha256 and prints the SHA-256; refuses a
//       tree with server code or configuration (forbiddenFiles, Section 8.6) or a symbolic link
//
// Versions kept (Section 5.8; Q-DD06's recommendation, PROPOSED): the newest release R at the root,
// and the newest documented patch of each of the KEPT_OLDER_LINES minor lines before R's line under
// /vX.Y/, so three minor lines in all. An older version is never rebuilt: it is the release artefact
// attached to its GitHub release when it was deployed, the archived copy of that release built with
// DOCS_ARCHIVE=1 (src/release.ts), a deterministic tar (scripts/lib/tar.ts). Each one is checked
// twice before use: against the SHA-256 of its .sha256 file, and against the SHA-256 that the served
// versions.json of the current deployment records (Section 8.3: the .sha256 file on the same release
// is not an independent trust anchor, the served manifest is the lasting second record). The first
// deployment has no served manifest and keeps no older version. When a served manifest exists it also
// decides which older versions are kept: exactly those that select() derives from the versions it
// serves; and a release older than its latest is refused (a backport never replaces the latest).
//
// The combined tree: latest's dist/ unchanged at the root, plus for each older version its tree under
// /vX.Y/ without its _headers (Cloudflare reads only the root's), with its release.json; a combined
// _headers: latest's rules, then per older version a /vX.Y/* rule that replaces the policy with that
// version's own (its reviewed inline-script and style hashes) and sets X-Robots-Tag: noindex, and a
// /vX.Y/_astro/* rule with the immutable cache; and versions.json naming every version with its tag,
// docs commit, prefix and artefact SHA-256, latest's own artefact included (it is the next
// deployment's second record). Nothing else is added.
import { cpSync, mkdirSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import type { Dirent } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { parseHeaders, type HeaderRule } from './lib/headers-policy.ts';
import { report } from './lib/paths.ts';
import { readRegularFile } from './lib/regular-file.ts';
import { pack, readArchive, readEntries, sha256, treeEntries, unpack } from './lib/tar.ts';
import { compareVersions, parseVersion } from '../src/release-filter.ts';
import { brand, origins } from '../src/brand.ts';
import { networkFetcher } from './check-deployment.ts';
import { archivePrefix } from '../src/release.ts';

/** How many minor lines before the latest one keep their newest documented patch (Section 5.8). */
export const KEPT_OLDER_LINES = 2;
/** Cloudflare's limits of a _headers file (Section 8.4). */
export const MAX_RULES = 100;
export const MAX_LINE = 2000;
/** Files of a build that belong to the site's root only: they are dropped from an older version's tree. */
export const ROOT_ONLY = ['_headers', 'robots.txt'];
/** The largest served versions.json accepted (three entries need about 1 KiB). */
export const MAX_MANIFEST_BYTES = 64 * 1024;
const TAG = /^v\d+\.\d+\.\d+$/;
const SHA256 = /^[0-9a-f]{64}$/;
const COMMIT = /^[0-9a-f]{40}$/;

export interface ReleaseFile {
  tag: string | null;
  commit: string | null;
  buildDate?: string | null;
  preview: boolean;
  archive?: boolean;
  prefix?: string;
}

export interface VersionEntry {
  tag: string;
  commit: string | null;
  /** '/' for latest, '/vX.Y/' for an older version. */
  prefix: string;
  /** The release artefact (R's archived copy) and its SHA-256. */
  artefact: { file: string; sha256: string };
}

export interface VersionsManifest {
  latest: VersionEntry;
  versions: VersionEntry[];
}

/** The minor line of a tag: v0.3.2 -> 0.3. */
function line(tag: string): string {
  const [major, minor] = parseVersion(tag);
  return `${major}.${minor}`;
}

/** The release artefact's file name of a tag. */
export function artefactName(tag: string): string {
  if (!TAG.test(tag)) throw new Error(`not a release tag: ${tag}`);
  return `docs-site-${tag}.tar`;
}

/** The older releases to keep for `release`: the newest available tag of each of the previous lines. */
export function select(release: string, available: readonly string[]): string[] {
  const own = line(release);
  const newest = new Map<string, string>();
  for (const tag of available.filter((candidate) => TAG.test(candidate) && compareVersions(candidate, release) < 0)) {
    const key = line(tag);
    if (key === own) continue;
    const current = newest.get(key);
    if (current === undefined || compareVersions(tag, current) > 0) newest.set(key, tag);
  }
  return [...newest.values()].sort(compareVersions).reverse().slice(0, KEPT_OLDER_LINES);
}

/** The tags that a served versions.json names (its latest and its older versions). */
export function servedTags(served: VersionsManifest): string[] {
  return [served.latest?.tag, ...(served.versions ?? []).map((entry) => entry.tag)]
    .filter((tag): tag is string => typeof tag === 'string' && TAG.test(tag));
}

/** The older versions that a build of `release` keeps when `served` is what production serves. */
export function keptFromServed(release: string, served: VersionsManifest): string[] {
  return select(release, servedTags(served));
}

type Json = Record<string, unknown>;

function isObject(value: unknown): value is Json {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function hasExactly(value: unknown, keys: readonly string[]): value is Json {
  return isObject(value) && Object.keys(value).length === keys.length && keys.every((key) => Object.hasOwn(value, key));
}

/**
 * A copy of validated text, rebuilt character by character from a constant alphabet: the result holds
 * no character of its input, only the alphabet's, so what is written is what was validated.
 */
function rebuilt(text: string, alphabet: string): string {
  let copy = '';
  for (let index = 0; index < text.length; index += 1) copy += alphabet.charAt(alphabet.indexOf(text.charAt(index)));
  return copy;
}

function versionEntry(value: unknown, where: string, prefix: (tag: string) => string): VersionEntry {
  if (!hasExactly(value, ['tag', 'commit', 'prefix', 'artefact'])) throw new Error(`${where} must be an object with exactly tag, commit, prefix and artefact`);
  const { tag: rawTag, commit: rawCommit, prefix: rawPrefix, artefact: rawArtefact } = value;
  if (typeof rawTag !== 'string' || !TAG.test(rawTag)) throw new Error(`${where}.tag is not a release tag vX.Y.Z`);
  const tag = rebuilt(rawTag, 'v0123456789.');
  if (rawCommit !== null && (typeof rawCommit !== 'string' || !COMMIT.test(rawCommit))) {
    throw new Error(`${where}.commit is neither null nor a 40-character commit SHA`);
  }
  if (rawPrefix !== prefix(tag)) throw new Error(`${where}.prefix must be ${prefix(tag)}`);
  if (!hasExactly(rawArtefact, ['file', 'sha256'])) throw new Error(`${where}.artefact must be an object with exactly file and sha256`);
  if (rawArtefact.file !== artefactName(tag)) throw new Error(`${where}.artefact.file must be ${artefactName(tag)}`);
  if (typeof rawArtefact.sha256 !== 'string' || !SHA256.test(rawArtefact.sha256)) throw new Error(`${where}.artefact.sha256 is not a SHA-256`);
  return {
    tag,
    commit: rawCommit === null ? null : rebuilt(rawCommit, '0123456789abcdef'),
    prefix: prefix(tag),
    artefact: { file: artefactName(tag), sha256: rebuilt(rawArtefact.sha256, '0123456789abcdef') },
  };
}

/**
 * Parses a served versions.json strictly (CodeQL js/http-to-file-access): at most MAX_MANIFEST_BYTES;
 * exactly latest and versions; every entry exactly the VersionEntry shape, its prefix and artefact
 * file those of its tag (latest at /, an older version under /vX.Y/); at most KEPT_OLDER_LINES older
 * versions, each older than latest, and no minor line twice. Returns a new object built only from the
 * validated values; anything else throws.
 */
export function parseVersionsManifest(body: Buffer, source: string): VersionsManifest {
  if (body.length > MAX_MANIFEST_BYTES) throw new Error(`versions: ${source} has ${body.length} bytes, at most ${MAX_MANIFEST_BYTES}`);
  let value: unknown;
  try {
    value = JSON.parse(body.toString('utf8'));
  } catch (error) {
    throw new Error(`versions: ${source} is not JSON`, { cause: error });
  }
  try {
    if (!hasExactly(value, ['latest', 'versions'])) throw new Error(`${source} must be an object with exactly latest and versions`);
    if (!Array.isArray(value.versions)) throw new Error(`${source}: versions must be an array`);
    if (value.versions.length > KEPT_OLDER_LINES) {
      throw new Error(`${source}: versions has ${value.versions.length} entries, at most ${KEPT_OLDER_LINES}`);
    }
    const latest = versionEntry(value.latest, `${source}: latest`, () => '/');
    const versions = value.versions.map((entry: unknown, index) => versionEntry(entry, `${source}: versions[${index}]`, (tag) => `${archivePrefix(tag)}/`));
    const lines = new Set([line(latest.tag)]);
    versions.forEach((entry, index) => {
      if (lines.has(line(entry.tag))) throw new Error(`${source} names the line ${line(entry.tag)} twice`);
      lines.add(line(entry.tag));
      if (compareVersions(entry.tag, latest.tag) >= 0) {
        throw new Error(`${source}: versions[${index}] (${entry.tag}) is not older than latest (${latest.tag})`);
      }
    });
    return { latest, versions };
  } catch (error) {
    throw new Error(`versions: ${(error as Error).message}`, { cause: error });
  }
}

/** The served versions.json that the build job wrote with `served` (--served-manifest), parsed strictly. */
function readServedManifest(file: string): VersionsManifest {
  const content = readRegularFile(file);
  if (content === null) throw new Error(`${file} does not exist or is not a regular file`);
  return parseVersionsManifest(content, file);
}

function readJson(file: string): unknown {
  const content = readRegularFile(file);
  if (content === null) throw new Error(`${file} does not exist or is not a regular file`);
  return JSON.parse(content.toString('utf8'));
}

/** The Content-Security-Policy that a tree's own _headers sets on /* (an older version's reviewed policy). */
export function pagePolicy(headers: string): string {
  const rule = parseHeaders(headers).find((entry) => entry.pattern === '/*');
  const policies = rule?.set.filter(([name]) => name.toLowerCase() === 'content-security-policy') ?? [];
  if (policies.length !== 1) throw new Error('the _headers file has no single Content-Security-Policy on /*');
  return policies[0]![1];
}

/** The combined _headers: latest's rules, then the rules of each older version (see the header). */
export function combinedHeaders(latest: string, older: readonly { prefix: string; policy: string }[]): string {
  const blocks = older.map(({ prefix, policy }) => [
    `${prefix}*`, '  ! Content-Security-Policy', '  ! X-Robots-Tag', `  Content-Security-Policy: ${policy}`, '  X-Robots-Tag: noindex',
    `${prefix}_astro/*`, '  ! Cache-Control', '  Cache-Control: public, max-age=31536000, immutable',
  ].join('\n'));
  return [latest.trimEnd(), ...blocks].join('\n') + '\n';
}

/** Cloudflare's limits of a _headers file. */
export function headersLimitProblems(headers: string): string[] {
  const problems: string[] = [];
  headers.split('\n').forEach((text, index) => {
    if (text.length > MAX_LINE) problems.push(`versions: _headers line ${index + 1} has ${text.length} characters (Cloudflare allows ${MAX_LINE})`);
  });
  const rules: HeaderRule[] = parseHeaders(headers);
  if (rules.length > MAX_RULES) problems.push(`versions: _headers has ${rules.length} rules (Cloudflare allows ${MAX_RULES})`);
  return problems;
}

/**
 * The files of a tree that would make Cloudflare Pages run code or read a configuration instead of
 * serving static files (Section 8.6): a _worker.js file or directory, _routes.json, a _redirects
 * file (redirects the upload does not show; security review L1), a functions/ directory at the root,
 * any wrangler.* file, and an .npmrc. Paths relative to the tree, directories with a trailing slash,
 * sorted.
 */
export function forbiddenFiles(directory: string): string[] {
  const found: string[] = [];
  const walk = (current: string, relative: string) => {
    for (const entry of readdirSync(current, { withFileTypes: true }) as Dirent[]) {
      const name = relative === '' ? entry.name : `${relative}/${entry.name}`;
      const forbidden = entry.name === '_worker.js' || entry.name === '_routes.json' || entry.name === '_redirects' || /^wrangler\./.test(entry.name)
        || entry.name === '.npmrc' || (relative === '' && entry.name === 'functions' && entry.isDirectory());
      if (forbidden) found.push(entry.isDirectory() ? `${name}/` : name);
      else if (entry.isDirectory()) walk(path.join(current, entry.name), name);
    }
  };
  walk(directory, '');
  return found.sort();
}

/** Packs a tree (deterministically) after refusing server code; writes FILE and FILE.sha256. */
export function packTree(directory: string, file: string): { file: string; sha256: string } {
  const forbidden = forbiddenFiles(directory);
  if (forbidden.length > 0) throw new Error(`versions: the tree refuses ${forbidden.join(', ')} (server code or configuration)`);
  const archive = pack(treeEntries(directory));
  const digest = sha256(archive);
  mkdirSync(path.dirname(file), { recursive: true });
  writeFileSync(file, archive);
  writeFileSync(`${file}.sha256`, `${digest}  ${path.basename(file)}\n`);
  return { file, sha256: digest };
}

/** What servedManifest() needs of a response (scripts/check-deployment.ts's fetcher has this shape). */
export interface ManifestResponse {
  status: number;
  headers: Map<string, string[]>;
  body: Buffer;
}

/**
 * The versions.json that the current production deployment serves (the second record of every older
 * artefact, Section 8.3), read from the project's production pages.dev host: a 200 answer, or a
 * redirect to the same path on the docs host (D-DD27's Bulk Redirect) and that host's 200 answer.
 * null when there is no deployment with a versions.json yet (404). Any other answer, or a redirect
 * anywhere else, throws.
 */
export async function servedManifest(pagesOrigin: string, docsOrigin: string,
  fetcher: (url: string) => Promise<ManifestResponse>): Promise<VersionsManifest | null> {
  let url = `${pagesOrigin}/versions.json`;
  let response = await fetcher(url);
  if ([301, 302, 307, 308].includes(response.status)) {
    const location = response.headers.get('location')?.[0] ?? '';
    if (location !== `${docsOrigin}/versions.json`) throw new Error(`versions: ${url} redirects to ${location}, not to ${docsOrigin}/versions.json`);
    url = location;
    response = await fetcher(url);
  }
  if (response.status === 404) return null;
  if (response.status !== 200) throw new Error(`versions: ${url} answers ${response.status}`);
  return parseVersionsManifest(response.body, url);
}

/** Unpacks an upload after checking its SHA-256 and refusing server code (the deploy and check jobs). */
export function unpackChecked(file: string, expected: string, directory: string): void {
  const archive = readArchive(file);
  if (!SHA256.test(expected) || sha256(archive) !== expected) throw new Error(`versions: ${file} does not have the SHA-256 ${expected}`);
  unpack(archive, directory);
  const forbidden = forbiddenFiles(directory);
  if (forbidden.length > 0) throw new Error(`versions: ${file} holds ${forbidden.join(', ')} (server code or configuration)`);
}

/** The checks of an older version's artefact: its two hash records and its release.json. */
export function olderProblems(tag: string, archive: Buffer, recorded: string, served: VersionsManifest | null,
  release: ReleaseFile | null): string[] {
  const problems: string[] = [];
  const actual = sha256(archive);
  if (!SHA256.test(recorded) || recorded !== actual) problems.push(`versions: ${tag}: the artefact's SHA-256 ${actual} differs from its .sha256 file`);
  if (served === null) {
    problems.push(`versions: ${tag}: no served versions.json to check its artefact against (the first deployment keeps no older version)`);
  } else {
    const entry = [served.latest, ...served.versions].find((candidate) => candidate.tag === tag);
    if (entry === undefined) problems.push(`versions: ${tag}: the served versions.json does not record it`);
    else if (entry.artefact.sha256 !== actual) problems.push(`versions: ${tag}: the artefact's SHA-256 ${actual} differs from the served versions.json's ${entry.artefact.sha256}`);
  }
  if (release === null) {
    problems.push(`versions: ${tag}: the artefact has no release.json`);
  } else if (release.tag !== tag || release.preview !== false || release.archive !== true || release.prefix !== archivePrefix(tag)) {
    problems.push(`versions: ${tag}: the artefact's release.json does not name the archived copy of ${tag} under ${archivePrefix(tag)}/`);
  }
  return problems;
}

/** The problems of a combined tree: one release.json per version naming its tag and commit, and the rest. */
export function checkCombined(directory: string): string[] {
  const problems: string[] = forbiddenFiles(directory).map((file) => `versions: the tree has ${file} (server code or configuration)`);
  let manifest: VersionsManifest;
  let root: ReleaseFile;
  try {
    manifest = readJson(path.join(directory, 'versions.json')) as VersionsManifest;
    root = readJson(path.join(directory, 'release.json')) as ReleaseFile;
  } catch (error) {
    return [`versions: ${(error as Error).message}`];
  }
  if (root.preview !== false || root.archive === true || root.tag !== manifest.latest?.tag || root.commit !== manifest.latest?.commit
    || manifest.latest?.prefix !== '/') {
    problems.push('versions: the root release.json and versions.json do not name the same latest release and docs commit');
  }
  const entries = [manifest.latest, ...(manifest.versions ?? [])];
  for (const entry of entries) {
    if (entry === undefined || !TAG.test(entry.tag) || !SHA256.test(entry.artefact?.sha256 ?? '') || entry.artefact?.file !== artefactName(entry.tag)) {
      problems.push(`versions: versions.json has an invalid entry ${JSON.stringify(entry)}`);
    }
  }
  const prefixes = new Set((manifest.versions ?? []).map((entry) => entry.prefix));
  for (const name of readdirSync(directory).filter((name) => /^v\d+\.\d+$/.test(name))) {
    if (!prefixes.has(`/${name}/`)) problems.push(`versions: the tree has /${name}/, which versions.json does not list`);
  }
  for (const entry of manifest.versions ?? []) {
    const subtree = path.join(directory, entry.prefix.replace(/^\/|\/$/g, ''));
    if (entry.prefix !== `${archivePrefix(entry.tag)}/`) problems.push(`versions: ${entry.tag} must be under ${archivePrefix(entry.tag)}/, not ${entry.prefix}`);
    let release: ReleaseFile | null = null;
    try {
      release = readJson(path.join(subtree, 'release.json')) as ReleaseFile;
    } catch {
      problems.push(`versions: ${entry.prefix} has no release.json`);
    }
    if (release !== null && (release.tag !== entry.tag || release.commit !== entry.commit || release.archive !== true)) {
      problems.push(`versions: ${entry.prefix}release.json does not name ${entry.tag} and its docs commit`);
    }
    for (const name of ROOT_ONLY) {
      if (readRegularFile(path.join(subtree, name)) !== null) problems.push(`versions: ${entry.prefix}${name} must not exist (root only)`);
    }
  }
  const headers = readRegularFile(path.join(directory, '_headers'));
  if (headers === null) {
    problems.push('versions: the tree has no _headers');
  } else {
    const text = headers.toString('utf8');
    problems.push(...headersLimitProblems(text));
    const rules = parseHeaders(text);
    for (const entry of manifest.versions ?? []) {
      const rule = rules.find((candidate) => candidate.pattern === `${entry.prefix}*`);
      const names = rule?.set.map(([name]) => name.toLowerCase()) ?? [];
      if (rule === undefined || !rule.remove.includes('content-security-policy') || !names.includes('content-security-policy')
        || !rule.set.some(([name, value]) => name.toLowerCase() === 'x-robots-tag' && value === 'noindex')) {
        problems.push(`versions: _headers has no rule ${entry.prefix}* that sets that version's policy and noindex`);
      }
    }
  }
  return problems;
}

export interface AssembleOptions {
  latest: string;
  archive: string;
  older?: string;
  servedManifest?: string;
  out: string;
  artefact: string;
}

/** Packs R's artefact and writes the combined tree; returns the problems (nothing is written on any). */
export function assemble(options: AssembleOptions): { problems: string[]; manifest?: VersionsManifest } {
  const problems: string[] = [];
  const latest = readJson(path.join(options.latest, 'release.json')) as ReleaseFile;
  const archived = readJson(path.join(options.archive, 'release.json')) as ReleaseFile;
  if (latest.preview !== false || latest.archive === true || latest.tag === null || !TAG.test(latest.tag)) {
    return { problems: ['versions: --latest is not the build of a release at the root'] };
  }
  const release = latest.tag;
  if (archived.tag !== release || archived.commit !== latest.commit || archived.archive !== true || archived.prefix !== archivePrefix(release)) {
    return { problems: [`versions: --archive is not the archived copy of ${release} from the same docs commit`] };
  }
  let served: VersionsManifest | null;
  try {
    served = options.servedManifest ? readServedManifest(options.servedManifest) : null;
  } catch (error) {
    return { problems: [(error as Error).message] };
  }
  for (const [name, directory] of [['--latest', options.latest], ['--archive', options.archive]] as const) {
    const forbidden = forbiddenFiles(directory);
    if (forbidden.length > 0) return { problems: [`versions: ${name} has ${forbidden.join(', ')} (server code or configuration)`] };
  }
  const artefact = pack(treeEntries(options.archive));
  const artefactSha = sha256(artefact);
  const older: { entry: VersionEntry; archive: Buffer; policy: string }[] = [];
  for (const file of options.older ? readdirSync(options.older).filter((name) => name.endsWith('.tar')).sort() : []) {
    const tag = /^docs-site-(v\d+\.\d+\.\d+)\.tar$/.exec(file)?.[1];
    if (tag === undefined) {
      problems.push(`versions: ${file} is not a release artefact docs-site-vX.Y.Z.tar`);
      continue;
    }
    if (compareVersions(tag, release) >= 0 || line(tag) === line(release)) {
      problems.push(`versions: ${tag} is not an earlier minor line than ${release}`);
      continue;
    }
    const archive = readArchive(path.join(options.older!, file));
    const recorded = (readRegularFile(path.join(options.older!, `${file}.sha256`))?.toString('utf8') ?? '').trim().split(/\s+/)[0] ?? '';
    let entries;
    try {
      // readEntries() refuses links, unsafe paths and malformed archives (scripts/lib/tar.ts).
      entries = new Map(readEntries(archive).map((entry) => [entry.path, entry]));
    } catch (error) {
      problems.push(`versions: ${tag}: ${(error as Error).message}`);
      continue;
    }
    const releaseEntry = entries.get('release.json');
    const ownRelease = releaseEntry?.data ? JSON.parse(releaseEntry.data.toString('utf8')) as ReleaseFile : null;
    problems.push(...olderProblems(tag, archive, recorded, served, ownRelease));
    const headersEntry = entries.get('_headers');
    let policy = '';
    try {
      policy = pagePolicy(headersEntry?.data?.toString('utf8') ?? '');
    } catch (error) {
      problems.push(`versions: ${tag}: ${(error as Error).message}`);
    }
    older.push({ entry: { tag, commit: ownRelease?.commit ?? null, prefix: `${archivePrefix(tag)}/`, artefact: { file, sha256: sha256(archive) } }, archive, policy });
  }
  const lines = older.map(({ entry }) => line(entry.tag));
  for (const duplicate of lines.filter((value, index) => lines.indexOf(value) !== index)) problems.push(`versions: two artefacts of the line ${duplicate}`);
  if (older.length > KEPT_OLDER_LINES) problems.push(`versions: ${older.length} older versions, at most ${KEPT_OLDER_LINES} are kept`);
  // The served deployment decides what is kept: exactly what select() derives from the versions it
  // serves, and never an R older than its latest (a backport does not replace the latest documentation).
  if (served !== null) {
    if (served.latest?.tag && TAG.test(served.latest.tag) && compareVersions(release, served.latest.tag) < 0) {
      return { problems: [`versions: ${release} is older than the served latest release ${served.latest.tag}; a backport never replaces the latest documentation`] };
    }
    const expected = keptFromServed(release, served);
    const provided = older.map(({ entry }) => entry.tag).sort(compareVersions);
    if (provided.length === 0 && expected.length > 0) {
      for (const tag of expected) problems.push(`versions: the served deployment keeps ${tag}, so this build must keep it too; its artefact is missing`);
    } else if (JSON.stringify(provided) !== JSON.stringify([...expected].sort(compareVersions))) {
      problems.push(`versions: the older versions must be exactly [${[...expected].sort(compareVersions).join(', ')}] (from the served versions.json), got [${provided.join(', ')}]`);
    }
  }
  if (problems.length > 0) return { problems };

  rmSync(options.out, { recursive: true, force: true });
  cpSync(options.latest, options.out, { recursive: true });
  for (const { entry, archive } of older) {
    const subtree = path.join(options.out, entry.prefix.replace(/^\/|\/$/g, ''));
    unpack(archive, subtree);
    for (const name of ROOT_ONLY) rmSync(path.join(subtree, name), { force: true });
  }
  const latestHeaders = readRegularFile(path.join(options.latest, '_headers'))?.toString('utf8') ?? '';
  writeFileSync(path.join(options.out, '_headers'), combinedHeaders(latestHeaders,
    older.map(({ entry, policy }) => ({ prefix: entry.prefix, policy }))));
  const manifest: VersionsManifest = {
    latest: { tag: release, commit: latest.commit, prefix: '/', artefact: { file: artefactName(release), sha256: artefactSha } },
    versions: older.map(({ entry }) => entry).sort((first, second) => compareVersions(second.tag, first.tag)),
  };
  writeFileSync(path.join(options.out, 'versions.json'), JSON.stringify(manifest, null, 2) + '\n');
  mkdirSync(path.dirname(options.artefact), { recursive: true });
  writeFileSync(options.artefact, artefact);
  writeFileSync(`${options.artefact}.sha256`, `${artefactSha}  ${path.basename(options.artefact)}\n`);
  return { problems: checkCombined(options.out), manifest };
}

export async function main(argv: string[] = process.argv.slice(2)): Promise<number> {
  const [command, ...rest] = argv;
  if (command === 'select') {
    const { values } = parseArgs({ args: rest, options: {
      release: { type: 'string' }, available: { type: 'string' }, 'served-manifest': { type: 'string' },
    } });
    if (!values.release || !TAG.test(values.release)) return report('versions', ['versions: select needs --release vX.Y.Z']);
    if ((values.available === undefined) === (values['served-manifest'] === undefined)) {
      return report('versions', ['versions: select needs exactly one of --available and --served-manifest']);
    }
    let kept: string[];
    try {
      kept = values['served-manifest'] !== undefined
        ? keptFromServed(values.release, readServedManifest(values['served-manifest']))
        : select(values.release, values.available!.split(',').map((tag) => tag.trim()).filter(Boolean));
    } catch (error) {
      return report('versions', [(error as Error).message]);
    }
    for (const tag of kept) console.log(tag);
    return 0;
  }
  if (command === 'assemble') {
    const { values } = parseArgs({ args: rest, options: {
      latest: { type: 'string' }, archive: { type: 'string' }, older: { type: 'string' }, 'served-manifest': { type: 'string' },
      out: { type: 'string' }, artefact: { type: 'string' },
    } });
    if (!values.latest || !values.archive || !values.out || !values.artefact) {
      return report('versions', ['versions: assemble needs --latest, --archive, --out and --artefact']);
    }
    const { problems, manifest } = assemble({ latest: values.latest, archive: values.archive, older: values.older,
      servedManifest: values['served-manifest'], out: values.out, artefact: values.artefact });
    if (manifest) {
      console.log(`versions: latest ${manifest.latest.tag} (artefact ${manifest.latest.artefact.sha256}), `
        + `older ${manifest.versions.map((entry) => entry.tag).join(', ') || 'none'}`);
    }
    return report('versions', problems);
  }
  if (command === 'pack') {
    const { values } = parseArgs({ args: rest, options: { dir: { type: 'string' }, out: { type: 'string' } } });
    if (!values.dir || !values.out) return report('versions', ['versions: pack needs --dir and --out']);
    try {
      console.log(packTree(values.dir, values.out).sha256);
    } catch (error) {
      return report('versions', [(error as Error).message]);
    }
    return 0;
  }
  if (command === 'served') {
    const { values } = parseArgs({ args: rest, options: { out: { type: 'string' } } });
    if (!values.out) return report('versions', ['versions: served needs --out']);
    // servedManifest() returns a new object built only from the validated values (parseVersionsManifest).
    const manifest = await servedManifest(`https://${brand.pagesProject}.pages.dev`, origins.docs, networkFetcher);
    if (manifest === null) {
      console.log('versions: no deployment serves a versions.json yet');
      return 0;
    }
    writeFileSync(values.out, JSON.stringify(manifest, null, 2) + '\n');
    console.log(`versions: the served versions.json names ${manifest.latest?.tag} as latest`);
    return 0;
  }
  if (command === 'unpack') {
    const { values } = parseArgs({ args: rest, options: { archive: { type: 'string' }, sha256: { type: 'string' }, out: { type: 'string' } } });
    if (!values.archive || !values.sha256 || !values.out) return report('versions', ['versions: unpack needs --archive, --sha256 and --out']);
    try {
      unpackChecked(values.archive, values.sha256, values.out);
    } catch (error) {
      return report('versions', [(error as Error).message]);
    }
    return 0;
  }
  if (command === 'check') {
    const { values } = parseArgs({ args: rest, options: { dir: { type: 'string' } } });
    if (!values.dir) return report('versions', ['versions: check needs --dir']);
    return report('versions', checkCombined(values.dir));
  }
  return report('versions', [`versions: unknown command ${JSON.stringify(command)} (select, assemble, check, pack, served or unpack)`]);
}

if (import.meta.main) {
  process.exitCode = await main();
}
