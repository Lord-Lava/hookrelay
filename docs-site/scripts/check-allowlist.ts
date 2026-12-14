// The public-content allowlist check (docs/DEVELOPER_DOCS_PLAN.md Section 6.2, D-DD12).
//
// Usage (from docs-site/, after the build): node scripts/check-allowlist.ts [--dist DIR]
//
// Fails when: a content file is not listed in public-sources.json or a listed file is missing; a
// published or check-only repository file is missing; the built HTML routes differ from the listed
// routes of the build's release (a listed page outside its since and until range must not be built;
// dist/release.json names the release, Section 8.3); the build emits a non-HTML file outside the listed outputs; a content page imports a
// module outside docs-site/src/ and Starlight's components, or includes a sample the allowlist does
// not publish; a page links to a repository path other than the listed repository links (in
// particular anything under docs/ on GitHub), to a relative path outside the site, or to an
// external host outside the list (a link to one of the published contacts of src/brand.ts, the
// support address and the vulnerability-report form, is allowed exactly); a file under docs-site/public/ other than PUBLIC_FILES exists
// (Astro copies public/ into dist/ unchanged, so a file there could carry a third-party asset's
// name, such as pagefind/x.js, and get the scanner's lighter rules); a file under docs-site/src/assets/
// (images a page imports into the build, such as the dashboard tour's screenshots) is not published,
// is larger than IMAGE_MAX_BYTES, or its directory's files together pass IMAGE_DIRECTORY_MAX_BYTES.
import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { brand, contacts } from '../src/brand.ts';
import { REPO_ROOT, SITE_DIRECTORY, SITE_ROOT, report } from './lib/paths.ts';
import { readRegularFile } from './lib/regular-file.ts';
import { builtTag, loadPublicSources, pagesInRelease, type PublicSources } from './lib/sources.ts';

const CONTENT_DIRECTORY = `${SITE_DIRECTORY}/src/content/docs`;
const ASSETS_DIRECTORY = `${SITE_DIRECTORY}/src/assets`;
/** Section 10's limit of one image. */
export const IMAGE_MAX_BYTES = 200 * 1024;
/**
 * The images of one directory under src/assets/ together, such as the eight of the dashboard tour:
 * a reader who opens every screenshot of the tour page loads them all, and the page's first load,
 * with the first of them, stays within Section 10's 150 KB.
 */
export const IMAGE_DIRECTORY_MAX_BYTES = 120 * 1024;
/** The only files docs-site/public/ may hold (copied verbatim into dist/). */
export const PUBLIC_FILES: readonly string[] = [`${SITE_DIRECTORY}/public/favicon.svg`];
// A page may import Starlight's components and the site's own components (also nested ones, every
// segment a name, never . or ..), the brand module and the release module.
const ALLOWED_IMPORTS = /^(?:@astrojs\/starlight\/components|(?:\.\.?\/)+(?:components(?:\/[\w-][\w.-]*)+|brand\.ts|release\.ts))$/;
const REPOSITORY_URL = new RegExp(`^https://(?:github\\.com|raw\\.githubusercontent\\.com)/${brand.github.owner}/${brand.github.repository}(?:/|$)`, 'i');

function walk(directory: string): string[] {
  if (!existsSync(directory)) {
    return [];
  }
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    const full = path.join(directory, entry.name);
    return entry.isDirectory() ? walk(full) : [full];
  });
}

function toPosix(relative: string): string {
  return relative.split(path.sep).join('/');
}

/** The route of a built HTML file: dist/a/b/index.html -> /a/b/, dist/404.html -> /404.html. */
export function routeOf(relativeHtml: string): string {
  const posix = toPosix(relativeHtml);
  if (posix === 'index.html') {
    return '/';
  }
  return posix.endsWith('/index.html') ? `/${posix.slice(0, -'index.html'.length)}` : `/${posix}`;
}

