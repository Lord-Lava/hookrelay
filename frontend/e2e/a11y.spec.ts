import { readFileSync } from 'node:fs';

import { expect, test } from '@playwright/test';
import type { Locator, Page } from '@playwright/test';

import { expectSecurityHeaders } from './headers.ts';
import { tabTo } from './keyboard.ts';
import { deadLetteredDelivery, deliveriesOf, endpointViaApi, eventViaApi, machineApi, oneTimeSigningSecret, openDelivery, projectWithKey, receiver } from './operations.ts';
import { everyRoute, seedEveryRoute } from './routes.ts';
import {
  accountMenu,
  createApiKey,
  createOrganization,
  DASHBOARD,
  expectNoPageScroll,
  expectNoSeriousAxeViolations,
  invite,
  newPersonContext,
  openAcceptLinkAndSignIn,
  ORGANIZATION_URL,
  recordCreatedSecret,
  recordCspViolations,
  SESSION_COOKIE,
  setDashboardAccessTokenLifespan,
  setEmailVerified,
  signIn,
  signOut,
  uniqueName,
  userFor,
} from './support.ts';

/**
 * WCAG 2.2 AA checks of every dashboard route (docs/FRONTEND_PLAN.md F.9 D, H, J and M; design G),
 * in Chromium and Firefox, with axe-core's wcag2a, wcag2aa, wcag21a, wcag21aa and wcag22aa rules
 * (support.ts AXE_TAGS): no serious or critical violation and no CSP violation. Every route of
 * section 6 is scanned in a freshly loaded document with seeded data (live in Chromium; in Firefox,
 * whose content process crashed during live scans in CI, as a copy of that document's DOM in a
 * fresh page, as every Firefox scan is: support.ts, expectNoSeriousAxeViolations; the reflow is
 * measured live before); each page also has
 * exactly one h1 and no skipped heading level, and no page-level horizontal scroll at 320 CSS px
 * (WCAG 1.4.10) and at 640 CSS px (1280 px at 200 % zoom, WCAG 1.4.4). The states that a typed field or a Server
 * Action's answer produces, which F.4 to F.7 scanned in Chromium only, are scanned live in Chromium
 * and as copies in Firefox; the event above 64 KiB stays as operations-accessibility.spec.ts scans it.
 */

/** No page-level horizontal scroll at 320 and at 640 CSS px, then back to the desktop width. */
async function expectReflow(page: Page, label: string): Promise<void> {
  for (const width of [320, 640]) {
    await page.setViewportSize({ width, height: width === 320 ? 640 : 400 });
    await expect(page.getByRole('heading', { level: 1 })).toBeVisible();
    await expectNoPageScroll(page, `${label} at ${width} px`);
  }
  await page.setViewportSize({ width: 1280, height: 720 });
}

// ==================== EVERY ROUTE ====================

