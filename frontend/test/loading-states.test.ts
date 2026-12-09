import assert from 'node:assert/strict';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, test } from 'node:test';

// The loading state of docs/design/dashboard.md D.18 ("loading.tsx per route segment"): every
// layout that renders the shell, and every page below one, has a `loading.tsx` beside it, so the
// shell (and its sidebar) stays while a page's console calls run instead of the previous page
// staying on screen (F.5 review U6, F.6 tests review T3). Read from the source tree.

const APP = fileURLToPath(new URL('../src/app/', import.meta.url));

function shellLayouts(): string[] {
  return readdirSync(APP, { recursive: true, encoding: 'utf8' })
    .filter((file) => path.basename(file) === 'layout.tsx')
    .filter((file) => readFileSync(path.join(APP, file), 'utf8').includes('<AppShell'));
}

// ==================== LOADING STATE TESTS ====================

describe('loading states', () => {
  test('givenLayoutsRenderingTheShell_whenRouteFilesListed_thenEachHasALoadingState', () => {
    // Given
    const layouts = shellLayouts();
    assert.ok(layouts.length >= 2, 'no shell layouts found');

    // When
    const withoutLoading = layouts.filter((layout) => !existsSync(path.join(APP, path.dirname(layout), 'loading.tsx')));

    // Then
    assert.deepEqual(withoutLoading, []);
  });

  test('givenPagesBelowAShellLayout_whenRouteFilesListed_thenEachHasALoadingStateBesideIt', () => {
    // Given: every page.tsx in or below a directory whose layout renders the shell
    const shellDirectories = shellLayouts().map((layout) => path.dirname(layout));
    const pages = readdirSync(APP, { recursive: true, encoding: 'utf8' })
      .filter((file) => path.basename(file) === 'page.tsx')
      .filter((file) => shellDirectories.some((directory) => file.startsWith(`${directory}${path.sep}`)));
    assert.ok(pages.length >= 12, `only ${pages.length} pages below the shell layouts`);

    // When
    const withoutLoading = pages.filter((page) => !existsSync(path.join(APP, path.dirname(page), 'loading.tsx'))).sort();

    // Then
    assert.deepEqual(withoutLoading, []);
  });
});
