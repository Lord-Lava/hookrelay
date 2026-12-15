import { mkdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { expect, test, type Locator, type Page } from '@playwright/test';
import { required, signIn, stateFile, users } from './support.ts';

/**
 * The dashboard tour's screenshots (docs/DEVELOPER_DOCS_PLAN.md Section 5.5, DD.3 acceptance
 * criterion 3; maintainer decisions #70 and #76): generated, never edited by hand, from the seeded
 * synthetic organization of scripts/verify-docs-quickstart.py --screenshots (fixed names and times;
 * the organization's, projects' and keys' IDs are fixed, the endpoints', events' and deliveries' IDs
 * change on every run; state file tour.json), with the browser's clock frozen at the data set's
 * time, in UTC and en-GB, so relative times read the same on every run. It captures the dashboard's
 * default dark theme (no theme cookie; maintainer decision 105). The data set holds no real address, host
 * or secret: the user is dana.fischer@example.test, the endpoints are on receiver.example.com, and
 * the only key text on screen is the seeded keys' public prefix (their secrets are never shown).
 * Two phases: @tour-signin signs the tour user in once so the backend has its user row for the
 * seed; @tour-capture runs after the seed.
 */
interface Tour {
  organizationId: string;
  organizationName: string;
  projectId: string;
  projectName: string;
  time: string;
  deliveredId: string;
  deadLetteredId: string;
}

// The dashboard's desktop layout with a main region (900 pixels) just wide enough for its tables.
const VIEWPORT = { width: 1140, height: 900 };
const CLIP_HEIGHT = 520;

function tour(): Tour {
  return JSON.parse(readFileSync(stateFile('tour.json'), 'utf8')) as Tour;
}

/**
 * Captures screens/<name>.png of the phase's output directory: CLIP_HEIGHT pixels of the main
 * region (without the sidebar), from the page's top or, with `endAt`, ending just below that element
 * (a table under filters or a summary). With the harness's indexed colours, that keeps the tour page
 * within the site's first-load budget (Section 10).
 */
async function capture(page: Page, name: string, ready: Locator, endAt?: Locator): Promise<void> {
  await expect(ready).toBeVisible();
  await page.waitForLoadState('networkidle');
  // The default theme that every visitor sees: no theme cookie, so the root layout renders dark.
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
  await expect(page.locator('html')).toHaveCSS('color-scheme', 'dark');
  const main = await page.locator('main').boundingBox();
  expect(main, 'the page has a main region').not.toBeNull();
  const end = endAt === undefined ? null : await endAt.boundingBox();
  const top = end === null ? 0 : Math.max(0, Math.round(end.y + end.height + 24 - CLIP_HEIGHT));
  const directory = path.join(required('DOCS_E2E_OUTPUT_DIR'), 'screens');
  mkdirSync(directory, { recursive: true });
  await page.screenshot({
    path: path.join(directory, `${name}.png`), animations: 'disabled', caret: 'hide', scale: 'css',
    clip: { x: main!.x, y: top, width: Math.min(main!.width, VIEWPORT.width - main!.x), height: CLIP_HEIGHT },
  });
}

test('givenTourUser_whenSignedIn_thenUserKnownToTheBackend', { tag: '@tour-signin' }, async ({ page }) => {
  // When
  await signIn(page, users()['tour']!, '/onboarding');

  // Then: a user without memberships lands on the onboarding page
  await expect(page.getByRole('heading', { level: 1 })).toBeVisible();
});

test('givenSeededOrganization_whenToured_thenEveryScreenCaptured', { tag: '@tour-capture' }, async ({ page }) => {
  // Given: the seeded data set, the clock frozen at its time, a fixed viewport without motion, and
  // no theme cookie (the dashboard's theme comes from it, not from the device's colour scheme)
  const seeded = tour();
  await page.setViewportSize(VIEWPORT);
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await page.clock.setFixedTime(new Date(seeded.time));
  await signIn(page, users()['tour']!, `/organizations/${seeded.organizationId}`);
  const heading = (name: string) => page.getByRole('heading', { level: 1, name });

  // When / Then: each screen of the tour
  await page.goto(`/organizations/${seeded.organizationId}`);
  await capture(page, 'organization-overview', heading(seeded.organizationName));
  await page.goto(`/projects/${seeded.projectId}`);
  await capture(page, 'project-overview', heading(seeded.projectName));
  await page.goto(`/projects/${seeded.projectId}/api-keys`);
  await capture(page, 'api-keys', heading('API keys'));
  await page.goto(`/projects/${seeded.projectId}/endpoints`);
  await capture(page, 'endpoints', heading('Endpoints'));
  await page.goto(`/projects/${seeded.projectId}/deliveries`);
  await capture(page, 'deliveries', heading('Deliveries'), page.getByRole('main').getByRole('table'));
  await page.goto(`/projects/${seeded.projectId}/deliveries/${seeded.deliveredId}`);
  const attempts = page.getByRole('table', { name: 'Attempts' });
  await capture(page, 'delivery-detail', attempts, attempts);
  await page.goto(`/projects/${seeded.projectId}/deliveries/${seeded.deadLetteredId}`);
  await page.getByRole('button', { name: 'Replay delivery' }).click();
  await capture(page, 'replay', page.getByRole('dialog'));
  await page.goto(`/organizations/${seeded.organizationId}/audit`);
  await capture(page, 'audit-log', heading('Audit log'));
});
