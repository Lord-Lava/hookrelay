import { randomBytes } from 'node:crypto';

import { expect, request as playwrightRequest, test } from '@playwright/test';
import type { Page } from '@playwright/test';

import { formatTooltip } from '../src/lib/time.ts';

import { expectNoMatch, expectSecretAbsent, expectTextPresent } from './leak-safe.ts';
import {
  acceptInvitation,
  accountMenu,
  createOrganization,
  CROSS_SITE_ORIGIN,
  DASHBOARD,
  expectNoPageScroll,
  expectNoSeriousAxeViolations,
  invite,
  newPersonContext,
  ORGANIZATION_URL,
  pagingSeedFor,
  recordCspViolations,
  setDashboardAccessTokenLifespan,
  setEmailVerified,
  signIn,
  signOut,
  uniqueName,
  userFor,
  waitForIdleRead,
} from './support.ts';

/**
 * The organization pages of step F.4 (docs/FRONTEND_PLAN.md F.4 J) against the real stack: the
 * first sign-in and onboarding, the role-dependent members page, a crafted Server Action input that
 * only the backend refuses, keyset paging over sixty members, axe on every page, and the
 * null-Origin Server Action posts that the proxy refuses with and without the session cookie.
 */

// ==================== SIGN-IN AND ONBOARDING ====================

test('givenTestUser_whenSigningIn_thenOrganizationsOrOnboardingShown', async ({ page }, testInfo) => {
  // Given
  const user = userFor(testInfo, 'primary');
  const violations = await recordCspViolations(page);

  // When: a sign-in with the default return path
  await signIn(page, user);

  // Then: /organizations, or /onboarding for a user without a membership; the user's email in the shell
  await expect(page).toHaveURL(/^https:\/\/app\.localhost\/(organizations|onboarding)$/);
  await expect(page.getByRole('heading', { level: 1, name: /^(Your organizations|Create your organization)$/ })).toBeVisible();
  await expect(accountMenu(page)).toContainText(user.email);
  await expect(page.getByRole('banner')).toBeVisible();
  await expect(page.getByRole('main')).toBeVisible();
  expect(violations).toEqual([]);
});

test('givenNewUser_whenSignedIn_thenOnboardingCreatesOrganizationAndShowsOwnerRole', async ({ page }, testInfo) => {
  // Given: a user without any membership
  const user = userFor(testInfo, 'newcomer');
  const violations = await recordCspViolations(page);
  const name = uniqueName('Onboarding');

  // When: the first sign-in lands on /onboarding, where the user creates an organization
  await signIn(page, user);
  await expect(page).toHaveURL(`${DASHBOARD}/onboarding`);
  await expect(page.getByRole('heading', { level: 1, name: 'Create your organization' })).toBeVisible();
  await page.getByLabel('Organization name').fill(name);
  await page.getByRole('button', { name: 'Create organization' }).click();

  // Then: the organization's overview, with the owner's role and sections
  await page.waitForURL(ORGANIZATION_URL);
  await expect(page.getByRole('heading', { level: 1, name })).toBeVisible();
  await expect(page.getByText('Your role: Owner')).toBeVisible();
  const navigation = page.getByRole('navigation', { name: 'Main' });
  for (const section of ['Overview', 'Members', 'Invitations', 'Settings']) {
    await expect(navigation.getByRole('link', { name: section })).toBeVisible();
  }
  await expect(navigation.getByRole('link', { name: 'Overview' })).toHaveAttribute('aria-current', 'page');
  await page.goto('/organizations');
  const row = page.getByRole('row', { name: new RegExp(name) });
  await expect(row).toContainText('Owner');
  expect(violations).toEqual([]);
});

// ==================== ROLES ====================

