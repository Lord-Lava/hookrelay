// Unit tests of the release filter (src/release-filter.ts, Section 8.3, step DD.4): which content a
// build for a release tag keeps, as the docs loader, the sidebar and the checks apply it.
import assert from 'node:assert/strict';
import path from 'node:path';
import { describe, test } from 'node:test';
import { forRelease } from '../src/navigation.ts';
import { compareVersions, dropOutOfRelease, frontmatterRange, inRelease, validateRange, type RangedStore } from '../src/release-filter.ts';
import { pagesInRelease } from '../scripts/lib/sources.ts';
import { sources, tree } from './support.ts';

/** A loader's store holding entries with these frontmatter values. */
function store(entries: Record<string, Record<string, unknown>>): RangedStore & { ids(): string[] } {
  const map = new Map(Object.entries(entries).map(([id, data]) => [id, { id, data }]));
  return { values: () => [...map.values()], delete: (id) => void map.delete(id), ids: () => [...map.keys()].sort() };
}

describe('release filter', () => {
  // ==================== RANGE RULES ====================

  test('givenVersions_whenCompared_thenNumericNotTextual', () => {
    assert.ok(compareVersions('0.10.0', '0.9.9') > 0);
    assert.ok(compareVersions('v0.3.1', '0.3.2') < 0);
    assert.equal(compareVersions('v1.2.3', '1.2.3'), 0);
  });

  test('givenRanges_whenMatchedAgainstReleasesAndAPreview_thenSinceInclusiveAndUntilExclusive', () => {
    const cases: [{ since?: string; until?: string }, string | null, boolean][] = [
      [{}, 'v0.3.1', true],
      [{ since: '0.3.1' }, 'v0.3.1', true],
      [{ since: '0.3.2' }, 'v0.3.1', false],
      [{ until: '0.3.2' }, 'v0.3.1', true],
      [{ until: '0.3.2' }, 'v0.3.2', false],
      [{ since: '0.3.2' }, null, true],
      [{ until: '0.4.0' }, null, false],
    ];
    for (const [range, tag, kept] of cases) {
      assert.equal(inRelease(range, tag), kept, `${JSON.stringify(range)} for ${tag}`);
    }
  });

  test('givenMalformedVersionOrUntilNotAfterSince_whenValidated_thenThrows', () => {
    assert.throws(() => validateRange({ since: '0.3' }, 'page.md'), /page\.md: not a version/);
    assert.throws(() => validateRange({ since: '0.3.2', until: '0.3.2' }, 'page.md'), /until 0\.3\.2 must come after since/);
  });

  test('givenFrontmatter_whenRead_thenSinceAndUntilOnlyFromTheBlock', () => {
    const source = "---\ntitle: T\nsince: '0.3.1'\nuntil: 0.4.0 # removed\n---\n\nsince: 9.9.9\n";
    assert.deepEqual(frontmatterRange(source), { since: '0.3.1', until: '0.4.0' });
    assert.deepEqual(frontmatterRange('No frontmatter.\nsince: 0.3.1\n'), {});
  });

  // ==================== BUILD FOR AN OLDER TAG ====================

  test('givenContentSinceNewerRelease_whenBuiltForOlderTag_thenOmitted', () => {
    // Given: the docs collection of a commit that documents v0.3.2 already, built for the tag v0.3.1
    const loaded = store({
      'changelog/v0.3.1': { title: 'v0.3.1', since: '0.3.1' },
      'changelog/v0.3.2': { title: 'v0.3.2', since: '0.3.2' },
      'concepts/removed-feature': { title: 'Removed', since: '0.3.1', until: '0.3.2' },
      index: { title: 'Home' },
    });

    // When: the docs loader's filter runs
    const dropped = dropOutOfRelease(loaded, 'v0.3.1');

    // Then: the newer page is not in the build, and the one v0.3.2 removed still is
    assert.deepEqual(dropped, ['changelog/v0.3.2']);
    assert.deepEqual(loaded.ids(), ['changelog/v0.3.1', 'concepts/removed-feature', 'index']);
  });

  test('givenPageSinceNewerRelease_whenSidebarAndExpectedRoutesBuiltForOlderTag_thenLeftOut', () => {
    // Given: two listed pages, one documenting v0.3.2 only
    const root = tree({
      'docs-site/src/content/docs/old.md': '---\ntitle: Old\nsince: 0.3.1\n---\n',
      'docs-site/src/content/docs/new.md': '---\ntitle: New\nsince: 0.3.2\n---\n',
    });
    const listed = sources({ pages: [{ file: 'docs-site/src/content/docs/old.md', route: '/old/' },
      { file: 'docs-site/src/content/docs/new.md', route: '/new/' }] });
    const file = (slug: string) => path.join(root, 'docs-site/src/content/docs', `${slug}.md`);

    // When
    const sidebar = forRelease([{ label: 'Group', items: [{ label: 'Old', slug: 'old' }, { label: 'New', slug: 'new' }] },
      { label: 'Only new', items: [{ label: 'New', slug: 'new' }] }, { label: 'Home', link: '/' }], 'v0.3.1', file);
    const routes = pagesInRelease(listed, 'v0.3.1', root).map((page) => page.route);

    // Then: the group left empty disappears; a preview keeps both pages
    assert.deepEqual(sidebar, [{ label: 'Group', items: [{ label: 'Old', slug: 'old' }] }, { label: 'Home', link: '/' }]);
    assert.deepEqual(routes, ['/old/']);
    assert.deepEqual(pagesInRelease(listed, null, root).map((page) => page.route), ['/old/', '/new/']);
  });
});
