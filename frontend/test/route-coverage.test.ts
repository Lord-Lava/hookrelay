import assert from 'node:assert/strict';
import { readdirSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, test } from 'node:test';

import { EVERY_ROUTE_TEMPLATES, ROUTES_VISITED_ELSEWHERE } from '../e2e/route-templates.ts';

// The every-route checks of F.9 (axe, headings, reflow, headers, third-party requests) visit the
// list of e2e/route-templates.ts, written by hand; this test compares it with the app tree, so a
// new page (F.8's billing pages, say) cannot be left out without a test failing (F.9 PR review 7).

const APP = fileURLToPath(new URL('../src/app/', import.meta.url));

/** The route template of an app-tree `page.tsx` path: route groups and the file name removed. */
function templateOf(file: string): string {
  const segments = path.dirname(file).split(path.sep).filter((segment) => segment !== '.' && !/^\(.+\)$/.test(segment));
  return `/${segments.join('/')}`;
}

function pageTemplates(): string[] {
  return readdirSync(APP, { recursive: true, encoding: 'utf8' })
    .filter((file) => path.basename(file) === 'page.tsx')
    .map(templateOf)
    .sort();
}

// ==================== ROUTE COVERAGE TESTS ====================

describe('route coverage', () => {
  test('givenEveryPageOfTheAppTree_whenComparedWithTheEveryRouteList_thenEachIsVisitedOrNamedAsVisitedElsewhere', () => {
    // Given
    const pages = pageTemplates();
    assert.ok(pages.length >= 21, `only ${pages.length} pages found`);
    const visited = new Set<string>(EVERY_ROUTE_TEMPLATES.map((route) => route.template));

    // When
    const unlisted = pages.filter((template) => !visited.has(template) && !(template in ROUTES_VISITED_ELSEWHERE));

    // Then
    assert.deepEqual(unlisted, []);
  });

  test('givenTheEveryRouteList_whenComparedWithTheAppTree_thenNoEntryNamesAPageThatDoesNotExist', () => {
    // Given: the not-found entry uses a parameter of its own on an existing template
    const pages = new Set(pageTemplates());
    const listed = [...EVERY_ROUTE_TEMPLATES.map((route) => route.template.replace('[unknownOrganizationId]', '[organizationId]')), ...Object.keys(ROUTES_VISITED_ELSEWHERE)];

    // When
    const stale = listed.filter((template) => !pages.has(template));

    // Then
    assert.deepEqual(stale, []);
  });
});