test('givenViewer_whenOpeningMembers_thenNoRoleControlsRendered', async ({ page, browser }, testInfo) => {
  // Given: an owner's organization that a viewer joined through an invitation
  const owner = userFor(testInfo, 'viewerOwner');
  const viewer = userFor(testInfo, 'viewer');
  await signIn(page, owner);
  const organizationId = await createOrganization(page, uniqueName('Viewer journey'));
  const acceptUrl = await invite(page, organizationId, viewer.email, 'Viewer');
  const viewerContext = await newPersonContext(browser);
  const viewerPage = await viewerContext.newPage();
  await acceptInvitation(viewerPage, acceptUrl, viewer);

  // When
  await viewerPage.goto(`/organizations/${organizationId}/members`);

  // Then: roles as text, no Remove, only Leave on the viewer's own row; no Invitations or Settings section
  const table = viewerPage.getByRole('table', { name: 'Members' });
  await expect(table.getByRole('row')).toHaveCount(3);
  await expect(table.getByRole('combobox')).toHaveCount(0);
  await expect(table.getByRole('button', { name: /^Save/ })).toHaveCount(0);
  await expect(table.getByRole('button', { name: /^Remove/ })).toHaveCount(0);
  await expect(table.getByRole('button', { name: 'Leave' })).toHaveCount(1);
  await expect(table.getByRole('row', { name: new RegExp(`${viewer.name} \\(you\\)`) }).getByRole('button', { name: 'Leave' })).toBeVisible();
  const navigation = viewerPage.getByRole('navigation', { name: 'Main' });
  await expect(navigation.getByRole('link', { name: 'Invitations' })).toHaveCount(0);
  await expect(navigation.getByRole('link', { name: 'Settings' })).toHaveCount(0);
  await viewerPage.goto(`/organizations/${organizationId}/invitations`);
  await expect(viewerPage.getByRole('heading', { level: 1, name: 'You do not have permission' })).toBeVisible();
  await viewerContext.close();
});

test('givenAdmin_whenPromotingToOwnerViaCraftedServerActionInput_thenBackend403Shown', async ({ page, browser }, testInfo) => {
  // Given: an admin of an owner's organization; the page offers the admin only Admin, Developer and Viewer
  const owner = userFor(testInfo, 'adminOwner');
  const admin = userFor(testInfo, 'admin');
  await signIn(page, owner);
  const organizationId = await createOrganization(page, uniqueName('Admin journey'));
  const acceptUrl = await invite(page, organizationId, admin.email, 'Admin');
  const adminContext = await newPersonContext(browser);
  const adminPage = await adminContext.newPage();
  await acceptInvitation(adminPage, acceptUrl, admin);
  await adminPage.goto(`/organizations/${organizationId}/members`);
  const select = adminPage.getByLabel('Your role');
  await expect(select.locator('option')).toHaveText(['Admin', 'Developer', 'Viewer']);
  // The table has hydrated (its timestamps turned relative) before the DOM is changed: an option
  // added to the server-rendered HTML before hydration would be discarded by React.
  await expect(adminPage.getByRole('table', { name: 'Members' }).locator('time').first()).toHaveText(/^(just now|\d+ min ago)$/);
  await waitForIdleRead(adminPage);

  // When: the form is changed in the browser to send "owner", which the page never offers
  await select.evaluate((element) => {
    const option = document.createElement('option');
    option.value = 'owner';
    option.textContent = 'Owner';
    element.append(option);
  });
  await select.selectOption('owner');
  const [action] = await Promise.all([
    adminPage.waitForResponse((response) => response.request().method() === 'POST' && response.request().headers()['next-action'] !== undefined),
    adminPage.getByRole('button', { name: 'Save (Your role)' }).click(),
  ]);

  // Then: the Server Action sent it, the backend refused it, and the page says so; the role is unchanged
  expect(action.status()).toBe(200);
  await expect(adminPage.getByRole('status').filter({ hasText: 'You do not have permission. Your role does not allow this action.' })).toBeVisible();
  await adminPage.reload();
  await expect(adminPage.getByLabel('Your role')).toHaveValue('admin');
  await page.goto(`/organizations/${organizationId}/members`);
  await expect(page.getByLabel(`Role of ${admin.name}`)).toHaveValue('admin');
  await adminContext.close();
});

