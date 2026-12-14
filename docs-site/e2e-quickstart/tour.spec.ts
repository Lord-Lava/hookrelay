import { mkdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { expect, test, type Locator, type Page } from '@playwright/test';
import { required, signIn, stateFile, users } from './support.ts';

/**
 * The dashboard tour's screenshots (docs/DEVELOPER_DOCS_PLAN.md Section 5.5, DD.3 acceptance
 * criterion 3; maintainer decisions #70 and #76): generated, never edited by hand, from the seeded
 * synthetic organization of scripts/verify-docs-quickstart.py --screenshots (fixed names, IDs and
 * times; state file tour.json), with the browser's clock frozen at the data set's time, in UTC and
 * en-GB, so relative times read the same on every run. The account menu (the signed-in user's
 * address) is masked; the data set holds no real address, host or secret, and the only key text on
 * screen is the seeded keys' public prefix. Two phases: @tour-signin signs the tour user in once so
 * the backend has its user row for the seed; @tour-capture runs after the seed.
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

const VIEWPORT = { width: 1280, height: 800 };

function tour(): Tour {
  return JSON.parse(readFileSync(stateFile('tour.json'), 'utf8')) as Tour;
}

/** Captures the viewport as screens/<name>.png of the phase's output directory. */
async function capture(page: Page, name: string, ready: Locator): Promise<void> {
  await expect(ready).toBeVisible();
  await page.waitForLoadState('networkidle');
  const directory = path.join(required('HOOKRELAY_DOCS_E2E_OUTPUT_DIR'), 'screens');
  mkdirSync(directory, { recursive: true });
  await page.screenshot({
    path: path.join(directory, `${name}.png`), animations: 'disabled', caret: 'hide', scale: 'css',
    mask: [page.locator('[data-account-menu]')],
  });
}

test('givenTourUser_whenSignedIn_thenUserKnownToTheBackend', { tag: '@tour-signin' }, async ({ page }) => {
  // When
  await signIn(page, users()['tour']!, '/onboarding');

  // Then: a user without memberships lands on the onboarding page
  await expect(page.getByRole('heading', { level: 1 })).toBeVisible();
});

test('givenSeededOrganization_whenToured_thenEveryScreenCaptured', { tag: '@tour-capture' }, async ({ page }) => {
  // Given: the seeded data set, the clock frozen at its time, a fixed viewport without motion
  const seeded = tour();
  await page.setViewportSize(VIEWPORT);
  await page.emulateMedia({ reducedMotion: 'reduce', colorScheme: 'light' });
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
  await capture(page, 'deliveries', heading('Deliveries'));
  await page.goto(`/projects/${seeded.projectId}/deliveries/${seeded.deliveredId}`);
  await capture(page, 'delivery-detail', page.getByRole('table', { name: 'Attempts' }));
  await page.goto(`/projects/${seeded.projectId}/deliveries/${seeded.deadLetteredId}`);
  await page.getByRole('button', { name: 'Replay delivery' }).click();
  await capture(page, 'replay', page.getByRole('dialog'));
  await page.goto(`/organizations/${seeded.organizationId}/audit`);
  await capture(page, 'audit-log', heading('Audit log'));
});
