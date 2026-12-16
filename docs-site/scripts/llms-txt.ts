// The llms.txt index of the developer documentation (decision MW-Q30 of 2026-12-16, which supersedes
// Q-DD13; format: the llms.txt proposal v2.1 of llmstxt.org, read on 2026-12-16).
//
// Usage (from docs-site/; npm run build runs the first form, npm run gates the second):
//   node scripts/llms-txt.ts [--dist DIR]                 write DIR/llms.txt when the build is indexable
//   node scripts/llms-txt.ts --check [--dist DIR]         the gate
//   node scripts/llms-txt.ts --preview FILE [--dist DIR]  write the index the build would publish to FILE
//
// The index is generated after `astro build` from the built site and the public page manifest:
// public-sources.json decides which pages may be listed (its pages in the build's release and its
// generated API reference routes), the sidebar (src/navigation.ts) their grouping and order, and each
// built page its entry: its og:title, its meta description and its canonical URL, so the index states
// nothing that the pages do not already publish. The quickstart and the pages on the API reference,
// authentication, webhook signatures, retries, idempotency and replay come first (PRIORITY_ROUTES);
// the H1 and the summary are the brand registry's site title and description (src/brand.ts). The
// home page, the error page and the per-release changelog entries are not listed.
//
// The file is written only when dist/release.json says the build is indexable (src/release.ts: the
// latest release at the root after the launch, src/launch.ts), so every build before the launch,
// every preview and every archived copy has none. The gate refuses an llms.txt in a build that is
// not indexable, a missing or stale one in a build that is, and, on every build, an index that the
// launch would publish with: a link off the docs origin, with a query or fragment, to a route the
// manifest does not publish in this release or that was not built, or whose path names internal or
// unpublished material (runbooks, staging, beta, previews); a text outside the format; a forbidden
// claim (scripts/check-claims.ts); or anything the publication scanner refuses (scripts/scan-dist.ts:
// internal paths and hosts, addresses, secret shapes). The published file then also passes the
// scanner, the allowlist's output list, the link check (scripts/check-docs-site-links.py), the Trivy
// secret scan of the uploaded tree and the post-deploy check, which requests every listed URL.
import { existsSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { brand, origins } from '../src/brand.ts';
import { sidebar as siteSidebar } from '../src/navigation.ts';
import { routeOf } from './check-allowlist.ts';
import { forbiddenClaims } from './check-claims.ts';
import { decodeEntities } from './lib/html.ts';
import { SITE_ROOT, report } from './lib/paths.ts';
import { readRegularFile } from './lib/regular-file.ts';
import { builtTag, loadPublicSources, pagesInRelease, type PublicSources } from './lib/sources.ts';
import { context as scanContext, scanFiles, type ScanContext } from './scan-dist.ts';

export const LLMS_FILE = 'llms.txt';
/** The index stays small enough to read whole (the proposal's aim); about 6 KB today. */
export const MAX_BYTES = 16 * 1024;

/** Listed first, in this order (MW-Q30: quickstart, API reference, authentication, signatures, retries, idempotency, replay). */
export const PRIORITY_ROUTES: readonly string[] = [
  '/quickstart/',
  '/api/',
  '/api/authentication/',
  '/concepts/webhook-signatures/',
  '/guides/verify-signatures/',
  '/concepts/retries-and-duplicates/',
  '/api/idempotency/',
  '/concepts/events-and-idempotency/',
  '/concepts/replay-and-dead-letters/',
  '/api/replay/replay-delivery/',
];
const PRIORITY_HEADING = 'Start here';
const PRIORITY_SUMMARY = 'The quickstart, then the API reference and the pages on authentication, webhook signatures, retries, idempotency and replay.';
/** The section of the sidebar's top-level pages outside a group (the changelog, support). */
const OTHER_HEADING = 'Other pages';
/** Routes never listed: the home page (the index itself introduces the site) and the error page. */
const UNLISTED = new Set(['/', '/404.html']);
/** A path segment that names material the index must never list, whatever the manifest says. */
const DENIED_PATH = /(?:runbook|staging|internal|private|beta|preview|draft|unpublished|console|admin)/i;

export interface NavigationItem {
  label: string;
  slug?: string;
  link?: string;
  items?: NavigationItem[];
}

export interface Site {
  /** The H1: the site title of the brand registry. */
  title: string;
  /** The blockquote: the site description of the brand registry. */
  summary: string;
  /** The docs origin, https://host without a path. */
  origin: string;
}

export interface Entry {
  title: string;
  url: string;
  description: string;
}

export interface Section {
  heading: string;
  summary?: string;
  entries: Entry[];
}

export interface LlmsIndex {
  title: string;
  summary: string;
  sections: Section[];
}

export interface Options {
  sidebar: NavigationItem[];
  sources: PublicSources;
  /** The root the manifest's page files resolve from (pagesInRelease); undefined for docs-site/'s own. */
  root?: string;
  site: Site;
  scan: ScanContext;
  /** The registered sentences of claims.json that may contain a forbidden phrase. */
  allowedPhrases: readonly string[];
  /** Run the gate instead of writing the file. */
  check?: boolean;
}

export const SITE: Site = { title: brand.siteTitle, summary: brand.siteDescription, origin: origins.docs };

/** What a built page's head says about it; null when its og:title, description or canonical link is missing. */
export function pageMeta(html: string): { title: string; description: string; canonical: string } | null {
  const head = html.split(/<\/head>/i, 1)[0] ?? '';
  const attribute = (pattern: RegExp) => {
    const value = pattern.exec(head)?.[1];
    return value === undefined ? null : decodeEntities(value).replace(/\s+/g, ' ').trim();
  };
  const title = attribute(/<meta property="og:title" content="([^"]*)"/);
  const description = attribute(/<meta name="description" content="([^"]*)"/);
  const canonical = attribute(/<link rel="canonical" href="([^"]*)"/);
  return title && description && canonical ? { title, description, canonical } : null;
}