// ==================== PAGING ====================

/** Each row header's own text: the member's name, with " (you)" on the own row, without the email under it. */
function memberNames(page: Page): Promise<string[]> {
  return page
    .getByRole('table', { name: 'Members' })
    .locator('tbody th')
    .evaluateAll((cells) =>
      cells.map((cell) =>
        Array.from(cell.childNodes, (node) => (node.nodeType === Node.TEXT_NODE ? (node.textContent ?? '') : ''))
          .join('')
          .trim(),
      ),
    );
}

test('givenSixtyMembers_whenPaging_thenEachShownOnceInOrder', async ({ page }, testInfo) => {
  // Given: the harness's organization of 59 members, which the paging user joins as the sixtieth
  const seed = pagingSeedFor(testInfo);
  const user = userFor(testInfo, 'paging');
  await acceptInvitation(page, `${DASHBOARD}/invitations/accept#token=${seed.token}`, user);
  const organizationId = ORGANIZATION_URL.exec(new URL(page.url()).pathname)?.[1] ?? '';
  await expect(page.getByRole('status')).toContainText(`You joined ${seed.organizationName} as Viewer.`);

  // When: the first page, then "Next page" until there is none
  await page.goto(`/organizations/${organizationId}/members`);
  // The page streams its loading state first (design D.18): read the rows once the table is shown
  await expect(page.getByRole('table', { name: 'Members' }).locator('tbody tr')).toHaveCount(50);
  const first = await memberNames(page);
  const pagination = page.getByRole('navigation', { name: 'Pagination' });
  await expect(pagination.getByRole('link', { name: 'First page' })).toHaveCount(0);
  const next = pagination.getByRole('link', { name: 'Next page' });
  expect(await next.getAttribute('href')).toMatch(/[?&]limit=50(&|$)/);
  await next.click();
  await page.waitForURL(/cursor=/);
  await expect(page.getByRole('table', { name: 'Members' }).locator('tbody tr')).toHaveCount(10);
  const second = await memberNames(page);

  // Then: 50 and 10, each member once, in join order, the paging user last
  expect(first).toHaveLength(50);
  expect(second).toHaveLength(10);
  expect([...first, ...second]).toEqual([...seed.members, `${user.name} (you)`]);
  await expect(pagination).toContainText('Showing 10 members');
  await expect(pagination.getByRole('link', { name: 'Next page' })).toHaveCount(0);
  await expect(pagination.getByRole('link', { name: 'First page' })).toHaveAttribute('href', `/organizations/${organizationId}/members?limit=50`);
  await page.goBack();
  await page.waitForURL((url) => !url.search.includes('cursor='));
  await expect.poll(() => memberNames(page)).toEqual(first);
});

// ==================== TIMESTAMPS ====================

test('givenMembersPageInKolkata_whenJoinedTimeHovered_thenIcuTooltipStaysOnTheTooltipAndEscapeHidesIt', async ({ browser }, testInfo) => {
  // Given: a browser in a zone with a half-hour offset, and the owner's own row on the members page
  const context = await browser.newContext({ baseURL: DASHBOARD, ignoreHTTPSErrors: true, timezoneId: 'Asia/Kolkata' });
  const page = await context.newPage();
  await signIn(page, userFor(testInfo, 'clockOwner'));
  const organizationId = await createOrganization(page, uniqueName('Timestamps'));
  await page.goto(`/organizations/${organizationId}/members`);
  const time = page.getByRole('table', { name: 'Members' }).locator('time').first();
  const dateTime = (await time.getAttribute('datetime')) ?? '';
  // A hidden tooltip is not in the accessibility tree, so it is located by its role attribute
  const tooltip = page.locator('[role="tooltip"]').first();

  // Then: <time dateTime> carries the console API's instant, and the browser's ICU text equals
  // Node.js's (the strings of test/time.test.ts, in Chromium and Firefox alike)
  expect(dateTime).toMatch(/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?Z$/);
  await expect(tooltip).toHaveText(formatTooltip(dateTime, 'Asia/Kolkata'));
  await expect(time).toHaveText(/^(just now|\d+ min ago)$/);
  await expect(tooltip).toBeHidden();

  // When: the pointer rests on the time, then moves up onto the tooltip
  await time.hover();
  await expect(tooltip).toBeVisible();
  const box = await tooltip.boundingBox();
  expect(box).not.toBeNull();
  await page.mouse.move((box?.x ?? 0) + 4, (box?.y ?? 0) + (box?.height ?? 0) / 2, { steps: 12 });

  // Then: it stays while hovered (WCAG 1.4.13), and Escape hides it without moving the pointer
  await expect(tooltip).toBeVisible();
  await expect(time).not.toBeFocused();
  await page.keyboard.press('Escape');
  await expect(tooltip).toBeHidden();
  await context.close();
});

