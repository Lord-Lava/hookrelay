// The public-content loader (docs/DEVELOPER_DOCS_PLAN.md Section 6.2, D-DD12). Every repository file
// whose content the build publishes is read through readPublishedFile(), which refuses any path that
// public-sources.json does not list as published. Check-only inputs (read by the checks, never
// published) go through readCheckOnlyFile(). Contract sources are read at the documented release
// tag when DOCS_CONTRACT_REF names one (git show REF:path), otherwise from the working tree.
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { REPO_ROOT, SITE_ROOT } from './paths.ts';
import { readRegularFile } from './regular-file.ts';
import { frontmatterRange, inRelease, validateRange } from '../../src/release-filter.ts';

export interface PageEntry {
  file: string;
  route: string;
}

export interface PublicSources {
  pages: PageEntry[];
  generatedRoutes: string[];
  published: string[];
  checkOnly: string[];
  repositoryLinks: string[];
  externalHosts: string[];
  outputs: string[];
}

export const SOURCES_FILE = path.join(SITE_ROOT, 'public-sources.json');
export const CONTRACT_SOURCES = ['docs/openapi.yaml', 'docs/receiving-webhooks.md'] as const;

export function loadPublicSources(file: string = SOURCES_FILE): PublicSources {
  return JSON.parse(readFileSync(file, 'utf8')) as PublicSources;
}

function normalise(repositoryRelative: string): string {
  const normalised = path.posix.normalize(repositoryRelative.replaceAll('\\', '/'));
  if (normalised.startsWith('../') || path.posix.isAbsolute(normalised)) {
    throw new Error(`not a repository-relative path: ${repositoryRelative}`);
  }
  return normalised;
}

function readRepositoryFile(repositoryRelative: string, root: string): string {
  const ref = process.env.DOCS_CONTRACT_REF?.trim();
  if (ref && (CONTRACT_SOURCES as readonly string[]).includes(repositoryRelative)) {
    if (!/^(?:v\d+\.\d+\.\d+|[0-9a-f]{40})$/.test(ref)) {
      throw new Error('DOCS_CONTRACT_REF must be a release tag vX.Y.Z or a full commit SHA');
    }
    return execFileSync('git', ['show', `${ref}:${repositoryRelative}`], { cwd: root, encoding: 'utf8' });
  }
  return readFileSync(path.join(root, repositoryRelative), 'utf8');
}

/** The content of a published repository file; throws for a path the allowlist does not publish. */
export function readPublishedFile(repositoryRelative: string, sources: PublicSources = loadPublicSources(),
  root: string = REPO_ROOT): string {
  const file = normalise(repositoryRelative);
  if (!sources.published.includes(file)) {
    throw new Error(`public-sources.json does not publish ${file}; the build may not read it`);
  }
  return readRepositoryFile(file, root);
}

/** The content of a check-only input (a file, or a file under a listed directory ending in "/"). */
export function readCheckOnlyFile(repositoryRelative: string, sources: PublicSources = loadPublicSources(),
  root: string = REPO_ROOT): string {
  const file = normalise(repositoryRelative);
  const listed = sources.checkOnly.some((entry) => (entry.endsWith('/') ? file.startsWith(entry) : file === entry));
  if (!listed && !sources.published.includes(file)) {
    throw new Error(`public-sources.json lists ${file} neither as published nor as a check-only input`);
  }
  return readRepositoryFile(file, root);
}

/**
 * The listed pages that a build for `tag` emits (null: an unreleased preview): those whose since and
 * until frontmatter contains the release (src/release-filter.ts, Section 8.3). A listed page that
 * cannot be read is kept, so the allowlist reports it as missing rather than skipping it.
 */
export function pagesInRelease(sources: PublicSources, tag: string | null, root?: string): PageEntry[] {
  return sources.pages.filter((page) => {
    // Pages live under docs-site/, so they resolve from the site's own directory by default: the e2e
    // and Lighthouse containers mount docs-site/ alone.
    const file = root === undefined && page.file.startsWith('docs-site/')
      ? path.join(SITE_ROOT, page.file.slice('docs-site/'.length)) : path.join(root ?? REPO_ROOT, page.file);
    const content = readRegularFile(file);
    if (content === null) return true;
    const range = frontmatterRange(content.toString('utf8'));
    validateRange(range, page.file);
    return inRelease(range, tag);
  });
}

/**
 * The release tag a build documents, from its release.json (null for an unreleased preview). Throws
 * when the build has no release.json or names no valid tag, so a check never guesses the release.
 */
export function builtTag(dist: string): string | null {
  const content = readRegularFile(path.join(dist, 'release.json'));
  if (content === null) throw new Error(`${dist} has no release.json; build the site first`);
  const release = JSON.parse(content.toString('utf8')) as { tag?: unknown; preview?: unknown };
  if (release.preview === true && release.tag === null) return null;
  if (release.preview === false && typeof release.tag === 'string' && /^v\d+\.\d+\.\d+$/.test(release.tag)) return release.tag;
  throw new Error(`${dist}/release.json names no valid release`);
}
