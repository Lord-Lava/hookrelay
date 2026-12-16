import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';

import { randomUUID } from 'node:crypto';

import {
  acceptInvitation,
  auditPagingSeedFor,
  createOrganization,
  createProject,
  DASHBOARD,
  expectNoPageScroll,
  expectNoSeriousAxeViolations,
  expectTableWidthIndependentOfTimeText,
  expectTableWithinItsWidth,
  invite,
  newPersonContext,
  recordCspViolations,
  signIn,
  uniqueName,
  userFor,
} from './support.ts';
import { brand } from '../src/lib/brand.ts';

/**
 * The audit log of step F.7 (docs/FRONTEND_PLAN.md F.7 J and M; design E.19) against the real
 * stack: an admin reads the organization's changes newest first with their actors, filters them by
 * project, and an invalid filter is a field error; the harness's seeded audit log pages by 50 with
 * the filter kept, shows the system and operator actors and keeps the contract's widest row inside
 * the table's region, and a broken page link offers the first page; a developer gets the permission
 * page.
 */

const CAPTION = 'Changes, newest first';

/** The action labels of the audit table's rows, in the order shown. */
function actionLabels(page: Page): Promise<string[]> {
  return page
    .getByRole('table', { name: 'Changes, newest first' })
    .locator('tbody tr')
    .evaluateAll((rows) => rows.map((row) => (row.querySelectorAll('td')[1]?.firstElementChild?.textContent ?? '').trim()));
}

/** The audit table's rows. */
function rows(page: Page) {
  return page.getByRole('table', { name: CAPTION }).locator('tbody tr');
}

/** Each row's whole text, the full target ID included (visually hidden), which tells the rows apart. */
function rowTexts(page: Page): Promise<string[]> {
  return rows(page).evaluateAll((elements) => elements.map((element) => element.textContent ?? ''));
}

