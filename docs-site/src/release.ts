// What a build documents (Section 8.3). DOCS_RELEASE_TAG names the release tag R of a release build;
// without it the build is an unreleased preview of the checked-out commit: every page carries the
// "unreleased" banner and noindex, and nothing of it is ever deployed. DOCS_COMMIT is the docs
// commit C (CI passes github.sha) and DOCS_BUILD_DATE the build's date (the commit's committer date
// in UTC, so that two builds of the same input are identical). DOCS_ARCHIVE=1 builds R's archived
// copy (step DD.4): the same pages under the prefix /vX.Y/ of R's minor line, with a "not the latest
// release" banner, noindex and canonical links to the latest documentation, packed as R's release
// artefact and served under that prefix once a later minor line is the latest
// (scripts/assemble-versions.ts). Every value is validated, so a malformed one fails the build
// instead of reaching a page.
import { launched } from './launch.ts';

const TAG = /^v(\d+)\.(\d+)\.\d+$/;
const COMMIT = /^[0-9a-f]{40}$/;
const DATE = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$/;

export interface ReleaseInfo {
  /** The documented release tag, or null for an unreleased preview. */
  tag: string | null;
  /** The docs commit, or null when the build did not receive one. */
  commit: string | null;
  /** The build date (ISO 8601 UTC, seconds), or null when the build did not receive one. */
  buildDate: string | null;
  preview: boolean;
  /** Whether this is the archived copy of the release, served under `prefix`. */
  archive: boolean;
  /** The path prefix the build is served under: '' at the root, '/vX.Y' for an archived copy. */
  prefix: string;
  /**
   * Whether search engines may index the build: only the latest release at the root after the launch
   * (src/launch.ts). A preview, an archived copy and every build before the launch are noindex.
   */
  indexable: boolean;
}

/** The prefix of a release's archived copy: v0.3.2 -> /v0.3. */
export function archivePrefix(tag: string): string {
  const match = TAG.exec(tag);
  if (match === null) throw new Error(`not a release tag vX.Y.Z: ${JSON.stringify(tag)}`);
  return `/v${match[1]}.${match[2]}`;
}

export function releaseInfo(environment: Record<string, string | undefined> = process.env, isLaunched: boolean = launched): ReleaseInfo {
  const tag = environment.DOCS_RELEASE_TAG?.trim() || null;
  const commit = environment.DOCS_COMMIT?.trim() || null;
  const buildDate = environment.DOCS_BUILD_DATE?.trim() || null;
  const archiveValue = environment.DOCS_ARCHIVE?.trim() || '';
  if (tag !== null && !TAG.test(tag)) {
    throw new Error(`DOCS_RELEASE_TAG must look like v1.2.3, got ${JSON.stringify(tag)}`);
  }
  if (commit !== null && !COMMIT.test(commit)) {
    throw new Error('DOCS_COMMIT must be a full 40-character lower-case commit SHA');
  }
  if (buildDate !== null && (!DATE.test(buildDate) || Number.isNaN(Date.parse(buildDate)))) {
    throw new Error('DOCS_BUILD_DATE must be an ISO 8601 UTC time such as 2026-12-14T10:00:00Z');
  }
  if (archiveValue !== '' && archiveValue !== '1') {
    throw new Error('DOCS_ARCHIVE must be 1 or unset');
  }
  const archive = archiveValue === '1';
  if (archive && tag === null) {
    throw new Error('DOCS_ARCHIVE needs DOCS_RELEASE_TAG: only a release has an archived copy');
  }
  return { tag, commit, buildDate, preview: tag === null, archive, prefix: archive ? archivePrefix(tag!) : '',
    indexable: tag !== null && !archive && isLaunched };
}
