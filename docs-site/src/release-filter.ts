// Release filtering of content (docs/DEVELOPER_DOCS_PLAN.md Section 8.3, step DD.4). A page carries
// `since: X.Y.Z` (the first release it documents) and, for behaviour a release removed,
// `until: X.Y.Z` (the first release without it) in its frontmatter; a part of a page uses the
// <Since> component (src/components/Since.astro) with the same two values. A build for release tag R
// keeps exactly the content with since <= R < until. An unreleased preview (no tag) documents the
// state of its commit, which comes after every release: it keeps all content with a `since` and drops
// all content with an `until`. The docs loader (src/content.config.ts), the sidebar
// (src/navigation.ts) and the checks (allowlist, completeness, Lighthouse) apply the same rule, so a
// page outside the build's range is neither built nor expected.
//
// Plain data and erasable TypeScript only: astro.config.mjs, the content configuration, the
// components and Node's type stripping (the checks) all load this file.
import { readFileSync } from 'node:fs';
import path from 'node:path';

const VERSION = /^(\d+)\.(\d+)\.(\d+)$/;

export interface ReleaseRange {
  since?: string;
  until?: string;
}

/** A version X.Y.Z (or a tag vX.Y.Z) as numbers; throws on anything else. */
export function parseVersion(version: string): [number, number, number] {
  const match = VERSION.exec(version.replace(/^v/, ''));
  if (match === null) throw new Error(`not a version X.Y.Z: ${JSON.stringify(version)}`);
  return [Number(match[1]), Number(match[2]), Number(match[3])];
}

/** Negative, zero or positive as `first` is before, equal to or after `second`. */
export function compareVersions(first: string, second: string): number {
  const [a, b] = [parseVersion(first), parseVersion(second)];
  for (let index = 0; index < 3; index += 1) {
    if (a[index] !== b[index]) return a[index]! - b[index]!;
  }
  return 0;
}

/** Throws when a range's values are not versions or `until` is not after `since`. */
export function validateRange(range: ReleaseRange, where: string): void {
  try {
    if (range.since !== undefined) parseVersion(range.since);
    if (range.until !== undefined) parseVersion(range.until);
  } catch (error) {
    throw new Error(`${where}: ${(error as Error).message}`, { cause: error });
  }
  if (range.since !== undefined && range.until !== undefined && compareVersions(range.until, range.since) <= 0) {
    throw new Error(`${where}: until ${range.until} must come after since ${range.since}`);
  }
}

/** Whether content of this range is part of a build for `tag` (null: an unreleased preview). */
export function inRelease(range: ReleaseRange, tag: string | null): boolean {
  if (tag === null) return range.until === undefined;
  if (range.since !== undefined && compareVersions(range.since, tag) > 0) return false;
  if (range.until !== undefined && compareVersions(range.until, tag) <= 0) return false;
  return true;
}

/** The since and until values of a Markdown or MDX file's frontmatter (plain `key: value` lines). */
export function frontmatterRange(source: string): ReleaseRange {
  const block = /^---\r?\n([\s\S]*?)\r?\n---(?:\r?\n|$)/.exec(source)?.[1] ?? '';
  const range: ReleaseRange = {};
  for (const line of block.split(/\r?\n/)) {
    const match = /^(since|until):\s*['"]?([^'"\s#]+)['"]?\s*(?:#.*)?$/.exec(line);
    if (match) range[match[1] as keyof ReleaseRange] = match[2]!;
  }
  return range;
}

/** The release range of a content page, read from its file (repository-relative or absolute). */
export function pageRange(file: string, root: string): ReleaseRange {
  const absolute = path.isAbsolute(file) ? file : path.join(root, file);
  const range = frontmatterRange(readFileSync(absolute, 'utf8'));
  validateRange(range, file);
  return range;
}

/** The part of a content loader's data store that dropOutOfRelease() uses. */
export interface RangedStore {
  values(): { id: string; data: Record<string, unknown> }[];
  delete(id: string): void;
}

/**
 * Removes every entry outside the release range of `tag` from a loaded content store, after
 * validating each entry's range; returns the ids it removed. The docs loader of src/content.config.ts
 * runs it after Starlight's loader, so an entry outside the range is never rendered.
 */
export function dropOutOfRelease(store: RangedStore, tag: string | null): string[] {
  const dropped: string[] = [];
  for (const entry of [...store.values()]) {
    const range: ReleaseRange = {};
    if (typeof entry.data.since === 'string') range.since = entry.data.since;
    if (typeof entry.data.until === 'string') range.until = entry.data.until;
    validateRange(range, `content entry ${entry.id}`);
    if (!inRelease(range, tag)) {
      store.delete(entry.id);
      dropped.push(entry.id);
    }
  }
  return dropped;
}
