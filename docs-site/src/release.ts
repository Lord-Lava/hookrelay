// What a build documents (Section 8.3). DOCS_RELEASE_TAG names the release tag R of a release build;
// without it the build is an unreleased preview of the checked-out commit: every page carries the
// "unreleased" banner and noindex, and nothing of it is ever deployed. DOCS_COMMIT is the docs
// commit C (CI passes github.sha). Both are validated, so a malformed value fails the build instead
// of reaching a page.
const TAG = /^v\d+\.\d+\.\d+$/;
const COMMIT = /^[0-9a-f]{40}$/;

export interface ReleaseInfo {
  /** The documented release tag, or null for an unreleased preview. */
  tag: string | null;
  /** The docs commit, or null when the build did not receive one. */
  commit: string | null;
  preview: boolean;
}

export function releaseInfo(environment: Record<string, string | undefined> = process.env): ReleaseInfo {
  const tag = environment.DOCS_RELEASE_TAG?.trim() || null;
  const commit = environment.DOCS_COMMIT?.trim() || null;
  if (tag !== null && !TAG.test(tag)) {
    throw new Error(`DOCS_RELEASE_TAG must look like v1.2.3, got ${JSON.stringify(tag)}`);
  }
  if (commit !== null && !COMMIT.test(commit)) {
    throw new Error('DOCS_COMMIT must be a full 40-character lower-case commit SHA');
  }
  return { tag, commit, preview: tag === null };
}
