// Unit tests of src/release.ts (what a build documents, Section 8.3).
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { releaseInfo } from '../src/release.ts';

describe('release info', () => {
  test('givenNoReleaseTag_whenRead_thenUnreleasedPreview', () => {
    assert.deepEqual(releaseInfo({}), { tag: null, commit: null, preview: true });
  });

  test('givenReleaseTagAndCommit_whenRead_thenReleaseBuild', () => {
    const commit = 'a'.repeat(40);
    assert.deepEqual(releaseInfo({ DOCS_RELEASE_TAG: 'v0.3.1', DOCS_COMMIT: commit }), { tag: 'v0.3.1', commit, preview: false });
  });

  test('givenMalformedTagOrCommit_whenRead_thenThrows', () => {
    assert.throws(() => releaseInfo({ DOCS_RELEASE_TAG: 'main' }), /DOCS_RELEASE_TAG/);
    assert.throws(() => releaseInfo({ DOCS_COMMIT: 'abc' }), /DOCS_COMMIT/);
  });
});