test('givenEveryRoute_whenScannedWithAxe_thenNoSeriousOrCriticalViolations', async ({ page, browser }, testInfo) => {
  test.setTimeout(600_000);
  // Given: an owner's organization with a project, an API key, an endpoint with a dead-lettered
  // delivery and its event, and an open invitation for a second person
  const owner = userFor(testInfo, 'a11yOwner');
  const invitee = userFor(testInfo, 'a11yInvitee');
  const violations = await recordCspViolations(page);
  // The scans measure the final colours (a button's 120 ms colour transition would be mid-way).
  await page.emulateMedia({ reducedMotion: 'reduce' });
  const seed = await seedEveryRoute(page, owner, 'Every route', invitee);

  // When / Then: every page route of section 6 in a freshly loaded document: the reflow on the live
  // page, then the scan, which Firefox makes on a copy of the same DOM in a fresh page (its content
  // process crashed during a live route scan in CI run 48558675283)
  for (const route of everyRoute(seed)) {
    await page.goto(route.path);
    await expect(page.getByRole('heading', { level: 1, name: route.heading })).toBeVisible();
    await expectReflow(page, route.label);
    await expectNoSeriousAxeViolations(page, testInfo, route.label);
  }

  // the invitation page signed in as the invitee, then a page the developer role may not open
  const inviteeContext = await newPersonContext(browser);
  const inviteePage = await inviteeContext.newPage();
  const inviteeViolations = await recordCspViolations(inviteePage);
  await inviteePage.emulateMedia({ reducedMotion: 'reduce' });
  await openAcceptLinkAndSignIn(inviteePage, seed.acceptUrl, invitee);
  await expectNoSeriousAxeViolations(inviteePage, testInfo, 'invitation accept, signed in');
  await expectReflow(inviteePage, 'invitation accept, signed in');
  await inviteePage.getByRole('button', { name: 'Accept invitation' }).click();
  await inviteePage.waitForURL(ORGANIZATION_URL);
  await inviteePage.goto(`/organizations/${seed.organizationId}/audit`);
  await expect(inviteePage.getByRole('heading', { level: 1, name: 'You do not have permission' })).toBeVisible();
  await expectReflow(inviteePage, 'forbidden');
  await expectNoSeriousAxeViolations(inviteePage, testInfo, 'forbidden');
  // a second permission page (a developer may not manage invitations), and its headers
  await inviteePage.goto(`/organizations/${seed.organizationId}/invitations`);
  await expect(inviteePage.getByRole('heading', { level: 1, name: 'You do not have permission' })).toBeVisible();
  await expectReflow(inviteePage, 'forbidden invitations');
  await expectNoSeriousAxeViolations(inviteePage, testInfo, 'forbidden invitations');
  const forbidden = await inviteePage.request.get(`/organizations/${seed.organizationId}/invitations`, { maxRedirects: 0 });
  expect(forbidden.headers()['content-type'] ?? '').toMatch(/^text\/html/);
  expectSecurityHeaders(forbidden.headersArray(), 'the permission page');
  expect(inviteeViolations).toEqual([]);
  await inviteeContext.close();

  // the public pages: signed out, and the route handlers' pages (a sign-in callback without its
  // login, sign-in unavailable, the loop breaker for a cookie that names no session); a live page
  // first (Firefox's last scan left a copy)
  await page.goto('/organizations');
  await signOut(page);
  await expectReflow(page, 'signed out');
  await expectNoSeriousAxeViolations(page, testInfo, 'signed out');
  await page.goto('/auth/callback?code=e2e-code&state=e2e-state');
  await expect(page.getByRole('heading', { level: 1, name: 'Sign-in expired, start again' })).toBeVisible();
  await expectReflow(page, 'sign-in expired');
  await expectNoSeriousAxeViolations(page, testInfo, 'sign-in expired');
  await page.goto('/auth/sign-in-unavailable?returnTo=%2Forganizations');
  await expect(page.getByRole('heading', { level: 1, name: 'Sign-in is temporarily unavailable' })).toBeVisible();
  await expectReflow(page, 'sign-in unavailable');
  await expectNoSeriousAxeViolations(page, testInfo, 'sign-in unavailable');
  await page.context().addCookies([{ name: SESSION_COOKIE, value: 'A'.repeat(43), url: `${DASHBOARD}/`, secure: true, httpOnly: true, sameSite: 'Lax' }]);
  await page.goto('/auth/session-ended?returnTo=%2Forganizations&fresh=1');
  await expect(page.getByRole('heading', { level: 1, name: 'We could not open your dashboard' })).toBeVisible();
  await expectReflow(page, 'loop breaker');
  await expectNoSeriousAxeViolations(page, testInfo, 'loop breaker');
  expect(violations).toEqual([]);
});

test('givenUnverifiedEmail_whenVerifyEmailAndAccountOpened_thenNoSeriousOrCriticalViolations', async ({ page }, testInfo) => {
  // Given: a signed-in user whose address Keycloak then marks unverified (as F.4's verify-email
  // test: a short access-token lifespan makes the next render carry the new email_verified)
  const user = userFor(testInfo, 'a11yUnverified');
  const violations = await recordCspViolations(page);
  const restoreLifespan = await setDashboardAccessTokenLifespan(20);
  try {
    await signIn(page, user);
    await setEmailVerified(user, false);
    await expect
      .poll(
        async () => {
          await page.goto('/organizations');
          return new URL(page.url()).pathname;
        },
        { timeout: 30_000 },
      )
      .toBe('/verify-email');

    // When / Then: /verify-email, and /account in its unverified form (decision Q-D4)
    await expect(page.getByRole('heading', { level: 1, name: 'Verify your email address' })).toBeVisible();
    const verifyEmail = await page.request.get('/verify-email', { maxRedirects: 0 });
    expect(verifyEmail.status()).toBe(200);
    expectSecurityHeaders(verifyEmail.headersArray(), 'the unverified /verify-email');
    await expectReflow(page, 'verify email');
    await expectNoSeriousAxeViolations(page, testInfo, 'verify email');
    await page.goto('/account');
    await expect(page.getByRole('heading', { level: 1, name: 'Account' })).toBeVisible();
    await expect(page.getByRole('navigation', { name: 'Main' })).toHaveCount(0);
    await expectReflow(page, 'account, unverified');
    await expectNoSeriousAxeViolations(page, testInfo, 'account, unverified');
    expect(violations).toEqual([]);
  } finally {
    await restoreLifespan();
    await setEmailVerified(user, true);
  }
});

