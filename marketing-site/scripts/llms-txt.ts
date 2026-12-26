// The marketing site's llms.txt index (decision MW-Q30 of 2026-12-16; format: the llms.txt proposal
// v2.1 of llmstxt.org, read on 2026-12-16). The developer documentation publishes its own index.
//
// Usage (from marketing-site/; npm run build runs the first form, npm run gates the second):
//   node scripts/llms-txt.ts [--dist dist]                 write dist/llms.txt while indexing is on
//   node scripts/llms-txt.ts --check [--dist dist]         the gate
//   node scripts/llms-txt.ts --preview FILE [--dist dist]  write the index the launch would publish to FILE
//
// The index is generated after `astro build` from the built pages and the site's page manifest,
// src/config/site.ts (its brand values come from the shared registry, brand/README.md, "The marketing
// site"): LISTED_SECTIONS lists the primary navigation and the
// private-beta pages, UNLISTED_ROUTES gives every other route its reason, and every route needs one
// of the two (test/llms.test.ts). Each entry is its built page's title (without the brand suffix),
// meta description and og:url, so the index publishes no text the pages do not already publish; the
// H1 is the product name and the summary the home page's description (the registry's
// marketing.description).
//
// The file is written only while `indexing.marketing` is true (MW-D22; false until the launch), never
// with the reserved .invalid origin, never while a built page or _headers still says noindex (MW-Q30:
// published only while the site is indexed; scripts/check-metadata.ts holds the rule), and never
// before a post-deploy check requests every listed URL (POST_DEPLOY_CHECK, MW.5). The gate refuses an
// llms.txt while indexing is off and a missing or stale one while it is on, and validates on every
// build the index the launch would publish: the format, links only to built, listed pages on the
// site's origin whose paths name nothing internal or unpublished, the forbidden list (a registered
// claim shown verbatim passes, as on the pages), the publication scanner and the brand-host rule
// (scripts/check-publication.ts). A published index is also scanned by check-publication,
// check-links and the Trivy secret scan with the rest of dist/.
import { existsSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { readRegularFile } from '../../docs-site/scripts/lib/regular-file.ts';
import { metadataOrigin } from '../src/config/deployment.ts';
import { brand, indexing, navigation, publicHosts, routes } from '../src/config/site.ts';
import { indexingProblems, readHeaders } from './check-metadata.ts';
import { brandHostProblems, publicationProblems, type Context } from './check-publication.ts';
import { distFiles, distPages, report } from './lib/dist.ts';
import { forbiddenIn } from './lib/forbidden.ts';

export const LLMS_FILE = 'llms.txt';
/** The index stays small enough to read whole (the proposal's aim). */
export const MAX_BYTES = 16 * 1024;

/** The listed pages, by section, in order. */
export const LISTED_SECTIONS: readonly { heading: string; routes: readonly string[] }[] = [
  { heading: 'Product', routes: navigation.map((item) => item.href) },
  { heading: 'Private beta', routes: [routes.earlyAccess, routes.designPartners] },
];

/** The site's other routes, never listed, each with its reason. */
export const UNLISTED_ROUTES: Readonly<Record<string, string>> = {
  [routes.home]: 'the index itself introduces the site, and its summary is the home page description',
  // Re-decided at the launch: list them, or record here why not.
  [routes.privacy]: 'the privacy notice waits until the MW.8 legal text is published',
  [routes.terms]: 'the terms of use wait until the MW.8 legal text is published',
  [routes.checkEmail]: 'a utility page reached after submitting the waitlist form',
  [routes.confirm]: 'a utility page reached from a waitlist confirmation email',
  [routes.manage]: 'a utility page reached from a waitlist management email',
};

/**
 * The deploy check that requests every URL of the published llms.txt and expects 200 (MW-Q30: every
 * listed URL exists and is publicly accessible), relative to marketing-site/. While it is null no
 * build can turn indexing on; MW.5 names scripts/check-deployment.ts, the check marketing-deploy.yml
 * runs after every deploy, which requests every URL of a published index and expects 200.
 */
export const POST_DEPLOY_CHECK: string | null = 'scripts/check-deployment.ts';

/** An import of parseIndex from this module, so the check reads the index this generator writes. */
const READS_INDEX = /^\s*import\s*\{[^}]*\bparseIndex\b[^}]*\}\s*from\s*['"]\.\/llms-txt\.ts['"]/m;

/**
 * The launch prerequisites of the index that are not met yet, relative to the site's directory `root`.
 * This is a tripwire, not a proof: it needs the named check to exist and to import parseIndex from
 * this module (outside a comment). That the check requests every listed URL and expects 200 is for
 * the review of the MW.5 change to confirm.
 */
export function launchPrerequisites(postDeployCheck: string | null, root: string): string[] {
  if (postDeployCheck === null) {
    return ['llms: no post-deploy check requests every llms.txt URL yet (MW.5); indexing stays off until one does (POST_DEPLOY_CHECK)'];
  }
  const file = path.join(root, postDeployCheck);
  if (!existsSync(file)) return [`llms: the post-deploy check ${postDeployCheck} does not exist`];
  const code = readFileSync(file, 'utf8').replace(/\/\*[\s\S]*?\*\//g, '').replace(/^\s*\/\/.*$/gm, '');
  return READS_INDEX.test(code) ? [] : [`llms: the post-deploy check ${postDeployCheck} does not import parseIndex from ./llms-txt.ts`];
}

/** A path segment that names material the index must never list, whatever the manifest says. */
const DENIED_PATH = /(?:runbook|staging|internal|private|preview|draft|unpublished|console|admin)/i;

export interface Site {
  /** The H1: the product name. */
  title: string;
  /** The site's origin, https://host without a path. */
  origin: string;
}

export interface Entry {
  title: string;
  url: string;
  description: string;
}

export interface Section {
  heading: string;
  entries: Entry[];
}

export interface LlmsIndex {
  title: string;
  summary: string;
  sections: Section[];
}

export interface Options {
  site: Site;
  sections: readonly { heading: string; routes: readonly string[] }[];
  /** indexing.marketing of the brand source (MW-D22). */
  indexable: boolean;
  /** The publication scanner's context: the released contract text and paths. */
  publication: Context;
  publicHosts: readonly string[];
  /** The brand domain: no host under it but the public hosts may appear. */
  domain: string;
  /** The registered claims: a description that is one, verbatim, keeps its honest negatives. */
  claims: readonly { id: string; text: string }[];
  /** The registered sentences of allowed-phrases.json. */
  allowed: readonly string[];
  /** Unmet launch prerequisites (launchPrerequisites): while any remains, no index is published. */
  prerequisites?: readonly string[];
  check?: boolean;
}

function decode(text: string): string {
  return text.replace(/&(?:#x([0-9a-f]{1,6})|#(\d{1,7})|(amp|lt|gt|quot|apos));/gi, (reference, hex: string | undefined, decimal: string | undefined, name: string | undefined) => {
    if (name !== undefined) return ({ amp: '&', lt: '<', gt: '>', quot: '"', apos: "'" } as Record<string, string>)[name.toLowerCase()]!;
    const codePoint = hex !== undefined ? Number.parseInt(hex, 16) : Number(decimal);
    return codePoint > 0 && codePoint <= 0x10ffff && !(codePoint >= 0xd800 && codePoint <= 0xdfff) ? String.fromCodePoint(codePoint) : reference;
  });
}

/** A built page's title (without the " | product" suffix of src/layouts/Base.astro), description and URL. */
export function pageMeta(html: string, productName: string): { title: string; description: string; url: string } | null {
  const head = html.split(/<\/head>/i, 1)[0] ?? '';
  const attribute = (pattern: RegExp) => {
    const value = pattern.exec(head)?.[1];
    return value === undefined ? null : decode(value).replace(/\s+/g, ' ').trim();
  };
  const title = attribute(/<meta property="og:title" content="([^"]*)"/);
  const description = attribute(/<meta name="description" content="([^"]*)"/);
  const url = attribute(/<meta property="og:url" content="([^"]*)"/);
  if (!title || !description || !url) return null;
  const suffix = ` | ${productName}`;
  return { title: title.endsWith(suffix) ? title.slice(0, -suffix.length) : title, description, url };
}

