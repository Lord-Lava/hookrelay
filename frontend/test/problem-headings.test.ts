import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, test } from 'node:test';

// One h1 per page (docs/design/dashboard.md G; F.9 accessibility review A2): a problem shown below
// a page's own PageHeader, whose title is the h1, has an h2 title. Read from the source tree: every
// PageProblemView of a route file passes headingLevel={2}, except where the problem is the whole
// page (the layouts, and the organizations list, which render it in the shell without a header).

const APP = fileURLToPath(new URL('../src/app/', import.meta.url));
/** Route files where the problem replaces the page, so its title is the h1. */
const PROBLEM_IS_THE_PAGE = new Set([
  path.join('(dashboard)', 'organizations', 'page.tsx'),
  path.join('(dashboard)', 'organizations', '[organizationId]', 'layout.tsx'),
  path.join('(dashboard)', 'projects', '[projectId]', 'layout.tsx'),
]);

/** Each `<PageProblemView … />` element of a file, as text. */
function problemViews(source: string): string[] {
  return [...source.matchAll(/<PageProblemView\b[^>]*?\/>/gs)].map((match) => match[0]);
}

// ==================== HEADING LEVEL TESTS ====================

describe('problem headings', () => {
  test('givenProblemsBelowAPageHeader_whenRouteFilesRead_thenEachTitleIsAnH2', () => {
    // Given
    const files = readdirSync(APP, { recursive: true, encoding: 'utf8' }).filter((file) => /\.tsx$/.test(file));
    const views = files.flatMap((file) => problemViews(readFileSync(path.join(APP, file), 'utf8')).map((view) => ({ file, view })));
    assert.ok(views.length >= 20, `only ${views.length} problem views found`);

    // When
    const withoutLevel = views.filter(({ file, view }) => !PROBLEM_IS_THE_PAGE.has(file) && !/headingLevel=\{2\}/.test(view)).map(({ file }) => file);

    // Then
    assert.deepEqual(withoutLevel, []);
  });

  test('givenProblemsThatAreThePage_whenRouteFilesRead_thenTheirTitleIsTheH1', () => {
    for (const file of PROBLEM_IS_THE_PAGE) {
      const views = problemViews(readFileSync(path.join(APP, file), 'utf8'));
      assert.ok(views.length > 0, file);
      assert.deepEqual(views.filter((view) => /headingLevel=/.test(view)), [], file);
    }
  });
});
