// Locations shared by the site's scripts. SITE_ROOT is docs-site/, REPO_ROOT the repository root.
import { existsSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import path from 'node:path';

/**
 * docs-site/: the nearest ancestor of this module that holds astro.config.mjs and
 * public-sources.json. Walking up (rather than a fixed '../..') also works when Astro bundles this
 * module into dist/.prerender/ during a build.
 */
function siteRoot(): string {
  let directory = path.dirname(fileURLToPath(import.meta.url));
  for (;;) {
    if (existsSync(path.join(directory, 'astro.config.mjs')) && existsSync(path.join(directory, 'public-sources.json'))) {
      return directory;
    }
    const parent = path.dirname(directory);
    if (parent === directory) {
      throw new Error('cannot find docs-site/ (astro.config.mjs and public-sources.json) above this module');
    }
    directory = parent;
  }
}

export const SITE_ROOT = siteRoot();
export const REPO_ROOT = path.resolve(SITE_ROOT, '..');
export const SITE_DIRECTORY = 'docs-site';

/** A repository-relative POSIX path for an absolute path inside the repository. */
export function repositoryPath(absolute: string, root: string = REPO_ROOT): string {
  return path.relative(root, absolute).split(path.sep).join('/');
}

/** Prints a check's violations and returns the process exit status (1 when there is any). */
export function report(name: string, violations: readonly string[]): number {
  for (const violation of violations) {
    console.error(`FAIL ${violation}`);
  }
  console.error(`${violations.length === 0 ? 'OK' : 'FAIL'}: ${name}: ${violations.length} violations`);
  return violations.length === 0 ? 0 : 1;
}