function readPage(dist: string, route: string): string | null {
  const file = path.join(dist, ...route.split('/').filter(Boolean), 'index.html');
  return existsSync(file) ? readFileSync(file, 'utf8') : null;
}

/** The index of a built tree, with a problem for each page it cannot list as it should. */
export function buildIndex(dist: string, options: Options): { index: LlmsIndex; problems: string[] } {
  const problems: string[] = [];
  const known = new Set<string>(Object.values(routes));
  const home = readPage(dist, routes.home);
  const homeMeta = home === null ? null : pageMeta(home, options.site.title);
  if (homeMeta === null) problems.push('llms: the home page was not built or has no description for the summary');
  const sections = options.sections.map((section) => ({
    heading: section.heading,
    entries: section.routes.flatMap((route): Entry[] => {
      if (!known.has(route)) {
        problems.push(`llms: ${route} is not a route of the site (src/config/site.ts)`);
        return [];
      }
      if (route in UNLISTED_ROUTES) {
        problems.push(`llms: ${route} is excluded from the index: ${UNLISTED_ROUTES[route]}`);
        return [];
      }
      const html = readPage(dist, route);
      if (html === null) {
        problems.push(`llms: ${route} was not built`);
        return [];
      }
      const meta = pageMeta(html, options.site.title);
      if (meta === null) {
        problems.push(`llms: ${route} has no og:title, meta description or og:url`);
        return [];
      }
      const url = `${options.site.origin}${route}`;
      if (meta.url !== url) {
        problems.push(`llms: the page URL ${meta.url} is not ${url}`);
        return [];
      }
      // A description that only repeats the title tells a reader nothing the link text does not.
      return [{ title: meta.title, url, description: meta.description === meta.title ? '' : meta.description }];
    }),
  })).filter((section) => section.entries.length > 0);
  return { index: { title: options.site.title, summary: homeMeta?.description ?? '', sections }, problems };
}