// ==================== STATES AFTER TYPING OR AN ACTION ====================

test('givenOrganizationAndAccountStatesAfterAnAction_whenScannedWithAxe_thenNoSeriousOrCriticalViolations', async ({ page }, testInfo) => {
  test.slow();
  // Given: an owner of one organization
  const violations = await recordCspViolations(page);
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await signIn(page, userFor(testInfo, 'a11yStatesOwner'));
  const name = uniqueName('States');
  const organizationId = await createOrganization(page, name);
  const settings = `/organizations/${organizationId}/settings`;

  // When / Then: the settings' rename refused (an empty name), with its error summary
  await page.goto(settings);
  await page.getByLabel('Organization name', { exact: true }).fill('');
  await page.getByRole('button', { name: 'Save name' }).click();
  await expect(page.locator('main [tabindex="-1"]', { hasText: 'There is a problem' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'settings with an error summary');
  // the deactivation refused (the name without its last character)
  await page.goto(settings);
  const confirmation = page.getByRole('textbox', { name: /^Type the organization name/ });
  await confirmation.fill(name.slice(0, -1));
  await page.getByRole('button', { name: 'Deactivate organization' }).click();
  await expect(page.locator('main [tabindex="-1"]', { hasText: 'There is a problem' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'organization settings, wrong name typed');
  // the invitation's sent banner (the link is emailed, docs/EMAIL_PLAN.md E3)
  await invite(page, organizationId, `states-${uniqueName('').trim()}@example.test`, 'Viewer');
  await expectNoSeriousAxeViolations(page, testInfo, 'invitations with the sent banner');
  // the project form refused (no name, no environment)
  await page.goto(`/organizations/${organizationId}/projects/new`);
  await page.getByRole('button', { name: 'Create project' }).click();
  await expect(page.locator('main [tabindex="-1"]', { hasText: 'There is a problem' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'new project with an error summary');
  // the account deletion refused: mistyped, then the sole owner's organizations listed (409)
  await page.goto('/account');
  await page.getByLabel('Type delete my account to confirm').fill('delete account');
  await page.getByRole('button', { name: 'Delete my account' }).click();
  await expect(page.locator('main [tabindex="-1"]', { hasText: 'There is a problem' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'account, mistyped phrase');
  await page.goto('/account');
  await page.getByLabel('Type delete my account to confirm').fill('delete my account');
  await page.getByRole('button', { name: 'Delete my account' }).click();
  await expect(page.locator('main [tabindex="-1"]', { hasText: 'You are the only owner of these organizations' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'account, sole owner refused');
  // a second organization, deactivated
  const second = uniqueName('States deactivated');
  const secondId = await createOrganization(page, second);
  await page.goto(`/organizations/${secondId}/settings`);
  await page.getByRole('textbox', { name: /^Type the organization name/ }).fill(second);
  await page.getByRole('button', { name: 'Deactivate organization' }).click();
  await expect(page.getByRole('status').filter({ hasText: `${second} is deactivated.` })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'organization deactivated');
  expect(violations).toEqual([]);
});

test('givenProjectAndOperationsStatesAfterAnAction_whenScannedWithAxe_thenNoSeriousOrCriticalViolations', async ({ page }, testInfo) => {
  test.setTimeout(300_000);
  // Given: an owner's project with an API key for the machine API
  const violations = await recordCspViolations(page);
  await page.emulateMedia({ reducedMotion: 'reduce' });
  const setup = await projectWithKey(page, userFor(testInfo, 'a11yOperationsOwner'), 'Operation states');
  const base = `/projects/${setup.projectId}`;

  // When / Then: the API key form open, then a created key's one-time secret
  await page.goto(`${base}/api-keys`);
  await page.locator('button[aria-controls="create-api-key"]').click();
  await expect(page.getByLabel('Key name')).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'API keys with the form open');
  await page.goto(`${base}/api-keys`);
  await createApiKey(page, 'states service');
  await expectNoSeriousAxeViolations(page, testInfo, 'API keys with the one-time secret');
  // the endpoint form with a typed URL, then the created endpoint's signing secret
  await page.goto(`${base}/endpoints`);
  await page.getByRole('button', { name: 'New endpoint' }).click();
  await page.getByLabel('Endpoint URL').fill(`${receiver()}/hook/ok`);
  await expectNoSeriousAxeViolations(page, testInfo, 'endpoints with the form open');
  await page.goto(`${base}/endpoints?new=1`);
  await page.getByLabel('Endpoint URL').fill(`${receiver()}/hook/ok`);
  await page.getByRole('region', { name: 'New endpoint' }).getByRole('button', { name: 'Create endpoint' }).click();
  await expect(oneTimeSigningSecret(page)).toBeVisible();
  recordCreatedSecret((await oneTimeSigningSecret(page).textContent()) ?? '');
  await expectNoSeriousAxeViolations(page, testInfo, 'endpoints with the one-time signing secret');
  // the rotated signing secret
  await page.goto(`${base}/endpoints`);
  await page.getByRole('table', { name: 'Endpoints' }).locator('tbody th a').first().click();
  await page.waitForURL(/\/endpoints\/[0-9a-f-]{36}$/);
  await page.getByRole('button', { name: 'Rotate signing secret' }).click();
  await page.getByRole('dialog').getByRole('button', { name: 'Rotate secret' }).click();
  await expect(oneTimeSigningSecret(page)).toBeVisible();
  recordCreatedSecret((await oneTimeSigningSecret(page).textContent()) ?? '');
  await expectNoSeriousAxeViolations(page, testInfo, 'endpoint with the rotated secret');
  // a dead-lettered delivery after its replay
  const api = await machineApi(setup.apiKey);
  const { deliveryId } = await deadLetteredDelivery(api);
  await api.dispose();
  await openDelivery(page, setup.projectId, deliveryId);
  await page.getByRole('button', { name: 'Replay delivery' }).click();
  await page.getByRole('dialog').getByRole('button', { name: 'Replay delivery' }).click();
  await expect(page.getByRole('status').filter({ hasText: 'Replay started: cycle 1.' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'delivery after a replay');
  expect(violations).toEqual([]);
});

// ==================== MOTION, ZOOM AND FORCED COLOURS ====================

test('givenReducedMotionAndForcedColours_whenShellRendered_thenNoTransitionAndFocusRingKept', async ({ page }, testInfo) => {
  // Given: a signed-in owner's organization
  await signIn(page, userFor(testInfo, 'a11yMotionOwner'));
  const organizationId = await createOrganization(page, uniqueName('Motion'));
  await page.goto(`/organizations/${organizationId}/settings`);
  const save = page.getByRole('button', { name: 'Save name' });
  const transition = (): Promise<string> => save.evaluate((element) => getComputedStyle(element).transitionDuration);

  // When / Then: with motion allowed, the colour transition of 120 ms; with reduced motion, none
  await page.emulateMedia({ reducedMotion: 'no-preference' });
  expect((await transition()).split(',').map((value) => value.trim())).toEqual(['0.12s', '0.12s']);
  await page.emulateMedia({ reducedMotion: 'reduce' });
  expect((await transition()).split(',').map((value) => value.trim())).toEqual(['0s', '0s']);
  expect(await page.evaluate(() => getComputedStyle(document.documentElement).scrollBehavior)).toBe('auto');

  // and in forced-colours mode (where the browser emulates it) the focus ring stays an outline
  await page.emulateMedia({ forcedColors: 'active' });
  const forced = await page.evaluate(() => matchMedia('(forced-colors: active)').matches);
  testInfo.annotations.push({ type: 'forced-colors', description: forced ? 'emulated and checked' : 'not emulated by this browser' });
  if (forced) {
    await page.getByLabel('Organization name', { exact: true }).focus();
    await page.keyboard.press('Tab');
    await expect(save).toBeFocused();
    const ring = await save.evaluate((element) => {
      const style = getComputedStyle(element);
      return style.outlineStyle !== 'none' && Number.parseFloat(style.outlineWidth) >= 2;
    });
    expect(ring, 'the focus ring in forced-colours mode').toBe(true);
    // the current sidebar item keeps a bar of its own, the others show none (F.9 review A4)
    const bars = await page
      .getByRole('navigation', { name: 'Main' })
      .locator('a')
      .evaluateAll((links) =>
        links
          .filter((link) => getComputedStyle(link).borderLeftStyle !== 'none')
          .map((link) => ({ current: link.getAttribute('aria-current') === 'page', colour: getComputedStyle(link).borderLeftColor })),
      );
    const current = bars.filter((bar) => bar.current).map((bar) => bar.colour);
    const background = await page.evaluate(() => getComputedStyle(document.body).backgroundColor);
    expect(current, 'one current sidebar item').toHaveLength(1);
    expect(bars.filter((bar) => !bar.current && bar.colour === current[0]), 'other items with the current bar').toEqual([]);
    expect(bars.filter((bar) => !bar.current && bar.colour !== background), 'other items with a visible bar').toEqual([]);
    // and a dialog (the navigation drawer) keeps a visible edge
    await page.setViewportSize({ width: 375, height: 800 });
    const opener = page.getByRole('button', { name: 'Open navigation' });
    await opener.click();
    const drawer = page.getByRole('dialog', { name: 'Navigation' });
    await expect(drawer).toBeVisible();
    const edge = await drawer.evaluate((element) => {
      const style = getComputedStyle(element);
      return { style: style.borderRightStyle, width: Number.parseFloat(style.borderRightWidth), colour: style.borderRightColor };
    });
    expect(edge.style, 'the drawer\'s edge').toBe('solid');
    expect(edge.width).toBeGreaterThanOrEqual(1);
    expect(edge.colour, 'the drawer\'s edge against the page').not.toBe(background);
    await page.keyboard.press('Escape');
    await expect(drawer).toBeHidden();
    await page.setViewportSize({ width: 1280, height: 720 });
  }
  await page.emulateMedia({ forcedColors: 'none', reducedMotion: 'no-preference' });
  await expect(page).toHaveURL(`${DASHBOARD}/organizations/${organizationId}/settings`);
});

// ==================== MENUS, DIALOGS, TOOLTIPS AND PROBLEMS ====================

test('givenMenusDialogsTooltipAndProblemViews_whenScannedWithAxe_thenNoSeriousOrCriticalViolations', async ({ page, browser }, testInfo) => {
  test.setTimeout(300_000);
  // Given: an owner's project with a dead-lettered delivery and its event, and a developer member
  const owner = userFor(testInfo, 'a11yOverlayOwner');
  const member = userFor(testInfo, 'a11yOverlayMember');
  const violations = await recordCspViolations(page);
  await page.emulateMedia({ reducedMotion: 'reduce' });
  const setup = await projectWithKey(page, owner, 'Overlays');
  const api = await machineApi(setup.apiKey);
  const { eventId } = await deadLetteredDelivery(api);
  await api.dispose();
  const organization = `/organizations/${setup.organizationId}`;
  const project = `/projects/${setup.projectId}`;
  const acceptUrl = await invite(page, setup.organizationId, member.email, 'Developer');
  const memberContext = await newPersonContext(browser);
  const memberPage = await memberContext.newPage();
  const memberViolations = await recordCspViolations(memberPage);
  await memberPage.emulateMedia({ reducedMotion: 'reduce' });
  await openAcceptLinkAndSignIn(memberPage, acceptUrl, member);
  await memberPage.getByRole('button', { name: 'Accept invitation' }).click();
  await memberPage.waitForURL(ORGANIZATION_URL);

  // When / Then: the organization switcher open, then the account menu open
  await page.goto(organization);
  const switcher = page.locator('details:visible').filter({ has: page.locator('summary', { hasText: 'switch organization' }) });
  await switcher.locator('summary').click();
  await expect(switcher).toHaveAttribute('open');
  await expectNoSeriousAxeViolations(page, testInfo, 'organization switcher open');
  await switcher.locator('summary').click();
  await accountMenu(page).locator('summary').click();
  await expect(accountMenu(page)).toHaveAttribute('open');
  await expectNoSeriousAxeViolations(page, testInfo, 'account menu open');

  // a time's tooltip shown by hover at 320 px: inside the viewport (F.9 review A7), then scanned
  await page.setViewportSize({ width: 320, height: 640 });
  await page.goto(`${project}/api-keys`);
  const time = page.locator('main table time').first();
  // The tooltip opens from React's mouseenter handler (CSS :hover alone leaves it hidden until React
  // places it), so the hover waits until the table has hydrated (its time turned relative, as in
  // organizations.spec.ts): a hover before that is lost (pull request #92's Verify run 48881483125)
  await expect(time).toHaveText(/^(just now|.+ ago)$/);
  await time.hover();
  const tooltip = time.locator('xpath=following-sibling::span[@role="tooltip"]');
  await expect(tooltip).toBeVisible();
  const box = await tooltip.boundingBox();
  expect(box !== null && box.x >= 0 && box.x + box.width <= 320 && box.y >= 0, `the tooltip inside the 320 px viewport (${JSON.stringify(box)})`).toBe(true);
  await expectNoSeriousAxeViolations(page, testInfo, 'API keys with a time tooltip at 320 px');
  await page.mouse.move(0, 0);
  await page.setViewportSize({ width: 1280, height: 720 });

  // the in-page problems of a broken page link, below each page's own h1
  for (const [label, path] of [
    ['API keys, broken page link', `${project}/api-keys?cursor=%25%25%25`],
    ['endpoints, broken page link', `${project}/endpoints?page=-1&size=20`],
    ['deliveries, broken page link', `${project}/deliveries?limit=500`],
    ['event, broken page link', `${project}/events/${eventId}?limit=500`],
  ] as const) {
    await page.goto(path);
    await expect(page.getByRole('heading', { level: 2, name: 'This page link is no longer valid' })).toBeVisible();
    await expectNoSeriousAxeViolations(page, testInfo, label);
  }

  // the owner's role-change dialog for the member, and the member's leave dialog
  await page.goto(`${organization}/members`);
  await page.getByLabel(`Role of ${member.name}`).selectOption('viewer');
  await page.getByRole('button', { name: `Save (Role of ${member.name})` }).click();
  const roleChange = page.getByRole('dialog', { name: `Change ${member.name}'s role to Viewer?` });
  await expect(roleChange.getByRole('button', { name: 'Cancel' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'members, role-change dialog');
  await memberPage.goto(`${organization}/members`);
  await memberPage.getByRole('button', { name: 'Leave' }).click();
  const leave = memberPage.getByRole('dialog', { name: /^Leave .+\?$/ });
  await expect(leave.getByRole('button', { name: 'Cancel' })).toBeFocused();
  await expectNoSeriousAxeViolations(memberPage, testInfo, 'members, leave dialog');
  expect(memberViolations).toEqual([]);
  await memberContext.close();
  expect(violations).toEqual([]);
});

// ==================== TRUNCATED VALUES ====================

test('givenLongAndShortDestinationsInTheDeliveriesList_whenMeasuredFocusedAndEscaped_thenOnlyTheCutValueIsATabStopAndItsTooltipStaysInView', async ({ page }, testInfo) => {
  test.slow();
  // Given: a project's deliveries list (newest first) with a short destination URL and, in its first
  // row, a 150-character one; the real TruncatedText measures both in this browser (F.9 PR review 2
  // and 5)
  const owner = userFor(testInfo, 'a11yTruncationOwner');
  const violations = await recordCspViolations(page);
  await page.emulateMedia({ reducedMotion: 'reduce' });
  const setup = await projectWithKey(page, owner, 'Truncation');
  const api = await machineApi(setup.apiKey);
  const shortUrl = `${receiver()}/hook/ok`;
  const prefix = `${receiver()}/hook/ok?pad=`;
  const longUrl = `${prefix}${'x'.repeat(150 - prefix.length)}`;
  await endpointViaApi(api, shortUrl, ['order.created']);
  await endpointViaApi(api, longUrl, ['order.shipped']);
  await deliveriesOf(api, await eventViaApi(api, 'order.created', '{"orderId":"short"}'), 'DELIVERED');
  await deliveriesOf(api, await eventViaApi(api, 'order.shipped', '{"orderId":"long"}'), 'DELIVERED');
  await api.dispose();
  await page.goto(`/projects/${setup.projectId}/deliveries`);
  const rows = page.locator('main tbody tr');
  const valueOf = (url: string) => rows.getByText(url, { exact: true }).and(page.locator(':not([role="tooltip"])'));
  const long = valueOf(longUrl);
  const short = valueOf(shortUrl);
  await expect(rows.first()).toContainText(longUrl);

  // When / Then: measured at the desktop width: the cut value is a Tab stop described by its
  // tooltip, the whole one is neither
  const expectCut = async (value: Locator, cut: boolean, label: string): Promise<void> => {
    if (cut) {
      await expect(value, `${label} is a Tab stop`).toHaveAttribute('tabindex', '0');
      await expect(value, `${label} is described by its tooltip`).toHaveAccessibleDescription(value === long ? longUrl : shortUrl);
    } else {
      await expect(value, `${label} is no Tab stop`).not.toHaveAttribute('tabindex');
      await expect(value, `${label} has no description`).not.toHaveAttribute('aria-describedby');
    }
  };
  await expectCut(long, true, 'the long URL');
  await expectCut(short, false, 'the short URL');
  // at 320 px the table keeps its minimum width and scrolls in its region, so its columns, and the
  // measurement, stay as they were
  await page.setViewportSize({ width: 320, height: 640 });
  await expectCut(long, true, 'the long URL at 320 px');
  await expectCut(short, false, 'the short URL at 320 px');
  // the measurement follows the column's width (the list's --hr-truncate-width): narrowed below
  // the short URL, that value is cut; widened past the long one, it is shown whole
  const setColumn = (value: Locator, width: string | null) =>
    value.evaluate((element, chosen) => {
      const wrapper = element.parentElement;
      if (chosen === null) {
        wrapper?.style.removeProperty('--hr-truncate-width');
      } else {
        wrapper?.style.setProperty('--hr-truncate-width', chosen);
      }
    }, width);
  await setColumn(short, '8rem');
  await expectCut(short, true, 'the short URL in an 8rem column');
  await setColumn(short, null);
  await expectCut(short, false, 'the short URL in its own column again');
  await setColumn(long, '80rem');
  await expectCut(long, false, 'the long URL in an 80rem column');
  await setColumn(long, null);
  await expectCut(long, true, 'the long URL in its own column again');

  // When: Tab reaches the cut value of the first row, at 320 px
  await tabTo(page, long);

  // Then: its tooltip shows, whole, inside the viewport, and Escape hides it while focus stays
  const tooltip = long.locator('xpath=following-sibling::span[@role="tooltip"]');
  await expect(tooltip).toBeVisible();
  await expect(tooltip).toHaveText(longUrl);
  const box = await tooltip.boundingBox();
  expect(box !== null && box.x >= 0 && box.x + box.width <= 320 && box.y >= 0 && box.y + box.height <= 640, `the tooltip inside the 320 px viewport (${JSON.stringify(box)})`).toBe(true);
  await page.keyboard.press('Escape');
  await expect(tooltip).toBeHidden();
  await expect(long).toBeFocused();
  await page.setViewportSize({ width: 1280, height: 720 });
  expect(violations).toEqual([]);
});

test('givenTruncatedTextStylesheet_whenWrapperMarkedDismissed_thenCascadeHidesTheFocusShownTooltip', async ({ page }) => {
  // Given: only TruncatedText's stylesheet (the module's source; its custom properties do not decide
  // display) and the component's markup with a placed tooltip, in this browser engine. A check of
  // the CSS cascade alone: the component's own Escape handling is proven on a real list above (F.9
  // tests review T6; PR review 15)
  const css = readFileSync(new URL('../src/components/TruncatedText/TruncatedText.module.css', import.meta.url), 'utf8');
  await page.setContent(`<style>${css}</style><button>Before</button><span class="wrapper" id="wrapper"><span class="value" tabindex="0" id="value">https://receiver.example/a/very/long/path</span><span role="tooltip" class="tooltip" id="tip" data-placed="">https://receiver.example/a/very/long/path</span></span>`);
  await page.keyboard.press('Tab');
  await page.keyboard.press('Tab');
  await expect(page.locator('#value')).toBeFocused();
  await expect(page.locator('#tip')).toBeVisible();

  // When: the wrapper carries the dismissed class, as the component adds it on Escape
  await page.locator('#wrapper').evaluate((wrapper) => wrapper.classList.add('dismissed'));

  // Then: the cascade hides the tooltip, focus staying
  await expect(page.locator('#tip')).toBeHidden();
  await expect(page.locator('#value')).toBeFocused();
});
