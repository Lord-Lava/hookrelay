// Unit tests of scripts/check-changelog.ts (Section 5.8, step DD.4): an entry for every documented
// tag, consistent frontmatter and sections, and a built index that lists exactly the build's entries.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { check, documentedTags, erratumChangelogFiles, type ChangelogInputs } from '../scripts/check-changelog.ts';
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
    assert.deepEqual(problems, ['changelog: the documented release v0.3.2 has no entry (src/content/docs/changelog/v0.3.2.md or .mdx)']);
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

  // ==================== REVIEW FIXES (DD.4 review H1, M4, L4) ====================

  test('givenPreviewAfterATagWithoutItsEntry_whenChecked_thenNotAFailure', () => {
    // Given: main after v0.3.2 was tagged without its entry (a preview runs on every pull request, and
    // the documentation gates must never block product work, D-DD25)
    const problems = check(inputs((value) => {
      value.release = null;
      value.entries = [entry('v0.3.1')];
      value.changelogPage = page('<li data-release="v0.3.1"></li>');
      value.builtRoutes = new Set(['/changelog/', '/changelog/v0.3.1/']);
    }));

    // Then: the release build of that tag fails instead (givenDocumentedTagWithoutEntry_whenChecked_thenFails)
    assert.deepEqual(problems, []);
  });

  test('givenReleaseBuildKeepingAnEntryOfAReleaseThatNeverExisted_whenChecked_thenFails', () => {
    // Given: the next release was tagged v0.4.0, not v0.3.3, and v0.3.3's entry is still there
    const problems = check(inputs((value) => {
      value.tags = [...value.tags, 'v0.4.0'];
      value.release = 'v0.4.0';
      value.entries = [...value.entries, entry('v0.4.0')];
      value.contractVersions['v0.4.0'] = '0.2.0';
      value.changelogPage = page(['v0.4.0', 'v0.3.3', 'v0.3.2', 'v0.3.1'].map((tag) => `<li data-release="${tag}"></li>`).join(''));
      value.builtRoutes = new Set(['/changelog/', ...['v0.4.0', 'v0.3.3', 'v0.3.2', 'v0.3.1'].map((tag) => `/changelog/${tag}/`)]);
    }));

    // Then
    assert.deepEqual(problems, ['changelog: the build of v0.4.0 keeps the entry v0.3.3, which is no release tag']);
  });

  test('givenErratumThatChangesTheChangelog_whenChecked_thenFails', () => {
    // Given: a release build whose docs commit is later than the tag and changed an entry (Section 8.3)
    const problems = check(inputs((value) => { value.erratumChangelogChanges = ['docs-site/src/content/docs/changelog/v0.3.2.md']; }));

    // Then
    assert.deepEqual(problems, ['changelog: an erratum never changes the changelog, but the docs commit changed docs-site/src/content/docs/changelog/v0.3.2.md since v0.3.2']);
  });

  test('givenErratumWhoseDocsCommitAddsANextReleaseEntry_whenChecked_thenNotAFailure', () => {
    // Given: an erratum of v0.3.2 from a main commit that already has the next release's entry (and
    // a new one), which v0.3.2's build drops (DD.4 re-review N1)
    const changelog = 'docs-site/src/content/docs/changelog';
    const problems = check(inputs((value) => {
      value.entries.push(entry('v0.3.4'));
      value.erratumChangelogChanges = [`${changelog}/v0.3.3.md`, `${changelog}/v0.3.4.md`];
    }));

    // Then
    assert.deepEqual(problems, []);
  });

  test('givenErratumThatChangesTheIndexDeletesAnEntryOrMakesOneKept_whenChecked_thenEachFails', () => {
    const changelog = 'docs-site/src/content/docs/changelog';
    const cases: [string, (value: ChangelogInputs) => void][] = [
      ['index.mdx', () => {}],
      ['v0.3.0.md', () => {}],
      // a file in a subdirectory is never one of the entries (DD.4 short re-review N1-b)
      ['sub/v0.3.3.md', () => {}],
      // the erratum moves the next release's entry into v0.3.2's build
      ['v0.3.3.md', (value) => { value.entries[2] = { file: 'v0.3.3.md', source: entry('v0.3.3').source.replace('since: 0.3.3', 'since: 0.3.2') }; }],
    ];
    for (const [file, change] of cases) {
      const problems = check(inputs((value) => { change(value); value.erratumChangelogChanges = [`${changelog}/${file}`]; }));
      assert.ok(problems.includes(`changelog: an erratum never changes the changelog, but the docs commit changed ${changelog}/${file} since v0.3.2`), `${file}: ${problems.join('\n')}`);
    }
  });

  test('givenChangedRenamedAndUntrackedFiles_whenErratumChangesListed_thenEveryOneIsListed', () => {
    // Given: git answers for a committed change, a rename (listed under both names) and an untracked new entry
    const calls: string[][] = [];
    const git = (...args: string[]) => {
      calls.push(args);
      if (args[0] === 'diff') return 'docs-site/src/content/docs/changelog/v0.3.1.md\ndocs-site/src/content/docs/changelog/old.md\ndocs-site/src/content/docs/changelog/new.md\n';
      if (args[0] === 'ls-files') return 'docs-site/src/content/docs/changelog/v0.3.2.md\n';
      return '';
    };

    // When
    const files = erratumChangelogFiles('v0.3.2', git);

    // Then
    assert.deepEqual(files, ['docs-site/src/content/docs/changelog/new.md', 'docs-site/src/content/docs/changelog/old.md',
      'docs-site/src/content/docs/changelog/v0.3.1.md', 'docs-site/src/content/docs/changelog/v0.3.2.md']);
    assert.deepEqual(calls, [
      ['diff', '--name-only', '--no-renames', 'v0.3.2', '--', 'docs-site/src/content/docs/changelog'],
      ['ls-files', '--others', '--exclude-standard', '--', 'docs-site/src/content/docs/changelog'],
    ]);
  });
});