function escapeLinkText(text: string): string {
  return text.replace(/[\\[\]]/g, (character) => `\\${character}`);
}

/** The index as llms.txt markdown: H1, blockquote, then one H2 section with a file list each. */
export function render(index: LlmsIndex): string {
  const blocks = [`# ${index.title}`, `> ${index.summary}`];
  for (const section of index.sections) {
    blocks.push(`## ${section.heading}`);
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
    if (item === null) problems.push(`llms: line ${line + 1} is not a file-list item: ${current.slice(0, 80)}`);
    else section.entries.push({ title: item[1]!.replace(/\\(.)/g, '$1'), url: item[2]!, description: item[3] ?? '' });
  }
  return { index, problems };
}

/** The gate's rules for one index text (see the header). */
export function indexProblems(text: string, context: Options & { routes: ReadonlySet<string>; built: ReadonlySet<string> }): string[] {
  const { index, problems } = parseIndex(text);
  const origin = context.site.origin;
  for (const entry of index.sections.flatMap((section) => section.entries)) {
    let url: URL;
    try {
      url = new URL(entry.url);
    } catch {
      problems.push(`llms: ${entry.url} is not an absolute URL`);
      continue;
    }
    if (url.origin !== origin || !entry.url.startsWith(`${origin}/`)) {
      problems.push(`llms: ${entry.url} is not on ${origin}`);
      continue;
    }
    if (url.search !== '' || url.hash !== '' || /[?#]/.test(entry.url)) {
      problems.push(`llms: ${entry.url} has a query or fragment`);
      continue;
    }
    if (DENIED_PATH.test(url.pathname)) problems.push(`llms: ${entry.url} names internal or unpublished material`);
    if (!context.routes.has(url.pathname)) problems.push(`llms: ${entry.url} is not a published page of the site`);
    else if (!context.built.has(url.pathname)) problems.push(`llms: ${entry.url} does not resolve to a built page`);
  }
  // The forbidden list over the prose, block by block, as scripts/check-forbidden.ts reads the pages.
  const claims = new Set(context.claims.map((claim) => claim.text));
  const allowed = new Set(context.allowed);
  const blocks = [index.title, index.summary, ...index.sections.flatMap((section) => [section.heading,
    ...section.entries.flatMap((entry) => [entry.title, entry.description])])].filter(Boolean);
  for (const block of blocks.filter((candidate) => !claims.has(candidate) && !allowed.has(candidate))) {
    for (const hit of forbiddenIn(block)) problems.push(`llms: forbidden (${hit.why}) "${hit.match}" in "${block}"`);
  }
  const files = { [`/${LLMS_FILE}`]: text };
  problems.push(...publicationProblems(files, context.publication).map((problem) => `llms: ${problem}`));
  problems.push(...brandHostProblems(files, context.domain, context.publicHosts).map((problem) => `llms: ${problem}`));
  return problems;
}

/** The index that the build in `dist` publishes while indexing is on, and every problem of it. */
export function generate(dist: string, options: Options): { text: string; problems: string[] } {
  const { index, problems } = buildIndex(dist, options);
  const text = render(index);
  const listed = new Set(options.sections.flatMap((section) => section.routes).filter((route) => !(route in UNLISTED_ROUTES)));
  const built = new Set([...listed].filter((route) => readPage(dist, route) !== null));
  return { text, problems: [...problems, ...indexProblems(text, { ...options, routes: listed, built })] };
}

/**
 * The build step (writes dist/llms.txt only while indexing is on and the origin is the site's own,
 * and refuses to write an index with a problem) or, with `check`, the gate. Returns the problems.
 */
export function emit(dist: string, options: Options): string[] {
  const file = path.join(dist, LLMS_FILE);
  const reserved = new URL(options.site.origin).hostname.endsWith('.invalid')
    ? [`llms: the site still has the reserved .invalid origin ${options.site.origin}; set its own origin before indexing`] : [];
  // MW-Q30: the index is published only while the site itself is indexed, so no page and no
  // _headers rule of this build may still say noindex.
  const noindex = () => indexingProblems(true, distPages(dist), readHeaders(dist)).map((problem) => `llms: ${problem}`);
  const unmet = options.prerequisites ?? [];
  if (!options.check) {
    if (!options.indexable) {
      rmSync(file, { force: true });
      return [];
    }
    const { text, problems } = generate(dist, options);
    const all = [...unmet, ...reserved, ...noindex(), ...problems];
    if (all.length === 0) writeFileSync(file, text);
    return all;
  }
  const { text, problems } = generate(dist, options);
  // Read once: what is compared is the file that was found.
  const published = readRegularFile(file);
  if (!options.indexable) return [...(published !== null || existsSync(file) ? [`llms: ${LLMS_FILE} is published while indexing is off`] : []), ...problems];
  if (published === null) problems.push(`llms: dist has no ${LLMS_FILE} although indexing is on`);
  else if (published.toString('utf8') !== text) problems.push(`llms: ${LLMS_FILE} differs from the index generated from this build`);
  return [...unmet, ...reserved, ...noindex(), ...problems];
}

if (import.meta.main) {
  const { values } = parseArgs({ options: {
    dist: { type: 'string', default: 'dist' },
    check: { type: 'boolean', default: false },
    preview: { type: 'string' },
  } });
  const dist = path.resolve(values.dist);
  if (distFiles(dist).length === 0) throw new Error(`${dist} is empty; build the site first`);
  const { loadRef } = await import('./sync-contract.ts');
  const { contractFile } = await import('../src/content/contract.ts');
  const { claimEntries } = await import('./registry.ts');
  const { allowedSentences } = await import('./check-ledger.ts');
  const options: Options = {
    site: { title: brand.productName, origin: metadataOrigin }, sections: LISTED_SECTIONS, indexable: indexing.marketing,
    publication: { published: loadRef().files.map((name) => contractFile(name)).join('\n'), publishedPaths: loadRef().files },
    publicHosts, domain: brand.domain, claims: claimEntries(), allowed: allowedSentences(),
    prerequisites: launchPrerequisites(POST_DEPLOY_CHECK, path.resolve(import.meta.dirname, '..')), check: values.check,
  };
  if (values.preview !== undefined) {
    const target = path.resolve(values.preview);
    if (!path.relative(dist, target).startsWith('..')) throw new Error(`the preview ${target} must lie outside ${dist}`);
    const { text, problems } = generate(dist, options);
    writeFileSync(target, text);
    process.exitCode = report('llms-txt', problems);
  } else {
    const problems = emit(dist, options);
    if (!values.check && problems.length === 0) {
      console.log(existsSync(path.join(dist, LLMS_FILE)) ? `llms-txt: wrote ${LLMS_FILE}` : `llms-txt: indexing is off; no ${LLMS_FILE}`);
    }
    process.exitCode = report('llms-txt', problems);
  }
}
