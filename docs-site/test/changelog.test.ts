// Unit tests of scripts/check-changelog.ts (Section 5.8, step DD.4): an entry for every documented
// tag, consistent frontmatter and sections, and a built index that lists exactly the build's entries.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { check, documentedTags, type ChangelogInputs } from '../scripts/check-changelog.ts';
import { page } from './support.ts';

function entry(tag: string, body = '## Added\n\n- Something.\n', extra = ''): { file: string; source: string } {
  return { file: `${tag}.md`, source: `---\ntitle: ${tag}\ndescription: D.\nsince: ${tag.slice(1)}\nrelease: ${tag}\n`
    + `contractVersion: 0.2.0\nslug: changelog/${tag}\n${extra}---\n\n${body}` };
}

function inputs(change: (value: ChangelogInputs) => void = () => {}): ChangelogInputs {
  const value: ChangelogInputs = {
    entries: [entry('v0.3.1'), entry('v0.3.2'), entry('v0.3.3')],
    tags: ['v0.2.1', 'v0.3.0', 'v0.3.1', 'v0.3.2'],
    release: 'v0.3.2',
    contractVersions: { 'v0.3.1': '0.2.0', 'v0.3.2': '0.2.0' },
    current: '0.2.0',
    changelogPage: page('<li data-release="v0.3.2"></li><li data-release="v0.3.1"></li>'),
    builtRoutes: new Set(['/changelog/', '/changelog/v0.3.1/', '/changelog/v0.3.2/']),
  };
  change(value);
  return value;
}

describe('changelog', () => {
  test('givenEntryPerDocumentedTagAndTheBuildsIndex_whenChecked_thenPasses', () => {
    // An entry of the next, untagged release (v0.3.3) is kept out of v0.3.2's build
    assert.deepEqual(check(inputs()), []);
  });

  test('givenTags_whenDocumentedTagsListed_thenFromTheFirstDocumentedReleaseToTheBound', () => {
    assert.deepEqual(documentedTags(['v0.3.10', 'v0.3.2', 'v0.2.1', 'v0.3.1', 'not-a-tag'], 'v0.3.2'), ['v0.3.1', 'v0.3.2']);
    assert.deepEqual(documentedTags(['v0.3.10', 'v0.3.2', 'v0.3.1'], null), ['v0.3.1', 'v0.3.2', 'v0.3.10']);
  });

  test('givenDocumentedTagWithoutEntry_whenChecked_thenFails', () => {
    // When: v0.3.2 is tagged and built, but its entry is missing
    const problems = check(inputs((value) => {
      value.entries = [entry('v0.3.1')];
      value.changelogPage = page('<li data-release="v0.3.1"></li>');
      value.builtRoutes = new Set(['/changelog/', '/changelog/v0.3.1/']);
    }));

    // Then
    assert.deepEqual(problems, ['changelog: the documented release v0.3.2 has no entry (src/content/docs/changelog/v0.3.2.md)']);
  });

  test('givenEntryWithWrongFrontmatterOrSections_whenChecked_thenFailsForEach', () => {
    // Given: v0.3.2's entry has another contract version, an unknown section and Fixed before Added
    const problems = check(inputs((value) => {
      value.entries[1] = entry('v0.3.2', '## Fixed\n\n- A.\n\n## Added\n\n- B.\n\n## Notes\n\n- C.\n');
      value.contractVersions['v0.3.2'] = '0.3.0';
    }));

    // Then
    assert.deepEqual(problems, [
      'changelog: v0.3.2.md: contractVersion is 0.2.0, but the contract at v0.3.2 has 0.3.0',
      'changelog: v0.3.2.md has the section "Notes"; only Added, Changed, Deprecated, Removed, Fixed, Security are allowed',
      'changelog: v0.3.2.md: its sections must appear once each, in the order Added, Changed, Deprecated, Removed, Fixed, Security',
    ]);
  });

  test('givenBuildListingALaterEntryOrMissingOne_whenChecked_thenFails', () => {
    // Given: v0.3.2's build lists and builds the untagged v0.3.3 entry, and not v0.3.1's page
    const problems = check(inputs((value) => {
      value.changelogPage = page('<li data-release="v0.3.3"></li><li data-release="v0.3.2"></li><li data-release="v0.3.1"></li>');
      value.builtRoutes = new Set(['/changelog/', '/changelog/v0.3.2/', '/changelog/v0.3.3/']);
    }));

    // Then
    assert.deepEqual(problems, [
      "changelog: the changelog page lists [v0.3.3, v0.3.2, v0.3.1], but the build's release has [v0.3.2, v0.3.1]",
      'changelog: the entry v0.3.1 is not built at /changelog/v0.3.1/',
      'changelog: the build has /changelog/v0.3.3/, which is outside its release',
    ]);
  });

  test('givenNoTagAtAll_whenChecked_thenFailsInsteadOfPassingVacuously', () => {
    const problems = check(inputs((value) => { value.tags = []; value.release = null; }));
    assert.ok(problems[0]!.includes('the repository has no release tag'), problems.join('\n'));
  });
});
