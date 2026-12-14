// Unit tests of src/release.ts (what a build documents, Section 8.3).
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { archivePrefix, releaseInfo } from '../src/release.ts';

const PREVIEW = { tag: null, commit: null, buildDate: null, preview: true, archive: false, prefix: '', indexable: false };

describe('release info', () => {
  test('givenNoReleaseTag_whenRead_thenUnreleasedPreview', () => {
    assert.deepEqual(releaseInfo({}), PREVIEW);
  });

  test('givenReleaseTagCommitAndDate_whenRead_thenReleaseBuild', () => {
    const commit = 'a'.repeat(40);
    assert.deepEqual(releaseInfo({ DOCS_RELEASE_TAG: 'v0.3.1', DOCS_COMMIT: commit, DOCS_BUILD_DATE: '2026-12-14T10:00:00Z' }),
      { tag: 'v0.3.1', commit, buildDate: '2026-12-14T10:00:00Z', preview: false, archive: false, prefix: '', indexable: false });
  });

  test('givenArchiveOfARelease_whenRead_thenServedUnderItsMinorLine', () => {
    // Given: step DD.4's archived copy of v0.3.2
    const info = releaseInfo({ DOCS_RELEASE_TAG: 'v0.3.2', DOCS_ARCHIVE: '1' });

    // Then
    assert.equal(info.archive, true);
    assert.equal(info.prefix, '/v0.3');
    assert.equal(archivePrefix('v1.12.0'), '/v1.12');
  });

  test('givenBuildsBeforeAndAfterTheLaunch_whenRead_thenOnlyTheLatestReleaseAfterItIsIndexable', () => {
    // Given: DD.5 deploys before the launch (src/launch.ts); DD.6 launches
    const release = { DOCS_RELEASE_TAG: 'v0.3.3' };

    // Then
    assert.equal(releaseInfo(release).indexable, false);
    assert.equal(releaseInfo(release, true).indexable, true);
    assert.equal(releaseInfo({}, true).indexable, false);
    assert.equal(releaseInfo({ ...release, DOCS_ARCHIVE: '1' }, true).indexable, false);
  });

  test('givenMalformedTagCommitDateOrArchive_whenRead_thenThrows', () => {
    assert.throws(() => releaseInfo({ DOCS_RELEASE_TAG: 'main' }), /DOCS_RELEASE_TAG/);
    assert.throws(() => releaseInfo({ DOCS_COMMIT: 'abc' }), /DOCS_COMMIT/);
    assert.throws(() => releaseInfo({ DOCS_BUILD_DATE: '2026-12-14' }), /DOCS_BUILD_DATE/);
    assert.throws(() => releaseInfo({ DOCS_BUILD_DATE: '2026-13-40T10:00:00Z' }), /DOCS_BUILD_DATE/);
    assert.throws(() => releaseInfo({ DOCS_ARCHIVE: '1' }), /DOCS_ARCHIVE needs DOCS_RELEASE_TAG/);
    assert.throws(() => releaseInfo({ DOCS_RELEASE_TAG: 'v0.3.1', DOCS_ARCHIVE: 'yes' }), /DOCS_ARCHIVE must be 1/);
  });
});
