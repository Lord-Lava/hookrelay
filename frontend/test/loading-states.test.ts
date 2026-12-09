import assert from 'node:assert/strict';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, test } from 'node:test';

// The loading state of docs/design/dashboard.md D.18: every layout that renders the shell has a
// `loading.tsx` beside it, so the shell (and its sidebar) stays while a page's console calls run
// instead of the previous page staying on screen (F.5 review U6). Read from the source tree.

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
});
