// CSP hash generation and the header-file check (docs/DEVELOPER_DOCS_PLAN.md Section 9, D-DD14).
//
// Usage (from docs-site/, after the build): node scripts/csp.ts [--dist DIR] [--write-expected]
//
// Hashes every inline <script> and every distinct style attribute of dist/**/*.html (SHA-256,
// base64), compares both sets with the reviewed sets in csp-inline.json, and writes dist/_headers
// from src/headers.template with the script hashes in script-src and the style-attribute hashes,
// with 'unsafe-hashes', in style-src (the measured exception of Section 9: Starlight and Expressive
// Code emit style attributes that build.inlineStylesheets cannot remove). Fails when a set differs
// from the reviewed one (an upgrade or a new page that changes them needs a reviewed update: rerun
// with --write-expected and review the diff), when a page has an inline <style> element, an inline
// event handler or a javascript: URL, when _headers differs in any way from the policy of
// scripts/lib/headers-policy.ts (a directive's source list, a header's value, a missing or an extra
// header or rule), when a header line exceeds Cloudflare's 2,000
// characters or the file its 100 rules (then the style exception needs a reviewed decision; the
// plan's fallback is style-src 'unsafe-inline', never automatic), or when the build carries a
// Content-Security-Policy <meta> element (the header must be the only policy).
import { createHash } from 'node:crypto';
import { existsSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { releaseInfo } from '../src/release.ts';
import { ASSET_CACHE_CONTROL, ASSET_PATTERN, expectedPageHeaders, headerSetProblems, pagesDevPatterns, parseHeaders } from './lib/headers-policy.ts';
import { brand } from '../src/brand.ts';
import { SITE_ROOT, report } from './lib/paths.ts';

export const MAX_LINE = 2000;
export const MAX_RULES = 100;

export interface InlineScript {
  hash: string;
  pages: string[];
  preview: string;
}

/** The distinct inline scripts of a set of HTML documents. */
export function inlineScripts(pages: Record<string, string>): InlineScript[] {
  const scripts = new Map<string, InlineScript>();
  for (const [page, html] of Object.entries(pages)) {
    for (const match of html.matchAll(/<script\b(?![^>]*\bsrc=)[^>]*>([\s\S]*?)<\/script>/gi)) {
      const body = match[1] ?? '';
      const hash = `sha256-${createHash('sha256').update(body, 'utf8').digest('base64')}`;
      const entry = scripts.get(hash) ?? { hash, pages: [], preview: body.trim().replace(/\s+/g, ' ').slice(0, 80) };
      if (!entry.pages.includes(page)) entry.pages.push(page);
      scripts.set(hash, entry);
    }
  }
  return [...scripts.values()].sort((first, second) => first.hash.localeCompare(second.hash));
}

function decodeAttribute(value: string): string {
  return value.replace(/&quot;/g, '"').replace(/&#39;|&#x27;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>')
    .replace(/&amp;/g, '&');
}

/** The distinct style attribute values of a set of HTML documents, with their hashes. */
export function styleAttributes(pages: Record<string, string>): InlineScript[] {
  const styles = new Map<string, InlineScript>();
  for (const [page, html] of Object.entries(pages)) {
    for (const match of html.matchAll(/<[a-z][^>]*?\sstyle=(?:"([^"]*)"|'([^']*)')/gi)) {
      const value = decodeAttribute(match[1] ?? match[2] ?? '');
      const hash = `sha256-${createHash('sha256').update(value, 'utf8').digest('base64')}`;
      const entry = styles.get(hash) ?? { hash, pages: [], preview: value.slice(0, 80) };
      if (!entry.pages.includes(page)) entry.pages.push(page);
      styles.set(hash, entry);
    }
  }
  return [...styles.values()].sort((first, second) => first.hash.localeCompare(second.hash));
}

/** Problems a hash-based policy cannot fix: inline event handlers, javascript: URLs, meta policies. */
export function markupProblems(pages: Record<string, string>): string[] {
  const problems: string[] = [];
  for (const [page, html] of Object.entries(pages)) {
    for (const match of html.matchAll(/<[a-z][^>]*\s(on[a-z]+)\s*=/gi)) {
      problems.push(`csp: ${page} has an inline event handler attribute ${match[1]}`);
    }
    if (/\b(?:href|src|action)\s*=\s*["']?\s*javascript:/i.test(html)) {
      problems.push(`csp: ${page} has a javascript: URL`);
    }
    if (/<style\b/i.test(html)) {
      problems.push(`csp: ${page} has an inline <style> element (build.inlineStylesheets must stay 'never')`);
    }
    if (/<meta[^>]+http-equiv=["']?content-security-policy/i.test(html)) {
      problems.push(`csp: ${page} carries a Content-Security-Policy meta element; the header must be the only policy`);
    }
  }
  return problems;
}

/** The _headers text from the template. */
export function renderHeaders(template: string, scriptHashes: string[], styleHashes: string[], preview: boolean): string {
  const quoted = (hashes: string[]) => hashes.map((hash) => `'${hash}'`).join(' ');
  const lines = template.split('\n').filter((line) => !line.startsWith('#'));
  return lines.map((line) => line.replace('__SCRIPT_HASHES__', quoted(scriptHashes))
    .replace('__STYLE_ATTRIBUTE_HASHES__', quoted(styleHashes)).replace('__PAGES_PROJECT__', brand.pagesProject))
    .flatMap((line) => (line === '__ROBOTS__' ? (preview ? ['  X-Robots-Tag: noindex'] : []) : [line]))
    .join('\n').replace(/\n{3,}/g, '\n\n').trim() + '\n';
}

/**
 * Problems of a rendered _headers file: Cloudflare's limits, and exactly the rules of Section 9
 * (scripts/lib/headers-policy.ts): "/*" sets exactly the reviewed headers, with the policy's every
 * directive at exactly its sources plus the reviewed hashes, and "/_astro/*" only replaces
 * Cache-Control with the immutable value.
 */
export function headerProblems(headers: string, scriptHashes: readonly string[], styleHashes: readonly string[],
  preview: boolean): string[] {
  const problems: string[] = [];
  const lines = headers.split('\n');
  for (const [index, line] of lines.entries()) {
    if (line.length > MAX_LINE) {
      problems.push(`csp: _headers line ${index + 1} has ${line.length} characters (Cloudflare allows ${MAX_LINE})`);
    }
  }
  const rules = parseHeaders(headers);
  if (rules.length > MAX_RULES) {
    problems.push(`csp: _headers has ${rules.length} rules (Cloudflare allows ${MAX_RULES})`);
  }
  const patterns = rules.map((rule) => rule.pattern);
  const expectedPatterns = ['/*', ASSET_PATTERN, ...pagesDevPatterns(brand.pagesProject)];
  if (JSON.stringify(patterns) !== JSON.stringify(expectedPatterns)) {
    problems.push(`csp: _headers must have exactly the rules ${expectedPatterns.join(', ')}, found ${patterns.join(', ') || 'none'}`);
  }
  // Every pages.dev host of the project is noindex whatever the build (Section 8.4, step DD.5).
  for (const pattern of pagesDevPatterns(brand.pagesProject)) {
    const host = rules.find((rule) => rule.pattern === pattern);
    if (host && (JSON.stringify(host.remove) !== '["x-robots-tag"]' || JSON.stringify(host.set) !== '[["X-Robots-Tag","noindex"]]')) {
      problems.push(`csp: ${pattern} must only replace X-Robots-Tag with noindex`);
    }
  }
  const page = rules.find((rule) => rule.pattern === '/*');
  if (page) {
    const names = page.set.map(([name]) => name.toLowerCase());
    for (const name of names.filter((name, index) => names.indexOf(name) !== index)) {
      problems.push(`csp: /* sets ${name} twice`);
    }
    if (page.remove.length > 0) problems.push(`csp: /* removes ${page.remove.join(', ')}`);
    const actual = new Map(page.set.map(([name, value]) => [name.toLowerCase(), value]));
    problems.push(...headerSetProblems(actual, expectedPageHeaders(scriptHashes, styleHashes, preview), scriptHashes,
      styleHashes, 'csp: /*', true));
  }
  const assets = rules.find((rule) => rule.pattern === ASSET_PATTERN);
  if (assets && (JSON.stringify(assets.remove) !== '["cache-control"]'
      || JSON.stringify(assets.set) !== JSON.stringify([['Cache-Control', ASSET_CACHE_CONTROL]]))) {
    problems.push(`csp: ${ASSET_PATTERN} must only replace Cache-Control with "${ASSET_CACHE_CONTROL}"`);
  }
  return problems;
}

function htmlPages(dist: string): Record<string, string> {
  if (!existsSync(dist)) return {};
  return Object.fromEntries(readdirSync(dist, { withFileTypes: true, recursive: true })
    .filter((entry) => entry.isFile() && entry.name.endsWith('.html'))
    .map((entry) => {
      const file = path.join(entry.parentPath, entry.name);
      return [path.relative(dist, file).split(path.sep).join('/'), readFileSync(file, 'utf8')];
    }));
}

export function main(argv: string[] = process.argv.slice(2)): number {
  const { values } = parseArgs({ args: argv, options: {
    dist: { type: 'string', default: path.join(SITE_ROOT, 'dist') },
    'write-expected': { type: 'boolean', default: false },
  } });
  const pages = htmlPages(values.dist);
  if (Object.keys(pages).length === 0) {
    return report('csp', [`csp: no built HTML under ${values.dist}; build the site first`]);
  }
  const scripts = inlineScripts(pages);
  const styles = styleAttributes(pages);
  const expectedFile = path.join(SITE_ROOT, 'csp-inline.json');
  if (values['write-expected']) {
    writeFileSync(expectedFile, JSON.stringify({
      $comment: 'Reviewed inline scripts and style attributes of the built site (scripts/csp.ts). Regenerate with --write-expected and review every change: each script hash may run on every page.',
      scripts: scripts.map(({ hash, preview }) => ({ hash, preview })),
      styleAttributes: styles.map(({ hash, preview }) => ({ hash, preview })),
    }, null, 2) + '\n');
  }
  const expected = JSON.parse(readFileSync(expectedFile, 'utf8')) as { scripts: { hash: string }[]; styleAttributes: { hash: string }[] };
  const problems = markupProblems(pages);
  for (const [kind, found, reviewed] of [['inline script', scripts, expected.scripts], ['style attribute', styles, expected.styleAttributes]] as const) {
    const reviewedHashes = reviewed.map((entry) => entry.hash);
    for (const item of found.filter((item) => !reviewedHashes.includes(item.hash))) {
      problems.push(`csp: unreviewed ${kind} ${item.hash} on ${item.pages.join(', ')}: ${item.preview}`);
    }
    for (const hash of reviewedHashes.filter((hash) => !found.some((item) => item.hash === hash))) {
      problems.push(`csp: reviewed ${kind} ${hash} no longer occurs; remove it from csp-inline.json`);
    }
  }
  // Only the latest release after the launch is indexed (src/launch.ts; Sections 8.3, 8.4 and 10).
  const release = releaseInfo();
  const noindex = !release.indexable;
  const headers = renderHeaders(readFileSync(path.join(SITE_ROOT, 'src', 'headers.template'), 'utf8'),
    scripts.map((script) => script.hash), styles.map((style) => style.hash), noindex);
  problems.push(...headerProblems(headers, scripts.map((script) => script.hash), styles.map((style) => style.hash), noindex));
  writeFileSync(path.join(values.dist, '_headers'), headers);
  const longest = Math.max(...headers.split('\n').map((line) => line.length));
  console.log(`csp: ${scripts.length} inline scripts and ${styles.length} style attributes hashed; `
    + `longest _headers line ${longest} of ${MAX_LINE} characters`);
  return report('csp', problems);
}

if (import.meta.main) {
  process.exitCode = main();
}