// ==================== ACCESSIBILITY ====================

test('givenOrganizationPages_whenScannedWithAxe_thenNoSeriousOrCriticalViolations', async ({ page }, testInfo) => {
  test.slow();
  // Given
  const user = userFor(testInfo, 'auditor');
  const violations = await recordCspViolations(page);
  await signIn(page, user);
  await expectNoSeriousAxeViolations(page, testInfo, 'onboarding');
  const organizationId = await createOrganization(page, uniqueName('Accessibility'));
  const base = `/organizations/${organizationId}`;
  // Playwright 1.65.2's Firefox crashed its content process when a complete axe-core scan followed
  // typing into a form field (Playwright's fill, or setting the value from the page) in the same
  // document: the settings page with its error summary and the invitations page with the one-time
  // link, on every run on 2026-12-09 (not a page scanned before any typing, and not with a subset of
  // the rules). Those two states are scanned in Chromium only; their behaviour is still checked in
  // both browsers. Every other state, the pristine settings page included, is scanned in both.
  const scanTypedForms = testInfo.project.name !== 'firefox';

  // When / Then: every F.4 page, the one-time link, the confirmation dialog and the narrow drawer
  await expectNoSeriousAxeViolations(page, testInfo, 'overview');
  await page.goto('/organizations');
  await expectNoSeriousAxeViolations(page, testInfo, 'organizations');
  await page.goto(`${base}/settings`);
  await expectNoSeriousAxeViolations(page, testInfo, 'settings');
  // a new document for the typing, so the pristine scan above and the typing never share one
  await page.reload();
  await page.getByLabel('Organization name', { exact: true }).fill('');
  await page.getByRole('button', { name: 'Save name' }).click();
  await expect(page.locator('main [tabindex="-1"]', { hasText: 'There is a problem' })).toBeFocused();
  await expect(page.getByLabel('Organization name', { exact: true })).toHaveAttribute('aria-invalid', 'true');
  if (scanTypedForms) {
    await expectNoSeriousAxeViolations(page, testInfo, 'settings with an error summary');
  }
  await page.goto(`${base}/members`);
  await expectNoSeriousAxeViolations(page, testInfo, 'members');
  // the page streams the segment's loading state (design D.18) first, then the members table
  const html = await (await page.request.get(`${base}/members`)).text();
  expect(html).toMatch(/<p role="status" class="visuallyHidden">Loading…<\/p>/);
  expect(html.indexOf('Loading…')).toBeLessThan(html.indexOf('<table'));
  // the table's empty status region is in the accessibility tree before its first message
  await expect(page.getByRole('status').and(page.locator('[tabindex="-1"]'))).toHaveCount(1);
  // a problem under the page's own header is an h2: one h1 per page
  await page.goto(`${base}/members?cursor=${encodeURIComponent('not a cursor')}&limit=50`);
  await expect(page.getByRole('heading', { level: 2, name: 'This page link is no longer valid' })).toBeVisible();
  await expect(page.getByRole('heading', { level: 1 })).toHaveText(['Members']);
  await expectNoSeriousAxeViolations(page, testInfo, 'members, invalid page link');
  await page.goto(`${base}/invitations`);
  await expectNoSeriousAxeViolations(page, testInfo, 'invitations, empty');
  await invite(page, organizationId, `axe-${randomBytes(4).toString('hex')}@example.test`, 'Viewer');
  if (scanTypedForms) {
    await expectNoSeriousAxeViolations(page, testInfo, 'invitations with the one-time link');
  }
  // a second invitation from the same page, so the table (and its status message) stays after one
  // is revoked; the Server Action request carries the new address only, never the first link's
  // token (the form's previous state stays in the browser)
  const revoked = `axe-revoked-${randomBytes(4).toString('hex')}@example.test`;
  const firstLink = await page.locator('code', { hasText: '/invitations/accept#token=' }).textContent();
  await page.getByLabel('Email address').fill(revoked);
  await page.getByLabel('Role', { exact: true }).selectOption({ label: 'Viewer' });
  const [second] = await Promise.all([
    page.waitForRequest((request) => request.method() === 'POST' && request.headers()['next-action'] !== undefined),
    page.getByRole('button', { name: 'Create invitation' }).click(),
  ]);
  const body = second.postDataBuffer()?.toString('utf8') ?? '';
  expectTextPresent(body, revoked, 'the second invitation\'s request');
  expectNoMatch(body, /hri_/, 'the second invitation\'s request');
  expectSecretAbsent(body, new URL(firstLink ?? 'https://x.invalid').hash.slice('#token='.length) || 'no first link', 'the second invitation\'s request');
  await expect
    .poll(async () => (await page.locator('code', { hasText: '/invitations/accept#token=' }).textContent()) !== firstLink, { message: 'the first invitation\'s link is still shown' })
    .toBe(true);
  // a refused invitation keeps the chosen role (React resets the form after an action; the select
  // would otherwise fall back to Developer)
  await page.getByLabel('Email address').fill('not-an-address');
  await page.getByLabel('Role', { exact: true }).selectOption({ label: 'Admin' });
  await page.getByRole('button', { name: 'Create invitation' }).click();
  await expect(page.getByLabel('Email address')).toHaveAttribute('aria-invalid', 'true');
  await expect(page.getByLabel('Email address')).toHaveValue('not-an-address');
  await expect(page.getByLabel('Role', { exact: true })).toHaveValue('admin');
  await page.reload();
  const revoke = page.getByRole('button', { name: `Revoke the invitation for ${revoked}` });
  const dialog = page.getByRole('dialog');
  await revoke.click();
  await expect(dialog).toBeVisible();
  await expect(dialog.getByRole('button', { name: 'Cancel' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'revoke dialog');
  await page.keyboard.press('Escape');
  await expect(dialog).toHaveCount(0);
  await expect(revoke).toBeFocused();
  // a close that the browser makes on its own (without a cancelable cancel event) leaves the
  // dialog able to open again
  await revoke.click();
  await expect(dialog).toBeVisible();
  await dialog.evaluate((element) => (element as HTMLDialogElement).close());
  await expect(dialog).toHaveCount(0);
  await revoke.click();
  await expect(dialog).toBeVisible();
  // the revoked row's button is gone: focus moves to the status message once the dialog has closed
  await dialog.getByRole('button', { name: 'Revoke invitation' }).click();
  await expect(dialog).toHaveCount(0);
  await expect(page.getByRole('status').filter({ hasText: `Invitation for ${revoked} revoked.` })).toBeFocused();
  await expect(revoke).toHaveCount(0);
  // revoking the last one swaps the table for the empty state; its message stays and takes focus
  await page.getByRole('button', { name: /^Revoke the invitation for / }).click();
  await dialog.getByRole('button', { name: 'Revoke invitation' }).click();
  await expect(page.getByRole('heading', { level: 2, name: 'No open invitations' })).toBeVisible();
  await expect(page.getByRole('table', { name: 'Open invitations' })).toHaveCount(0);
  await expect(page.getByRole('status').filter({ hasText: /^Invitation for axe-[0-9a-f]{8}@example\.test revoked\.$/ })).toBeFocused();
  await page.goto(`/organizations/${crypto.randomUUID()}`);
  await expect(page.getByRole('heading', { level: 1, name: 'Page not found' })).toBeVisible();
  await expectNoSeriousAxeViolations(page, testInfo, 'not found');
  await page.setViewportSize({ width: 375, height: 800 });
  await page.goto(`${base}/members`);
  await page.getByRole('button', { name: 'Open navigation' }).click();
  const drawer = page.getByRole('dialog', { name: 'Navigation' });
  await expect(drawer.getByRole('button', { name: 'Close navigation' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'drawer at 375 px');
  // Escape in the organization switcher inside the drawer closes the switcher only
  const switcher = drawer.locator('details').filter({ has: page.locator('summary', { hasText: 'switch organization' }) });
  await switcher.locator('summary').click();
  await expect(switcher).toHaveAttribute('open');
  await page.keyboard.press('Escape');
  await expect(switcher).not.toHaveAttribute('open');
  await expect(drawer).toBeVisible();
  await expect(switcher.locator('summary')).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(page.getByRole('button', { name: 'Open navigation' })).toBeFocused();
  await page.setViewportSize({ width: 1280, height: 720 });
  await page.goto('/invitations/accept#token=hri_incomplete');
  await expect(page.getByRole('heading', { level: 1, name: 'This invitation link is incomplete' })).toBeVisible();
  await expectNoSeriousAxeViolations(page, testInfo, 'invitation accept, incomplete link');
  await signOut(page);
  await expectNoSeriousAxeViolations(page, testInfo, 'signed out');
  expect(violations).toEqual([]);
});

// ==================== REFLOW ====================

test('givenViewport320_whenShellAndPublicPagesOpened_thenNoPageLevelHorizontalScroll', async ({ page }, testInfo) => {
  // Given: a signed-in owner of an organization with an open invitation, at 320 x 640 CSS px
  await signIn(page, userFor(testInfo, 'narrowOwner'));
  const organizationId = await createOrganization(page, uniqueName('Reflow at three hundred and twenty'));
  const base = `/organizations/${organizationId}`;
  await invite(page, organizationId, `reflow-${randomBytes(4).toString('hex')}@example.test`, 'Developer');
  await page.setViewportSize({ width: 320, height: 640 });

  // When / Then: the shell's pages (tables scroll inside their own region), then the public shell
  // signed in (with the account menu) and signed out
  const pages: ReadonlyArray<readonly [label: string, path: string, heading: string | RegExp]> = [
    ['organizations', '/organizations', 'Your organizations'],
    ['onboarding', '/onboarding', /^Create (your|an) organization$/],
    ['overview', base, /^Reflow at three hundred and twenty /],
    ['members', `${base}/members`, 'Members'],
    ['invitations', `${base}/invitations`, 'Invitations'],
    ['settings', `${base}/settings`, 'Organization settings'],
    ['not found', `/organizations/${crypto.randomUUID()}`, 'Page not found'],
    ['invitation accept, signed in', '/invitations/accept#token=hri_incomplete', 'This invitation link is incomplete'],
  ];
  for (const [label, path, heading] of pages) {
    await page.goto(path);
    await expect(page.getByRole('heading', { level: 1, name: heading })).toBeVisible();
    await expectNoPageScroll(page, `${label} at 320 px`);
    // every shell carries the link to the licence notices at the foot of its main column
    await expect(page.getByRole('main').getByRole('link', { name: 'Third-party notices' })).toHaveAttribute('href', '/third-party-notices');
  }
  await page.goto(`${base}/members`);
  await page.getByRole('button', { name: 'Open navigation' }).click();
  await expect(page.getByRole('dialog', { name: 'Navigation' })).toBeVisible();
  await expectNoPageScroll(page, 'the navigation drawer at 320 px');
  await page.keyboard.press('Escape');
  await page.goto('/invitations/accept#token=hri_incomplete');
  await signOut(page);
  await expect(page.getByRole('heading', { level: 1, name: 'You are signed out' })).toBeVisible();
  await expectNoPageScroll(page, 'signed out at 320 px');
});

// ==================== EMAIL VERIFICATION ====================

test('givenEmailNoLongerVerified_whenOpeningDashboard_thenVerifyEmailShownWithoutAxeViolations', async ({ page }, testInfo) => {
  // Given: a signed-in user whose address Keycloak then marks unverified. A user created unverified
  // would meet Keycloak's own verify-email step at sign-in (the realm sets verifyEmail), so the flag
  // changes after sign-in; a short access-token lifespan makes the next render refresh the token,
  // which carries the new email_verified to the backend.
  const user = userFor(testInfo, 'unverified');
  const violations = await recordCspViolations(page);
  const restoreLifespan = await setDashboardAccessTokenLifespan(20);
  try {
    await signIn(page, user);
    await setEmailVerified(user, false);

    // When: a dashboard route is opened (each try is a new render with a refreshed token)
    await expect
      .poll(
        async () => {
          await page.goto('/organizations');
          return new URL(page.url()).pathname;
        },
        { timeout: 30_000 },
      )
      .toBe('/verify-email');

    // Then: the verify-email page, without the axe violations of serious or critical impact
    await expect(page.getByRole('heading', { level: 1, name: 'Verify your email address' })).toBeVisible();
    await expect(page.getByText(`We sent a verification link to ${user.email}. Open it, then sign in again to continue.`)).toBeVisible();
    await expectNoSeriousAxeViolations(page, testInfo, 'verify email');
    await page.setViewportSize({ width: 320, height: 640 });
    await expectNoPageScroll(page, 'verify email at 320 px');
    await page.setViewportSize({ width: 1280, height: 720 });
    await page.goto('/onboarding');
    await expect(page).toHaveURL(`${DASHBOARD}/verify-email`);
    expect(violations).toEqual([]);
  } finally {
    await restoreLifespan();
  }
});

// ==================== NULL-ORIGIN SERVER ACTIONS ====================

interface CapturedAction {
  readonly actionId: string;
  readonly contentType: string;
  readonly routerStateTree: string | undefined;
  readonly body: Buffer;
}

/**
 * Submits the settings page's rename form in the browser with `name` and captures the Server Action
 * request (its real Next-Action ID, encoding and body) without letting it reach the server.
 */
async function captureRenameAction(page: Page, settingsPath: string, name: string): Promise<CapturedAction> {
  let captured: CapturedAction | undefined;
  await page.goto(settingsPath);
  await waitForIdleRead(page);
  await page.route(`${DASHBOARD}${settingsPath}`, async (route) => {
    const headers = route.request().headers();
    if (route.request().method() === 'POST' && headers['next-action'] !== undefined) {
      captured = {
        actionId: headers['next-action'],
        contentType: headers['content-type'] ?? '',
        routerStateTree: headers['next-router-state-tree'],
        body: route.request().postDataBuffer() ?? Buffer.alloc(0),
      };
      await route.abort();
      return;
    }
    await route.continue();
  });
  await page.getByLabel('Organization name', { exact: true }).fill(name);
  await page.getByRole('button', { name: 'Save name' }).click();
  await expect.poll(() => captured !== undefined).toBe(true);
  await page.unroute(`${DASHBOARD}${settingsPath}`);
  return captured as CapturedAction;
}

async function expectOrganizationName(page: Page, settingsPath: string, name: string): Promise<void> {
  await page.goto(settingsPath);
  await expect(page.getByLabel('Organization name', { exact: true })).toHaveValue(name);
}

test('givenCraftedServerActionPostWithNullOrigin_whenSubmitted_thenForbidden', async ({ page }, testInfo) => {
  // Given: the rename action's real ID, and an attacker page on another site whose sandboxed frame
  // (an opaque origin, so the browser sends Origin: null) posts the form encoding of that action
  const owner = userFor(testInfo, 'originOwner');
  await signIn(page, owner);
  const name = uniqueName('Null origin frame');
  const organizationId = await createOrganization(page, name);
  const settingsPath = `/organizations/${organizationId}/settings`;
  const { actionId } = await captureRenameAction(page, settingsPath, 'Renamed by the frame');
  const frame = `<!DOCTYPE html><form method="post" enctype="multipart/form-data" action="${DASHBOARD}${settingsPath}">
    <input type="hidden" name="$ACTION_ID_${actionId}" value=""><input type="hidden" name="name" value="Renamed by the frame">
    </form><script>document.forms[0].submit();</script>`;
  // Chromium's Local Network Access check blocks a public page's frame from navigating to the local
  // e2e stack; in production both sites are public, so the test grants what production would not need.
  await page.context().grantPermissions(['local-network-access'], { origin: CROSS_SITE_ORIGIN });
  await page.route(`${CROSS_SITE_ORIGIN}/**`, (route) =>
    route.fulfill({
      contentType: 'text/html',
      body: `<!DOCTYPE html><title>Elsewhere</title><iframe sandbox="allow-forms allow-scripts" srcdoc="${frame.replaceAll('"', '&quot;')}"></iframe>`,
    }),
  );

  // When
  const [response] = await Promise.all([
    page.waitForResponse((candidate) => candidate.url() === `${DASHBOARD}${settingsPath}` && candidate.request().method() === 'POST'),
    page.goto(`${CROSS_SITE_ORIGIN}/frame`),
  ]);

  // Then: the proxy refused it before Next.js saw the action, and the name is unchanged. The body is
  // not read: the answer's frame-ancestors 'none' keeps the browser from showing it in the frame, and
  // Firefox discards it (the APIRequestContext test below reads it).
  expect((await response.request().allHeaders())['origin']).toBe('null');
  expect(response.status()).toBe(403);
  expect(response.headers()['content-type']).toMatch(/^text\/plain/);
  await expectOrganizationName(page, settingsPath, name);
});

test('givenSignedInSessionCookieAndNullOrigin_whenServerActionPosted_then403AndNoStateChange', async ({ page }, testInfo) => {
  // Given: a signed-in browser's cookies in an APIRequestContext, and a real rename action request
  const owner = userFor(testInfo, 'originOwner');
  await signIn(page, owner);
  const name = uniqueName('Null origin session');
  const organizationId = await createOrganization(page, name);
  const settingsPath = `/organizations/${organizationId}/settings`;
  const crafted = `Renamed with a null origin ${randomBytes(3).toString('hex')}`;
  const action = await captureRenameAction(page, settingsPath, crafted);
  const context = await playwrightRequest.newContext({
    baseURL: DASHBOARD,
    ignoreHTTPSErrors: true,
    storageState: await page.context().storageState(),
  });
  const headers = (origin: string): Record<string, string> => ({
    Origin: origin,
    'Next-Action': action.actionId,
    'Content-Type': action.contentType,
    Accept: 'text/x-component',
    ...(action.routerStateTree === undefined ? {} : { 'Next-Router-State-Tree': action.routerStateTree }),
  });

  // When
  const refused = await context.post(settingsPath, { headers: headers('null'), data: action.body, maxRedirects: 0 });

  // Then: 403 from the proxy, and nothing changed
  expect(refused.status()).toBe(403);
  expect((await refused.text()).trim()).toBe('Forbidden');
  await expectOrganizationName(page, settingsPath, name);

  // and the same request with the dashboard's own Origin is a working action with the session cookie,
  // so only the Origin made the difference
  const accepted = await context.post(settingsPath, { headers: headers(DASHBOARD), data: action.body, maxRedirects: 0 });
  expect(accepted.status()).toBe(200);
  await expectOrganizationName(page, settingsPath, crafted);
  await context.dispose();
});
