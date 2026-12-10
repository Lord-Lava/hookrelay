import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';

import {
  acceptInvitation,
  createOrganization,
  createProject,
  DASHBOARD,
  expectNoPageScroll,
  expectNoSeriousAxeViolations,
  invite,
  newPersonContext,
  recordCspViolations,
  signIn,
  uniqueName,
  userFor,
} from './support.ts';

/**
 * The audit log of step F.7 (docs/FRONTEND_PLAN.md F.7 J and M; design E.19) against the real
 * stack: an admin reads the organization's changes newest first with their actors, filters them by
 * project, and an invalid filter is a field error; a developer gets the permission page.
 */

/** The action labels of the audit table's rows, in the order shown. */
function actionLabels(page: Page): Promise<string[]> {
  return page
    .getByRole('table', { name: 'Changes, newest first' })
    .locator('tbody tr')
    .evaluateAll((rows) => rows.map((row) => (row.querySelectorAll('td')[1]?.firstElementChild?.textContent ?? '').trim()));
}

/** The row of the first change with this action label. */
function rowOf(page: Page, label: string) {
  return page.getByRole('table', { name: 'Changes, newest first' }).locator('tbody tr').filter({ hasText: label }).first();
}

test('givenAdmin_whenOpeningAuditLog_thenRecentActionsListedNewestFirst', async ({ page, browser }, testInfo) => {
  // Given: an owner who creates, renames and invites, then an admin who joins
  const owner = userFor(testInfo, 'auditOwner');
  const admin = userFor(testInfo, 'auditAdmin');
  await signIn(page, owner);
  const organizationId = await createOrganization(page, uniqueName('Audit journey'));
  await page.goto(`/organizations/${organizationId}/settings`);
  const renamed = uniqueName('Audited');
  await page.getByLabel('Organization name', { exact: true }).fill(renamed);
  await page.getByRole('button', { name: 'Save name' }).click();
  await expect(page.getByText('Organization name saved.')).toBeVisible();
  const projectName = uniqueName('audited-api');
  await createProject(page, organizationId, projectName, 'Production');
  const acceptUrl = await invite(page, organizationId, admin.email, 'Admin');
  const context = await newPersonContext(browser);
  const adminPage = await context.newPage();
  const violations = await recordCspViolations(adminPage);
  await acceptInvitation(adminPage, acceptUrl, admin);

  // When: the admin opens the sidebar's Audit log
  await adminPage.getByRole('navigation', { name: 'Main' }).getByRole('link', { name: 'Audit log' }).click();
  await adminPage.waitForURL(`${DASHBOARD}/organizations/${organizationId}/audit`);

  // Then: newest first; the joining (one transaction, so either order) before the invitation, then
  // the project, the rename and the creation, each with its actor
  await expect(adminPage.getByRole('heading', { level: 1, name: 'Audit log' })).toBeVisible();
  // A fresh document for the scans: the invitation's Server Action re-rendered the one the link opened in.
  await adminPage.reload();
  // The page streams in after its loading state: wait for the list before reading it.
  await expect(rowOf(adminPage, 'Created the organization')).toBeVisible();
  const labels = await actionLabels(adminPage);
  const at = (label: string): number => labels.indexOf(label);
  for (const label of ['Accepted an invitation', 'Added a member', 'Invited someone', 'Created a project', 'Renamed the organization', 'Created the organization']) {
    expect(at(label), `${label} in ${JSON.stringify(labels)}`).toBeGreaterThanOrEqual(0);
  }
  expect(Math.max(at('Accepted an invitation'), at('Added a member'))).toBeLessThan(at('Invited someone'));
  expect(at('Invited someone')).toBeLessThan(at('Created a project'));
  expect(at('Created a project')).toBeLessThan(at('Renamed the organization'));
  expect(at('Renamed the organization')).toBeLessThan(at('Created the organization'));
  await expect(rowOf(adminPage, 'Invited someone')).toContainText(owner.email);
  await expect(rowOf(adminPage, 'Accepted an invitation')).toContainText(admin.email);
  await expect(rowOf(adminPage, 'Created a project')).toContainText(projectName);
  // timestamps are focusable for their exact time; long values are cut in the list
  await expect(rowOf(adminPage, 'Created the organization').locator('time')).toHaveAttribute('tabindex', '0');
  await expectNoSeriousAxeViolations(adminPage, testInfo, 'audit log');
  await adminPage.setViewportSize({ width: 320, height: 640 });
  await expectNoPageScroll(adminPage, 'audit log at 320 px');
  await adminPage.setViewportSize({ width: 1280, height: 720 });

  // When: the project filter
  await adminPage.getByLabel('Project', { exact: true }).selectOption({ label: `${projectName} (Production)` });
  await adminPage.getByRole('button', { name: 'Apply' }).click();
  await adminPage.waitForURL(/projectId=/);

  // Then: only that project's change
  await expect.poll(() => actionLabels(adminPage)).toEqual(['Created a project']);
  await expect(adminPage.getByLabel('Project', { exact: true })).toHaveValue(new URL(adminPage.url()).searchParams.get('projectId') ?? '');
  await expectNoSeriousAxeViolations(adminPage, testInfo, 'audit log filtered by project');

  // When: an invalid filter value in the address
  await adminPage.goto(`/organizations/${organizationId}/audit?limit=50&projectId=checkout-api`);

  // Then: a field error and no list
  const summary = adminPage.locator('main [tabindex="-1"]', { hasText: 'There is a problem' });
  await expect(summary).toBeFocused();
  await expect(summary.getByRole('link', { name: 'Choose a project from the list, or all projects.' })).toBeVisible();
  await expect(adminPage.getByRole('table', { name: 'Changes, newest first' })).toHaveCount(0);
  expect(violations).toEqual([]);
  await context.close();
});

test('givenDeveloper_whenOpeningAuditLog_thenForbiddenPage', async ({ page, browser }, testInfo) => {
  // Given: a developer of an owner's organization
  const owner = userFor(testInfo, 'auditOwner');
  const developer = userFor(testInfo, 'auditDeveloper');
  await signIn(page, owner);
  const organizationId = await createOrganization(page, uniqueName('Audit forbidden'));
  const acceptUrl = await invite(page, organizationId, developer.email, 'Developer');
  const context = await newPersonContext(browser);
  const developerPage = await context.newPage();
  await acceptInvitation(developerPage, acceptUrl, developer);

  // When
  const navigation = developerPage.getByRole('navigation', { name: 'Main' });
  await expect(navigation.getByRole('link', { name: 'Members' })).toBeVisible();
  await expect(navigation.getByRole('link', { name: 'Audit log' })).toHaveCount(0);
  await developerPage.goto(`/organizations/${organizationId}/audit`);

  // Then: the permission page (AUDIT_READ is for owners and admins), without the list
  await expect(developerPage.getByRole('heading', { level: 1, name: 'You do not have permission' })).toBeVisible();
  await expect(developerPage.getByRole('table')).toHaveCount(0);
  await expectNoSeriousAxeViolations(developerPage, testInfo, 'audit log forbidden');
  await context.close();
});
