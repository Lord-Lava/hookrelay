// The public-content loader (docs/DEVELOPER_DOCS_PLAN.md Section 6.2, D-DD12). Every repository file
// whose content the build publishes is read through readPublishedFile(), which refuses any path that
// public-sources.json does not list as published. Check-only inputs (read by the checks, never
// published) go through readCheckOnlyFile(). Contract sources are read at the documented release
// tag when DOCS_CONTRACT_REF names one (git show REF:path), otherwise from the working tree.
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { REPO_ROOT, SITE_ROOT } from './paths.ts';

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
