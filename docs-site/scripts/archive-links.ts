// Prefixes the root-relative links of an archived copy's pages (Section 8.3, step DD.4).
//
// Usage (from docs-site/, after astro build; npm run build runs it): node scripts/archive-links.ts [--dist DIR]
//
// An archived copy of release R (DOCS_ARCHIVE=1, src/release.ts) is built with Astro's base /vX.Y,
// which prefixes its assets, its sidebar and Pagefind's files. Links written as site routes in the
// pages, the components and the contract text (href="/api/errors/") are not prefixed by Astro, so
// this step rewrites every double-quoted href and src attribute of the built HTML whose value starts
// with a single "/" and not yet with the prefix. Absolute URLs (the banner's link to the latest
// documentation), fragments, protocol-relative and relative values are left alone. Inline scripts
// and style attributes are not touched (scripts/csp.ts checks their hashes against the reviewed set as
// for any build). The archived copy has no sitemap and no robots.txt (Section 10: a sitemap of the
// latest documentation only; robots.txt is the root's), so this step also removes the <link
// rel="sitemap"> element and those files. For any other build it does nothing.
import { readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { SITE_ROOT } from './lib/paths.ts';
import { releaseInfo } from '../src/release.ts';

/** The HTML with every root-relative href and src prefixed (see the header). */
export function prefixLinks(html: string, prefix: string): string {
  if (!/^\/v\d+\.\d+$/.test(prefix)) throw new Error(`archive-links: not a version prefix: ${prefix}`);
  return html.replace(/<link rel="sitemap" href="[^"]*"\s*\/?>/g, '').replace(/(\s(?:href|src)=")(\/(?!\/)[^"]*)"/g, (match, attribute: string, value: string) => (
    value === prefix || value.startsWith(`${prefix}/`) ? match : `${attribute}${prefix}${value}"`));
}

function htmlFiles(directory: string): string[] {
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    const full = path.join(directory, entry.name);
    return entry.isDirectory() ? htmlFiles(full) : entry.name.endsWith('.html') ? [full] : [];
  });
}

export function main(argv: string[] = process.argv.slice(2)): number {
  const { values } = parseArgs({ args: argv, options: { dist: { type: 'string', default: path.join(SITE_ROOT, 'dist') } } });
  const release = releaseInfo();
  if (!release.archive) return 0;
  const dist = path.resolve(values.dist);
  const files = htmlFiles(dist);
  for (const file of files) writeFileSync(file, prefixLinks(readFileSync(file, 'utf8'), release.prefix));
  for (const name of readdirSync(dist).filter((name) => /^sitemap-[\w-]+\.xml$/.test(name) || name === 'robots.txt')) {
    rmSync(path.join(dist, name));
  }
  console.log(`archive-links: ${files.length} pages of the archived copy of ${release.tag} served under ${release.prefix}/`);
  return 0;
}

if (import.meta.main) {
  process.exitCode = main();
}