function leafRoute(item: NavigationItem): string {
  return item.link ?? `/${item.slug}/`;
}

function leaves(items: readonly NavigationItem[]): string[] {
  return items.flatMap((item) => (item.items === undefined ? [leafRoute(item)] : leaves(item.items)));
}

/** dist/a/b/index.html for /a/b/, dist/index.html for /. */
function pageFile(dist: string, route: string): string {
  return route.endsWith('/') ? path.join(dist, ...route.split('/').filter(Boolean), 'index.html') : path.join(dist, ...route.split('/').filter(Boolean));
}

function walk(directory: string): string[] {
  return readdirSync(directory, { withFileTypes: true, recursive: true }).filter((entry) => entry.isFile())
    .map((entry) => path.relative(directory, path.join(entry.parentPath, entry.name)).split(path.sep).join('/'));
}

/** The routes the manifest publishes in the build's release, and every route it lists at all. */
function manifestRoutes(dist: string, options: Options): { inRelease: Set<string>; listed: Set<string> } {
  const tag = builtTag(dist);
  const generated = options.sources.generatedRoutes;
  return {
    inRelease: new Set([...pagesInRelease(options.sources, tag, options.root).map((page) => page.route), ...generated]),
    listed: new Set([...options.sources.pages.map((page) => page.route), ...generated]),
  };
}

/** The index of a built tree (see the header), with a problem for each page it cannot list as it should. */
export function buildIndex(dist: string, options: Options): { index: LlmsIndex; problems: string[] } {
  const problems: string[] = [];
  const { inRelease, listed } = manifestRoutes(dist, options);
  const entries = new Map<string, Entry>();
  const entryOf = (route: string): Entry | null => {
    if (entries.has(route)) return entries.get(route)!;
    if (!listed.has(route)) {
      problems.push(`llms: the sidebar's ${route} is not a page of the public page manifest`);
      return null;
    }
    // A page outside the build's release (its since and until) is not built and not listed.
    if (!inRelease.has(route) || UNLISTED.has(route)) return null;
    const html = readRegularFile(pageFile(dist, route));
    if (html === null) {
      problems.push(`llms: ${route} was not built`);
      return null;
    }
    const meta = pageMeta(html.toString('utf8'));
    if (meta === null) {
      problems.push(`llms: ${route} has no og:title, meta description or canonical link`);
      return null;
    }
    const url = `${options.site.origin}${route}`;
    if (meta.canonical !== url) {
      problems.push(`llms: the canonical URL ${meta.canonical} is not ${url}`);
      return null;
    }
    const entry = { title: meta.title, url, description: meta.description };
    entries.set(route, entry);
    return entry;
  };
  const listedOnce = new Set<string>();
  const take = (routes: readonly string[]): Entry[] => routes.flatMap((route) => {
    if (listedOnce.has(route)) return [];
    const entry = entryOf(route);
    if (entry === null) return [];
    listedOnce.add(route);
    return [entry];
  });
  const sidebarRoutes = new Set(leaves(options.sidebar));
  const sections: Section[] = [{ heading: PRIORITY_HEADING, summary: PRIORITY_SUMMARY,
    entries: take(PRIORITY_ROUTES.filter((route) => sidebarRoutes.has(route))) }];
  for (const item of options.sidebar.filter((candidate) => candidate.items !== undefined)) {
    sections.push({ heading: item.label, entries: take(leaves(item.items!)) });
  }
  sections.push({ heading: OTHER_HEADING, entries: take(options.sidebar.filter((item) => item.items === undefined).map(leafRoute)) });
  return { index: { title: options.site.title, summary: options.site.summary, sections: sections.filter((section) => section.entries.length > 0) },
    problems };
}

