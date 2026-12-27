// Every internal link (<a href>) and fragment of the built pages resolves, and no link leaves the
// site except to exactly an address of `external` in src/config/site.ts (plan COPY-4 and 6.2: an
// external link only once its decision lands). Also checks that every
// same-origin <link href> and <script src> names a built file, and, when the build publishes an
// llms.txt (scripts/llms-txt.ts, decision MW-Q30), that every link it lists is on the site's origin
// and resolves the same way.
// Usage (from marketing-site/, after the build): node scripts/check-links.ts [--dist dist]
import { existsSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { distFiles, distPages, report } from './lib/dist.ts';

function ids(html: string): Set<string> {
  return new Set([...html.matchAll(/\sid="([^"]+)"/g)].map((match) => match[1] ?? ''));
}

function pageFile(pathname: string, pages: Record<string, string>, files: Set<string>): string | null {
  for (const candidate of [pathname, `${pathname.replace(/\/$/, '')}/index.html`, `${pathname}.html`]) {
    if (candidate in pages || files.has(candidate)) return candidate;
  }
  return null;
}

export function linkProblems(pages: Record<string, string>, otherFiles: readonly string[], externalLinks: readonly string[] = []): string[] {
  const files = new Set([...Object.keys(pages), ...otherFiles]);
  const problems: string[] = [];
  for (const [page, html] of Object.entries(pages)) {
    for (const match of html.matchAll(/<a\b[^>]*\bhref="([^"]*)"/gi)) {
      const href = match[1] ?? '';
      if (/^[a-z][a-z0-9+.-]*:/i.test(href) || href.startsWith('//')) {
        if (!externalLinks.includes(href)) problems.push(`${page}: external link ${href}`);
        continue;
      }
      const [pathname = '', fragment] = href.split('#');
      const target = pathname === '' ? page : pageFile(pathname, pages, files);
      if (target === null) {
        problems.push(`${page}: ${href} does not resolve`);
        continue;
      }
      if (fragment && target in pages && !ids(pages[target] ?? '').has(fragment)) {
        problems.push(`${page}: ${href} has no target id "${fragment}"`);
      }
    }
    for (const match of html.matchAll(/<(?:link|script)\b[^>]*\b(?:href|src)="(\/[^"]*)"/gi)) {
      if (!files.has(match[1] ?? '')) problems.push(`${page}: ${match[1]} is not a built file`);
    }
  }
  return problems;
}

/** The problems of llms.txt's links: each an absolute URL on `origin` whose page and fragment resolve. */
export function llmsLinkProblems(index: string, pages: Record<string, string>, otherFiles: readonly string[], origin: string): string[] {
  const files = new Set([...Object.keys(pages), ...otherFiles]);
  const problems: string[] = [];
  for (const [, link = ''] of index.matchAll(/\]\(([^()\s]+)\)/g)) {
    if (!link.startsWith(`${origin}/`)) {
      problems.push(`/llms.txt: ${link} is not on the site origin ${origin}`);
      continue;
    }
    const [pathname = '', fragment] = link.slice(origin.length).split('#');
    const target = pageFile(pathname, pages, files);
    if (target === null) problems.push(`/llms.txt: ${link} does not resolve`);
    else if (fragment && target in pages && !ids(pages[target] ?? '').has(fragment)) problems.push(`/llms.txt: ${link} has no target id "${fragment}"`);
  }
  return problems;
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' } } });
  const root = path.resolve(values.dist);
  const index = path.join(root, 'llms.txt');
  const { metadataOrigin: siteOrigin } = await import('../src/config/deployment.ts');
  const { external } = await import('../src/config/site.ts');
  const externalLinks = Object.values(external).filter((link) => link !== null);
  process.exitCode = report('check-links', [...linkProblems(distPages(root), distFiles(root), externalLinks),
    ...(existsSync(index) ? llmsLinkProblems(readFileSync(index, 'utf8'), distPages(root), distFiles(root), siteOrigin) : [])]);
}