function checkSourceFiles(sources: PublicSources, root: string, violations: string[]): void {
  const listed = new Set(sources.pages.map((page) => page.file));
  for (const file of walk(path.join(root, CONTENT_DIRECTORY))) {
    const relative = toPosix(path.relative(root, file));
    if (!listed.has(relative)) {
      violations.push(`allowlist: content file ${relative} is not listed in public-sources.json`);
    }
  }
  // Listed pages are checked by checkPageSources, which reads them.
  for (const file of sources.published) {
    if (!existsSync(path.join(root, file))) {
      violations.push(`allowlist: listed file ${file} does not exist`);
    }
  }
  for (const entry of sources.checkOnly) {
    if (!existsSync(path.join(root, entry))) {
      violations.push(`allowlist: check-only input ${entry} does not exist`);
    }
  }
  for (const file of walk(path.join(root, SITE_DIRECTORY, 'public'))) {
    const relative = toPosix(path.relative(root, file));
    if (!PUBLIC_FILES.includes(relative)) {
      violations.push(`allowlist: ${relative} is in public/, which may hold only ${PUBLIC_FILES.join(', ')}`);
    }
  }
  const directories = new Map<string, number>();
  for (const file of walk(path.join(root, ASSETS_DIRECTORY))) {
    const relative = toPosix(path.relative(root, file));
    if (!sources.published.includes(relative)) {
      violations.push(`allowlist: ${relative} is under src/assets/, which may hold only files public-sources.json publishes`);
    }
    const bytes = statSync(file).size;
    if (bytes > IMAGE_MAX_BYTES) {
      violations.push(`allowlist: ${relative} has ${bytes} bytes, more than an image's ${IMAGE_MAX_BYTES}`);
    }
    const directory = `${path.posix.dirname(relative)}/`;
    directories.set(directory, (directories.get(directory) ?? 0) + bytes);
  }
  for (const [directory, bytes] of [...directories].sort(([first], [second]) => first.localeCompare(second))) {
    if (bytes > IMAGE_DIRECTORY_MAX_BYTES) {
      violations.push(`allowlist: ${directory} holds ${bytes} bytes of images, more than ${IMAGE_DIRECTORY_MAX_BYTES}`);
    }
  }
  const routes = sources.pages.map((page) => page.route);
  for (const route of routes.filter((route, index) => routes.indexOf(route) !== index)) {
    violations.push(`allowlist: route ${route} is listed twice`);
  }
}

function checkPageSources(sources: PublicSources, root: string, violations: string[]): void {
  for (const page of sources.pages) {
    const content = readRegularFile(path.join(root, page.file));
    if (content === null) {
      violations.push(`allowlist: listed page ${page.file} does not exist or is not a regular file`);
      continue;
    }
    const text = content.toString('utf8');
    for (const match of text.matchAll(/^import\s[^'"]*['"]([^'"]+)['"]/gm)) {
      if (!ALLOWED_IMPORTS.test(match[1]!)) {
        violations.push(`allowlist: ${page.file} imports ${match[1]}, outside docs-site/src/ and Starlight's components`);
      }
    }
    for (const match of text.matchAll(/<Sample\b[^>]*\bpath="([^"]+)"/g)) {
      if (!sources.published.includes(match[1]!)) {
        violations.push(`allowlist: ${page.file} includes ${match[1]}, which public-sources.json does not publish`);
      }
    }
    for (const match of text.matchAll(/\]\(([^)\s]+)\)|href="([^"]+)"/g)) {
      const target = match[1] ?? match[2]!;
      if (/^(?:\.\.\/|\.\/)/.test(target) || /(?:^|\/)docs\/[\w./-]+\.(?:md|ya?ml)\b/.test(target)) {
        violations.push(`allowlist: ${page.file} links to ${target}, a repository path (only built routes and the listed repository links are allowed)`);
      }
    }
  }
}

/** Checks one link of a built page against the repository-link and external-host lists. */
export function linkProblem(href: string, sources: PublicSources): string | null {
  if (!/^[a-z][a-z0-9+.-]*:/i.test(href)) {
    return /(?:^|\/)docs\/[\w./-]+\.(?:md|ya?ml)\b/.test(href) ? `links to the repository path ${href}` : null;
  }
  // The published contacts of src/brand.ts (the support page, step DD.4): exactly the support
  // address as a mailto: link without parameters, and exactly the vulnerability-report form.
  if (/^mailto:/i.test(href)) {
    return href === `mailto:${contacts.support}` ? null : `links to ${href}, which is not the published support address`;
  }
  if (href === contacts.securityReport) {
    return null;
  }
  let url: URL;
  try {
    url = new URL(href);
  } catch {
    return `has an unparsable link ${href}`;
  }
  if (url.protocol !== 'https:') {
    return `links to ${href}, which is not https`;
  }
  if (REPOSITORY_URL.test(href)) {
    const allowed = sources.repositoryLinks.some((file) => url.pathname
      === `/${brand.github.owner}/${brand.github.repository}/blob/main/${file}`);
    return allowed ? null : `links into the repository (${href}); only ${sources.repositoryLinks.join(' and ')} may be linked`;
  }
  if (url.hostname === brand.hosts.docs) {
    return null;
  }
  return sources.externalHosts.includes(url.hostname) ? null : `links to the host ${url.hostname}, which is not on the external host list`;
}