function escapeLinkText(text: string): string {
  return text.replace(/[\\[\]]/g, (character) => `\\${character}`);
}

/** The index as llms.txt markdown: H1, blockquote, then one H2 section with a file list each. */
export function render(index: LlmsIndex): string {
  const blocks = [`# ${index.title}`, `> ${index.summary}`];
  for (const section of index.sections) {
    blocks.push(`## ${section.heading}`);
    if (section.summary !== undefined) blocks.push(section.summary);
    blocks.push(section.entries.map((entry) => `- [${escapeLinkText(entry.title)}](${entry.url})${entry.description ? `: ${entry.description}` : ''}`).join('\n'));
  }
  return `${blocks.join('\n\n')}\n`;
}

const ITEM = /^- \[((?:\\.|[^\]\\])+)\]\(([^()\s]+)\)(?:: (.+))?$/;

/** Reads llms.txt markdown back, with a problem for every line outside the format render() writes. */
export function parseIndex(text: string): { index: LlmsIndex; problems: string[] } {
  const problems: string[] = [];
  if (Buffer.byteLength(text, 'utf8') > MAX_BYTES) problems.push(`llms: the index has more than ${MAX_BYTES} bytes`);
  if (!text.endsWith('\n')) problems.push('llms: the index must end with a line break');
  const lines = text.replace(/\n$/, '').split('\n');
  const index: LlmsIndex = { title: '', summary: '', sections: [] };
  const title = /^# (\S.*)$/.exec(lines[0] ?? '');
  if (title === null) problems.push('llms: the first line must be an H1 title');
  else index.title = title[1]!;
  let line = 1;
  while (line < lines.length && lines[line] === '') line++;
  const summary = /^> (\S.*)$/.exec(lines[line] ?? '');
  if (summary === null) problems.push('llms: a blockquote summary must follow the title');
  else {
    index.summary = summary[1]!;
    line++;
  }
  let section: Section | null = null;
  for (; line < lines.length; line++) {
    const current = lines[line]!;
    if (current === '') continue;
    const heading = /^## (\S.*)$/.exec(current);
    if (heading !== null) {
      section = { heading: heading[1]!, entries: [] };
      index.sections.push(section);
      continue;
    }
    if (section === null) {
      problems.push(`llms: line ${line + 1} lies before the first section (the index has no details block): ${current.slice(0, 80)}`);
      continue;
    }
    const item = ITEM.exec(current);
    if (item !== null) {
      section.entries.push({ title: item[1]!.replace(/\\(.)/g, '$1'), url: item[2]!, description: item[3] ?? '' });
    } else if (section.entries.length === 0 && section.summary === undefined && !/^[-#>*]/.test(current)) {
      section.summary = current;
    } else {
      problems.push(`llms: line ${line + 1} is not a file-list item: ${current.slice(0, 80)}`);
    }
  }
  return { index, problems };
}

export interface IndexContext {
  origin: string;
  /** The routes the manifest publishes in this build. */
  routes: ReadonlySet<string>;
  /** The routes of the built tree. */
  built: ReadonlySet<string>;
  scan: ScanContext;
  allowedPhrases: readonly string[];
}

/** The gate's rules for one index text (see the header). */
export function indexProblems(text: string, context: IndexContext): string[] {
  const { index, problems } = parseIndex(text);
  for (const entry of index.sections.flatMap((section) => section.entries)) {
    let url: URL;
    try {
      url = new URL(entry.url);
    } catch {
      problems.push(`llms: ${entry.url} is not an absolute URL`);
      continue;
    }
    if (url.origin !== context.origin || !entry.url.startsWith(`${context.origin}/`)) {
      problems.push(`llms: ${entry.url} is not on ${context.origin}`);
      continue;
    }
    if (url.search !== '' || url.hash !== '' || entry.url.includes('?') || entry.url.includes('#')) {
      problems.push(`llms: ${entry.url} has a query or fragment`);
      continue;
    }
    if (DENIED_PATH.test(url.pathname)) problems.push(`llms: ${entry.url} names internal or unpublished material`);
    if (!context.routes.has(url.pathname) || UNLISTED.has(url.pathname)) {
      problems.push(`llms: ${entry.url} is not a published page of this build`);
    } else if (!context.built.has(url.pathname)) {
      problems.push(`llms: ${entry.url} does not resolve to a built page`);
    }
  }
  // The claims gate reads the prose: the title, the summaries and every entry's title and description.
  const prose = [index.title, index.summary, ...index.sections.flatMap((section) => [section.heading, section.summary ?? '',
    ...section.entries.flatMap((entry) => [entry.title, entry.description])])].filter(Boolean).join('\n\n');
  problems.push(...forbiddenClaims(prose, context.allowedPhrases).map((problem) => `llms: forbidden claim ${problem}`));
  problems.push(...scanFiles([{ name: LLMS_FILE, bytes: Buffer.from(text, 'utf8'), kind: 'content' }], context.scan)
    .map((problem) => `llms: ${problem}`));
  return problems;
}

/** The index that the build in `dist` publishes when it is indexable, and every problem of it. */
export function generate(dist: string, options: Options): { text: string; problems: string[] } {
  const { index, problems } = buildIndex(dist, options);
  const text = render(index);
  const built = new Set(walk(dist).filter((file) => file.endsWith('.html')).map(routeOf));
  const { inRelease } = manifestRoutes(dist, options);
  return { text, problems: [...problems, ...indexProblems(text, { origin: options.site.origin, routes: inRelease, built,
    scan: options.scan, allowedPhrases: options.allowedPhrases })] };
}

/** What dist/release.json says: whether the build is indexable and whether it is an archived copy. */
function releaseOf(dist: string): { indexable: boolean; archive: boolean } {
  const content = readRegularFile(path.join(dist, 'release.json'));
  if (content === null) throw new Error(`${dist} has no release.json; build the site first`);
  const release = JSON.parse(content.toString('utf8')) as { indexable?: unknown; archive?: unknown };
  if (typeof release.indexable !== 'boolean') throw new Error(`${dist}/release.json does not say whether the build is indexable`);
  return { indexable: release.indexable, archive: release.archive === true };
}

/**
 * The build step (writes dist/llms.txt only into an indexable build, and refuses to write an index
 * with a problem) or, with `check`, the gate. Returns the problems.
 */
export function emit(dist: string, options: Options): string[] {
  const { indexable, archive } = releaseOf(dist);
  const file = path.join(dist, LLMS_FILE);
  if (!options.check) {
    if (!indexable) {
      rmSync(file, { force: true });
      return [];
    }
    const { text, problems } = generate(dist, options);
    if (problems.length === 0) writeFileSync(file, text);
    return problems;
  }
  // Read once through one descriptor (no check-then-read on the path, CodeQL js/file-system-race).
  const published = readRegularFile(file);
  if (!indexable) {
    const problems = published !== null || existsSync(file) ? [`llms: ${LLMS_FILE} is published by a build that is not indexable`] : [];
    // An archived copy's canonical links name the latest documentation; it never has an index.
    return archive ? problems : [...problems, ...generate(dist, options).problems];
  }
  const { text, problems } = generate(dist, options);
  if (published === null) problems.push(`llms: the indexable build has no ${LLMS_FILE}`);
  else if (published.toString('utf8') !== text) problems.push(`llms: ${LLMS_FILE} differs from the index generated from this build`);
  return problems;
}

export function main(argv: string[] = process.argv.slice(2)): number {
  const { values } = parseArgs({ args: argv, options: {
    dist: { type: 'string', default: path.join(SITE_ROOT, 'dist') },
    check: { type: 'boolean', default: false },
    preview: { type: 'string' },
  } });
  const dist = path.resolve(values.dist);
  const register = JSON.parse(readFileSync(path.join(SITE_ROOT, 'claims.json'), 'utf8')) as { allowedForbiddenPhrases: string[] };
  const options: Options = { sidebar: siteSidebar as NavigationItem[], sources: loadPublicSources(), site: SITE, scan: scanContext(),
    allowedPhrases: register.allowedForbiddenPhrases, check: values.check };
  if (values.preview !== undefined) {
    const target = path.resolve(values.preview);
    if (!path.relative(dist, target).startsWith('..')) return report('llms', [`llms: the preview ${target} must lie outside ${dist}`]);
    const { text, problems } = generate(dist, options);
    writeFileSync(target, text);
    return report('llms', problems);
  }
  const problems = emit(dist, options);
  if (!values.check && problems.length === 0) {
    console.log(existsSync(path.join(dist, LLMS_FILE)) ? `llms: wrote ${LLMS_FILE}` : `llms: the build is not indexable; no ${LLMS_FILE}`);
  }
  return report('llms', problems);
}

if (import.meta.main) {
  process.exitCode = main();
}
