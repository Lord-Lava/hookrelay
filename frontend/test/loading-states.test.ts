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

  test('givenPagesRenderingTheirOwnShell_whenRouteFilesListed_thenNoLoadingStateOutsideTheShell', () => {
    // Given: every page.tsx that renders a shell itself; a loading.tsx beside it, or above it below
    // app/, would show the skeleton without the shell's header, sidebar and main (F.7 UI review U4)
    const pages = readdirSync(APP, { recursive: true, encoding: 'utf8' })
      .filter((file) => path.basename(file) === 'page.tsx')
      .filter((file) => /<(AppShell|PublicShell)\b/.test(readFileSync(path.join(APP, file), 'utf8')));
    assert.ok(pages.length >= 4, `only ${pages.length} pages render their own shell`);

    // When
    const directories = (page: string): string[] => {
      const found: string[] = [];
      for (let directory = path.dirname(page); directory !== '.'; directory = path.dirname(directory)) {
        found.push(directory);
      }
      return found;
    };
    const withLoading = pages.filter((page) => directories(page).some((directory) => existsSync(path.join(APP, directory, 'loading.tsx')))).sort();

    // Then
    assert.deepEqual(withLoading, []);
  });

  test('givenPagesWithAFixedTitle_whenTheirLoadingStateRead_thenItShowsThatTitle', () => {
    // Given: every page whose h1 is a fixed string (a PageHeader title literal, or a `title`
    // constant), beside its loading.tsx (design D.18: the PageHeader text that is already known)
    const fixedTitle = (source: string): string | undefined =>
      /<PageHeader\b[^>]*?\btitle="([^"]+)"/s.exec(source)?.[1] ?? /\bconst title = '([^']+)';/.exec(source)?.[1];
    // Detail pages name their h1 from their data ("Delivery 1a2b3c4d…"); their fixed "Delivery",
    // "Endpoint" or "Event" is only the title of a problem.
    const titledFromData = new Set(['deliveries/[deliveryId]', 'endpoints/[endpointId]', 'events/[eventId]'].map((route) => path.join('(dashboard)', 'projects', '[projectId]', route, 'page.tsx')));
    const pages = readdirSync(APP, { recursive: true, encoding: 'utf8' })
      .filter((file) => path.basename(file) === 'page.tsx' && existsSync(path.join(APP, path.dirname(file), 'loading.tsx')) && !titledFromData.has(file))
      .map((file) => ({ file, title: fixedTitle(readFileSync(path.join(APP, file), 'utf8')) }))
      .filter((page): page is { file: string; title: string } => page.title !== undefined);
    assert.ok(pages.length >= 10, `only ${pages.length} pages with a fixed title`);

    // When
    const withoutTitle = pages
      .filter(({ file, title }) => !readFileSync(path.join(APP, path.dirname(file), 'loading.tsx'), 'utf8').includes(`<LoadingSkeleton title="${title}" />`))
      .map(({ file }) => file)
      .sort();

    // Then
    assert.deepEqual(withoutTitle, []);
  });
});