/** A pager link's target, as path, limit, cursor presence, project filter and fragment. */
async function pagerTarget(page: Page, name: 'Next page' | 'First page'): Promise<[string, string | null, boolean, string | null, string]> {
  const href = (await page.getByRole('navigation', { name: 'Pagination' }).getByRole('link', { name }).getAttribute('href')) ?? '';
  const url = new URL(href, DASHBOARD);
  return [url.pathname, url.searchParams.get('limit'), url.searchParams.has('cursor'), url.searchParams.get('projectId'), url.hash];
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
  // timestamps are not Tab stops (decision Q-D8 as refined in F.9): screen readers read the exact
  // time from the visually hidden text after each, keyboard users switch the list to exact times
  const created = rowOf(adminPage, 'Created the organization').locator('time');
  await expect(created).not.toHaveAttribute('tabindex');
  await expect(created.locator('xpath=following-sibling::span[1]')).toContainText('UTC');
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

  // Then: a field error and no list; the state is a fresh document, so both browsers scan it (review T3)
  const summary = adminPage.locator('main [tabindex="-1"]', { hasText: 'There is a problem' });
  await expect(summary).toBeFocused();
  await expect(summary.getByRole('link', { name: 'Choose a project from the list, or all projects.' })).toBeVisible();
  await expect(adminPage.getByRole('table', { name: 'Changes, newest first' })).toHaveCount(0);
  await expectNoSeriousAxeViolations(adminPage, testInfo, 'audit log with an invalid filter');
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

// ==================== PAGING ====================

test('givenSeededAuditLog_whenPagingWithAndWithoutTheProjectFilter_thenPagesOfFiftyWithTheFilterKept', async ({ page }, testInfo) => {
  test.slow();
  // Given: the harness's audit paging organization (55 events of one project, 5 others, the system
  // and operator actors and the contract's widest row), which the user joins as an admin (2 events)
  const seed = auditPagingSeedFor(testInfo);
  const user = userFor(testInfo, 'auditPaging');
  const violations = await recordCspViolations(page);
  await acceptInvitation(page, `${DASHBOARD}/invitations/accept#token=${seed.token}`, user);
  await expect(page.getByRole('status')).toContainText(`You joined ${seed.organizationName} as Admin.`);
  const path = `/organizations/${seed.organizationId}/audit`;
  const requested: URLSearchParams[] = [];
  page.on('request', (request) => {
    const url = new URL(request.url());
    if (url.origin === DASHBOARD && url.pathname === path) {
      requested.push(url.searchParams);
    }
  });

  // When: the first page
  await page.goto(path);
  await expect(rows(page)).toHaveCount(50);
  const first = await rowTexts(page);

  // Then: 50 rows, no "First page", and "Next page" with the cursor, limit=50 and the list's fragment
  await expect(page.getByRole('navigation', { name: 'Pagination' }).getByRole('link', { name: 'First page' })).toHaveCount(0);
  expect(await pagerTarget(page, 'Next page')).toEqual([path, '50', true, null, '#audit-events']);
  // the system and operator actors, which the stack has no console path for (review T4)
  await expect(rowOf(page, 'Removed a member')).toContainText(brand.productName);
  await expect(rowOf(page, 'Renamed the organization')).toContainText('Operator');
  // and the widest row of the contract (a 320-character email, a 48-character unknown action, seven
  // 200-character detail values) cut inside its columns: the table stays within its width (F.6's check)
  await expect(rowOf(page, 'Z'.repeat(48))).toContainText(seed.wideActorEmail);
  await expectTableWithinItsWidth(page, CAPTION, 'audit log at 1280 px');
  await page.setViewportSize({ width: 320, height: 640 });
  await expectNoPageScroll(page, 'audit log with the widest row at 320 px');
  await expectTableWithinItsWidth(page, CAPTION, 'audit log at 320 px');
  // and its width does not depend on its time text (the server's exact UTC text before hydration)
  await expectTableWidthIndependentOfTimeText(page, CAPTION, 'audit log at 320 px');
  await page.setViewportSize({ width: 1280, height: 720 });

  // When: "Next page" from the keyboard
  await page.getByRole('navigation', { name: 'Pagination' }).getByRole('link', { name: 'Next page' }).focus();
  await page.keyboard.press('Enter');
  await page.waitForURL(/cursor=/);
  await expect(rows(page)).toHaveCount(12);
  const second = await rowTexts(page);

  // Then: the other 12 rows, each of the 62 once; the list's section is the URL's fragment
  expect(new Set([...first, ...second]).size).toBe(62);
  expect(new URL(page.url()).hash).toBe('#audit-events');
  await expect(page.getByRole('navigation', { name: 'Pagination' }).getByRole('link', { name: 'Next page' })).toHaveCount(0);
  expect(await pagerTarget(page, 'First page')).toEqual([path, '50', false, null, '#audit-events']);

  // When: the project filter, then its next page
  await page.goto(path);
  await page.getByLabel('Project', { exact: true }).selectOption({ label: `${seed.projectName} (Production)` });
  await page.getByRole('button', { name: 'Apply' }).click();
  await page.waitForURL(/projectId=/);
  await expect(rows(page)).toHaveCount(50);
  const filtered = await rowTexts(page);
  expect(await pagerTarget(page, 'Next page')).toEqual([path, '50', true, seed.projectId, '#audit-events']);
  await page.getByRole('navigation', { name: 'Pagination' }).getByRole('link', { name: 'Next page' }).click();
  await page.waitForURL(/cursor=/);
  await expect(rows(page)).toHaveCount(5);
  const filteredSecond = await rowTexts(page);

  // Then: 55 rows of the project only, the filter kept by both links and by the select
  expect(new Set([...filtered, ...filteredSecond]).size).toBe(55);
  expect([...filtered, ...filteredSecond].every((text) => text.includes(seed.projectName))).toBe(true);
  expect(await pagerTarget(page, 'First page')).toEqual([path, '50', false, seed.projectId, '#audit-events']);
  await expect(page.getByLabel('Project', { exact: true })).toHaveValue(seed.projectId);
  // and every page the browser asked for, as a document or by the router, named limit=50 with its cursor
  const paged = requested.filter((search) => search.has('cursor'));
  expect(paged.length, 'requests of a next page').toBeGreaterThanOrEqual(2);
  expect(paged.every((search) => search.get('limit') === '50')).toBe(true);
  expect(violations).toEqual([]);
});

test('givenUnlistedProjectOrBrokenPageLink_whenAuditLogOpened_thenFilterShownAndFirstPageOffered', async ({ page }, testInfo) => {
  // Given: the seeded audit log's admin (who joined in the paging test, or joins now)
  const seed = auditPagingSeedFor(testInfo);
  const user = userFor(testInfo, 'auditPaging');
  await signIn(page, user);
  const path = `/organizations/${seed.organizationId}/audit`;
  await page.goto(path);
  const heading = page.getByRole('heading', { level: 1 });
  await expect(heading).toBeVisible();
  if ((await heading.textContent()) === 'Page not found') {
    await acceptInvitation(page, `${DASHBOARD}/invitations/accept#token=${seed.token}`, user);
  }

  // When: a valid project ID that the organization's list does not hold
  const unlisted = randomUUID();
  await page.goto(`${path}?limit=50&projectId=${unlisted}`);

  // Then: the select shows that project, not "All projects"; the filtered empty list says so (design D.6)
  await expect(page.getByLabel('Project', { exact: true })).toHaveValue(unlisted);
  await expect(page.getByLabel('Project', { exact: true }).locator('option:checked')).toHaveText(`Project ${unlisted.slice(0, 8)}…`);
  const empty = page.getByRole('region', { name: 'Audit events' });
  await expect(empty).toContainText('No changes match these filters.');
  await expect(empty.getByRole('link', { name: 'Clear filters' })).toHaveAttribute('href', `${path}?limit=50`);
  await expect(page.getByRole('heading', { name: 'No changes recorded yet' })).toHaveCount(0);
  await expectNoSeriousAxeViolations(page, testInfo, 'audit log, filtered and empty');

  // When / Then: a page size out of range and a malformed cursor are no field's error: the page offers the first page
  for (const broken of ['limit=500', 'limit=50&cursor=%25%25%25']) {
    await page.goto(`${path}?projectId=${seed.projectId}&${broken}`);
    await expect(page.getByRole('heading', { level: 2, name: 'This page link is no longer valid' })).toBeVisible();
    await expect(page.getByRole('link', { name: 'First page' })).toHaveAttribute('href', `${path}?limit=50&projectId=${seed.projectId}#audit-events`);
    await expect(page.getByText('There is a problem')).toHaveCount(0);
    await expect(page.getByRole('table', { name: CAPTION })).toHaveCount(0);
  }
  await expectNoSeriousAxeViolations(page, testInfo, 'audit log with a broken page link');
});