function checkDist(sources: PublicSources, dist: string, root: string, violations: string[]): void {
  if (!existsSync(dist)) {
    violations.push(`allowlist: ${dist} does not exist; build the site first`);
    return;
  }
  const files = walk(dist).map((file) => toPosix(path.relative(dist, file)));
  // A page outside the build's release range (its since and until) must not be built (Section 8.3).
  let tag: string | null;
  try {
    tag = builtTag(dist);
  } catch (error) {
    violations.push(`allowlist: ${(error as Error).message}`);
    return;
  }
  const expectedRoutes = new Set([...pagesInRelease(sources, tag, root).map((page) => page.route), ...sources.generatedRoutes]);
  // A combined tree (step DD.4) holds kept older versions under /vX.Y/, listed in its versions.json:
  // each passed this check in its own release build, and its bytes are pinned by two SHA-256 records
  // (scripts/assemble-versions.ts). Its routes are its own; its other files must still be listed outputs.
  const manifest = readRegularFile(path.join(dist, 'versions.json'));
  const older = manifest === null ? [] : ((JSON.parse(manifest.toString('utf8')) as { versions?: { prefix: string }[] }).versions ?? [])
    .map((entry) => entry.prefix.replace(/^\/|\/$/g, ''));
  const inOlder = (file: string) => older.find((prefix) => file.startsWith(`${prefix}/`));
  const own = (file: string) => {
    const prefix = inOlder(file);
    return prefix === undefined ? file : file.slice(prefix.length + 1);
  };
  const builtRoutes = new Set(files.filter((file) => file.endsWith('.html') && inOlder(file) === undefined).map(routeOf));
  for (const route of builtRoutes) {
    if (!expectedRoutes.has(route)) {
      violations.push(`allowlist: the build emitted ${route}, which public-sources.json does not list`);
    }
  }
  for (const route of expectedRoutes) {
    if (!builtRoutes.has(route)) {
      violations.push(`allowlist: the listed route ${route} was not built`);
    }
  }
  for (const file of files.filter((file) => !file.endsWith('.html'))) {
    const relative = own(file);
    const allowed = sources.outputs.some((output) => (output.endsWith('/') ? relative.startsWith(output) : relative === output));
    if (!allowed) {
      violations.push(`allowlist: the build emitted ${file}, which is not a listed output`);
    }
  }
  for (const file of files.filter((file) => file.endsWith('.html'))) {
    const html = readFileSync(path.join(dist, file), 'utf8');
    for (const match of html.matchAll(/<a\b[^>]*\bhref="([^"]*)"/g)) {
      const problem = linkProblem(match[1]!.replaceAll('&amp;', '&'), sources);
      if (problem) {
        violations.push(`allowlist: ${file} ${problem}`);
      }
    }
  }
}

export function check(options: { root?: string; dist?: string; sources?: PublicSources } = {}): string[] {
  const root = options.root ?? REPO_ROOT;
  const sources = options.sources ?? loadPublicSources();
  const violations: string[] = [];
  checkSourceFiles(sources, root, violations);
  checkPageSources(sources, root, violations);
  checkDist(sources, options.dist ?? path.join(SITE_ROOT, 'dist'), root, violations);
  return violations;
}

export function main(argv: string[] = process.argv.slice(2)): number {
  const { values } = parseArgs({ args: argv, options: { dist: { type: 'string' } } });
  const dist = values.dist ? path.resolve(values.dist) : undefined;
  if (dist && !statSync(dist).isDirectory()) {
    throw new Error(`${dist} is not a directory`);
  }
  return report('allowlist', check({ dist }));
}

if (import.meta.main) {
  process.exitCode = main();
}
