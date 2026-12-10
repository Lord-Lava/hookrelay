import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';

import { expectShape } from './leak-safe.ts';
import { networkLog, secretCarriers } from './network-log.ts';
import { clearsSignedInCookies, heldSignedInCookies } from './offboarding.ts';
import { redactedUrl } from './secret-forms.ts';
import {
  acceptInvitation,
  accountMenu,
  AUTHORIZATION_ENDPOINT,
  createOrganization,
  DASHBOARD,
  expectNoPageScroll,
  expectNoSeriousAxeViolations,
  invite,
  JWT_PATTERN,
  keycloakSessionCount,
  keycloakUserId,
  newPersonContext,
  reachSignIn,
  recordCspViolations,
  setDashboardAccessTokenLifespan,
  setEmailVerified,
  SIGN_IN_HOST,
  signIn,
  submitSignIn,
  uniqueName,
  userFor,
  waitForIdleRead,
} from './support.ts';
import type { TestUser } from './support.ts';

/**
 * The account page of step F.7 (docs/FRONTEND_PLAN.md F.7 J and M) against the real stack: a
 * member deletes the account (204: signed out, and the credentials no longer sign in), a deletion
 * whose Keycloak call fails once (202: the stack's fault proxy, scripts/verify-dashboard-e2e.py)
 * or whose Keycloak lookup is delayed before a delayed DELETE 503 exceeds the BFF's default
 * timeout ends Keycloak's session too, a sole owner is told which organizations need another owner,
 * a mistyped or crafted confirmation changes nothing, and an unverified user reaches the page from
 * /verify-email. Every destructive test deletes only a user created for it.
 */

const PHRASE_LABEL = 'Type delete my account to confirm';
const END_SESSION = `${SIGN_IN_HOST}/realms/hookrelay/protocol/openid-connect/logout`;

// ==================== DELETION ====================

test('givenMemberOnlyUser_whenDeletingAccount_thenSignedOutAndCannotSignInAgain', async ({ page, browser }, testInfo) => {
  // Given: a developer of another owner's organization, signed in
  const owner = userFor(testInfo, 'deletionOwner');
  const deleter = userFor(testInfo, 'deleter');
  await signIn(page, owner);
  const organizationId = await createOrganization(page, uniqueName('Deletion journey'));
  const acceptUrl = await invite(page, organizationId, deleter.email, 'Developer');
  const context = await newPersonContext(browser);
  const deleterPage = await context.newPage();
  const violations = await recordCspViolations(deleterPage);
  await acceptInvitation(deleterPage, acceptUrl, deleter);

  // When: the account menu's Account page, the typed confirmation and Delete my account
  await accountMenu(deleterPage).locator('summary').click();
  await accountMenu(deleterPage).getByRole('link', { name: 'Account' }).click();
  await deleterPage.waitForURL(`${DASHBOARD}/account`);
  await expect(deleterPage.getByRole('heading', { level: 1, name: 'Account' })).toBeVisible();
  await expect(deleterPage.getByRole('main')).toContainText(`${deleter.email} (verified)`);
  // A fresh document for the scan: the invitation's Server Action re-rendered the one the link opened in.
  await deleterPage.reload();
  await expectNoSeriousAxeViolations(deleterPage, testInfo, 'account');
  // And a new document for the typing: Playwright 1.65.2's Firefox crashed its content process when
  // typing followed a scan in the same document.
  await deleterPage.reload();
  // the phrase is typed exactly: no automatic capitals or corrections on a phone keyboard (review U2)
  await expect(deleterPage.getByLabel(PHRASE_LABEL)).toHaveAttribute('autocapitalize', 'none');
  await expect(deleterPage.getByLabel(PHRASE_LABEL)).toHaveAttribute('autocorrect', 'off');
  await waitForIdleRead(deleterPage);
  await deleterPage.getByLabel(PHRASE_LABEL).fill('delete my account');
  const [deletion] = await Promise.all([
    deleterPage.waitForResponse((response) => response.request().method() === 'POST' && response.request().headers()['next-action'] !== undefined),
    deleterPage.getByRole('button', { name: 'Delete my account' }).click(),
  ]);

  // Then: /signed-out without the session cookie; the Keycloak user is gone, so its credentials fail
  await deleterPage.waitForURL(`${DASHBOARD}/signed-out`);
  await expect(deleterPage.getByRole('heading', { level: 1, name: 'You are signed out' })).toBeVisible();
  // the action's answer cleared the session, login and invitation cookies, and the browser holds none (review T7)
  expect(clearsSignedInCookies(await deletion.headersArray()), 'the action cleared the three signed-in cookies').toBe(true);
  expect(await heldSignedInCookies(context)).toEqual([]);
  expect(await keycloakUserId(deleter)).toBeNull();
  await submitSignIn(deleterPage, deleter);
  await expect(deleterPage.getByText(/Invalid username or password/)).toBeVisible();
  expect(deleterPage.url().startsWith(`${SIGN_IN_HOST}/`)).toBe(true);
  // and the organization no longer lists the member; its audit log names the actor "Deleted user" (review T4)
  await page.goto(`/organizations/${organizationId}/members`);
  await expect(page.getByRole('table', { name: 'Members' }).locator('tbody tr')).toHaveCount(1);
  await page.goto(`/organizations/${organizationId}/audit`);
  const accepted = page.getByRole('table', { name: 'Changes, newest first' }).locator('tbody tr').filter({ hasText: 'Accepted an invitation' });
  await expect(accepted).toContainText('Deleted user');
  await expect(accepted).not.toContainText(deleter.email);
  expect(violations).toEqual([]);
  await context.close();
});

async function expectPendingDeletionEndsKeycloakSession(
  page: Page,
  user: TestUser,
  options?: { readonly minimumActionDelayMs?: number },
): Promise<void> {
  const violations = await recordCspViolations(page);
  await signIn(page, user);
  const id = await keycloakUserId(user);
  expect(id).not.toBeNull();
  expect(await keycloakSessionCount(id ?? '')).toBeGreaterThan(0);
  // The landing page's idle-deadline read (F.9) answers before the log starts.
  await waitForIdleRead(page);
  const log = networkLog(page.context());
  // The action's answer is fetched here and handed to the browser unchanged, so its body is read
  // before the browser navigates away to Keycloak (Chromium discards a body it had not handed out
  // by then, which the network log would report as unreadable).
  let actionBody: string | null = null;
  let actionCleared = false;
  await page.route(`${DASHBOARD}/account`, async (route) => {
    const sent = route.request();
    if (sent.method() !== 'POST' || sent.headers()['next-action'] === undefined) {
      await route.continue();
      return;
    }
    const answer = await route.fetch({ headers: { ...sent.headers(), origin: DASHBOARD }, maxRedirects: 0 });
    actionBody = (await answer.body()).toString('latin1');
    actionCleared = clearsSignedInCookies(answer.headersArray());
    await route.fulfill({ response: answer });
  });
  await page.goto('/account');
  await waitForIdleRead(page);
  await page.getByLabel(PHRASE_LABEL).fill('delete my account');

  // When
  const started = Date.now();
  const [endSession, action] = await Promise.all([
    page.waitForRequest((request) => request.url().startsWith(`${END_SESSION}?`)),
    page.waitForResponse((response) => response.request().method() === 'POST' && response.request().headers()['next-action'] !== undefined),
    page.getByRole('button', { name: 'Delete my account' }).click(),
  ]);
  const elapsedMs = Date.now() - started;
  await page.waitForURL(`${DASHBOARD}/signed-out`);

  // Then: RP-initiated logout with the ID token as hint, the client and the registered redirect
  if (options?.minimumActionDelayMs !== undefined) {
    expect(elapsedMs).toBeGreaterThanOrEqual(options.minimumActionDelayMs);
  }
  const target = new URL(endSession.url());
  const idToken = target.searchParams.get('id_token_hint') ?? '';
  expectShape(idToken, JWT_PATTERN, 'the end-session request\'s id_token_hint');
  expect(target.searchParams.get('client_id')).toBe('hookrelay-dashboard');
  expect(target.searchParams.get('post_logout_redirect_uri')).toBe(`${DASHBOARD}/signed-out`);
  expect(target.searchParams.get('state')).toBeNull();
  await expect(page.getByRole('heading', { level: 1, name: 'You are signed out' })).toBeVisible();
  await expect(page.getByText(/may still be completing/)).toHaveCount(0);
  // A fetch action answers 200 and names the target in x-action-redirect; the browser then navigates there
  expect(action.status()).toBe(200);
  // the action's answer cleared the session, login and invitation cookies, and the browser holds none (review T7)
  expect(actionCleared, 'the action cleared the three signed-in cookies').toBe(true);
  expect(await heldSignedInCookies(page.context())).toEqual([]);
  // Keycloak still has the user (its deletion is pending) but no session of it any more
  expect(await keycloakUserId(user)).toBe(id);
  expect(await keycloakSessionCount(id ?? '')).toBe(0);
  // The ID token travelled only in the action's redirect and the one end-session request
  const settled = await log.settled();
  const responses = settled.responses.map((entry) => (entry.isServerAction && entry.body === null && actionBody !== null ? { ...entry, body: actionBody } : entry));
  expect(actionBody, 'the action\'s answer was read').not.toBeNull();
  const carriers = secretCarriers({ responses, requests: settled.requests }, idToken);
  expect(carriers.bodies.map((entry) => `${entry.method} ${redactedUrl(entry.url)}`)).toEqual([]);
  expect(carriers.elsewhere).toEqual([`response headers of POST ${DASHBOARD}/account`, `request ${END_SESSION}?…`]);
  // A later visit shows Keycloak's sign-in form: no silent sign-in
  await reachSignIn(page, () => page.goto('/organizations'));
  expect(page.url().startsWith(AUTHORIZATION_ENDPOINT)).toBe(true);
  await expect(page.locator('#username')).toBeVisible();
  expect(violations).toEqual([]);
}

test('givenDeletionPending_whenAccountDeleted_thenKeycloakSessionEnded', async ({ page }, testInfo) => {
  // Given: a signed-in user whose deletion the stack's Keycloak admin fault proxy makes pending
  await expectPendingDeletionEndsKeycloakSession(page, userFor(testInfo, 'deletionPending'));
});

test('givenDelayedLookupAndKeycloakDelete503_whenAccountDeleted_then202ClearsCookiesAndEndsKeycloakSession', async ({ page }, testInfo) => {
  // Given: a signed-in user whose Keycloak lookup is delayed and whose DELETE then returns 503,
  // exceeding the BFF's default 5 s backend timeout while staying within the deletion's 30 s
  await expectPendingDeletionEndsKeycloakSession(page, userFor(testInfo, 'deletionDelayed'), { minimumActionDelayMs: 5_000 });
});

// ==================== REFUSALS ====================

test('givenSoleOwner_whenDeletingAccount_thenOrganizationsNeedingOwnerListed', async ({ page }, testInfo) => {
  // Given: the only owner of two organizations, one with a long unbroken name
  const owner = userFor(testInfo, 'soleOwner');
  await signIn(page, owner);
  const first = uniqueName('Sole owner');
  const long = `Sole${'x'.repeat(100)}${uniqueName('').trim()}`;
  const firstId = await createOrganization(page, first);
  const longId = await createOrganization(page, long);
  await page.goto('/account');

  // When
  await page.getByLabel(PHRASE_LABEL).fill('delete my account');
  await page.getByRole('button', { name: 'Delete my account' }).click();

  // Then: both organizations, by name, linked to their members pages; the banner has focus
  const banner = page.locator('main [tabindex="-1"]', { hasText: 'You are the only owner of these organizations' });
  await expect(banner).toBeFocused();
  await expect(banner.getByRole('link', { name: first })).toHaveAttribute('href', `/organizations/${firstId}/members`);
  await expect(banner.getByRole('link', { name: long })).toHaveAttribute('href', `/organizations/${longId}/members`);
  await expect(page.getByLabel(PHRASE_LABEL)).toHaveValue('delete my account');
  if (testInfo.project.name === 'chromium') {
    // Chromium only: Playwright 1.65.2's Firefox crashes when a full scan follows typing in the document (F.4).
    await expectNoSeriousAxeViolations(page, testInfo, 'account, sole owner refused');
  }
  await page.setViewportSize({ width: 320, height: 640 });
  await expectNoPageScroll(page, 'account with the sole-owner list at 320 px');
  await page.setViewportSize({ width: 1280, height: 720 });
  // and the session stays: the link opens the organization's members
  await banner.getByRole('link', { name: first }).click();
  await page.waitForURL(`${DASHBOARD}/organizations/${firstId}/members`);
  await expect(page.getByRole('heading', { level: 1, name: 'Members' })).toBeVisible();
  expect(await keycloakUserId(owner)).not.toBeNull();
});

test('givenWrongOrMissingConfirmation_whenDeletingAccount_thenRefusedAndAccountKept', async ({ page }, testInfo) => {
  // Given
  const user = userFor(testInfo, 'accountKeeper');
  await signIn(page, user);
  await page.goto('/account');

  // When: a near miss in the UI
  await page.getByLabel(PHRASE_LABEL).fill('delete account');
  await page.getByRole('button', { name: 'Delete my account' }).click();

  // Then: the error summary has focus, the field says why and keeps the text
  const summary = page.locator('main [tabindex="-1"]', { hasText: 'There is a problem' });
  await expect(summary).toBeFocused();
  await expect(summary.getByRole('link', { name: 'Type the text exactly as shown.' })).toBeVisible();
  await expect(page.getByLabel(PHRASE_LABEL)).toHaveValue('delete account');
  await expect(page.getByLabel(PHRASE_LABEL)).toHaveAttribute('aria-invalid', 'true');
  if (testInfo.project.name === 'chromium') {
    // Chromium only: Playwright 1.65.2's Firefox crashes when a full scan follows typing in the document (F.4; review T3).
    await expectNoSeriousAxeViolations(page, testInfo, 'account, mistyped phrase');
  }

  // When: a crafted call, the exact phrase typed but the field removed from the form before it is sent
  await page.reload();
  await waitForIdleRead(page);
  await page.getByLabel(PHRASE_LABEL).fill('delete my account');
  await page.getByLabel(PHRASE_LABEL).evaluate((element) => element.removeAttribute('name'));
  const [response] = await Promise.all([
    page.waitForResponse((candidate) => candidate.request().method() === 'POST' && candidate.request().headers()['next-action'] !== undefined),
    page.getByRole('button', { name: 'Delete my account' }).click(),
  ]);

  // Then: the Server Action refused it before any console call; the account and session remain
  expect(response.status()).toBe(200);
  await expect(page.locator('main [tabindex="-1"]', { hasText: 'There is a problem' })).toBeFocused();
  await page.goto('/account');
  await expect(page.getByRole('heading', { level: 1, name: 'Account' })).toBeVisible();
  expect(await keycloakUserId(user)).not.toBeNull();
});

// ==================== UNVERIFIED EMAIL ====================

test('givenUnverifiedUser_whenOpeningDeleteAccountFromVerifyEmail_thenProfileAndDeletionOnly', async ({ page }, testInfo) => {
  // Given: as F.4's verify-email journey, the address becomes unverified after sign-in
  const user = userFor(testInfo, 'accountUnverified');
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

    // When: design E.2's link
    await page.getByRole('link', { name: 'Delete account' }).click();
    await page.waitForURL(`${DASHBOARD}/account`);
    await page.reload();

    // Then: the profile and the deletion, without the organization navigation (decision Q-D4)
    await expect(page.getByRole('heading', { level: 1, name: 'Account' })).toBeVisible();
    await expect(page.getByText('(not verified)')).toBeVisible();
    await expect(page.getByRole('heading', { level: 3, name: 'Danger zone' })).toBeVisible();
    await expect(page.getByRole('button', { name: 'Delete my account' })).toBeVisible();
    await expect(page.getByRole('navigation', { name: 'Main' })).toHaveCount(0);
    await expectNoSeriousAxeViolations(page, testInfo, 'account, unverified email');
    expect(violations).toEqual([]);
  } finally {
    await restoreLifespan();
  }
});

test('givenAccountPage_whenOpened_thenAccountConsoleIsTheConfiguredKeycloakLink', async ({ page }, testInfo) => {
  // Given
  const user = userFor(testInfo, 'accountKeeper');
  await signIn(page, user);

  // When
  await page.goto('/account');

  // Then: the fixed configured URL below the issuer (HOOKRELAY_KEYCLOAK_ACCOUNT_URL), never one from the request
  const link = page.getByRole('link', { name: 'Manage your password, two-factor authentication and sessions' });
  await expect(link).toHaveAttribute('href', `${SIGN_IN_HOST}/realms/hookrelay/account`);
  await page.goto('/account?returnTo=https%3A%2F%2Fevil.localhost%2F');
  await expect(link).toHaveAttribute('href', `${SIGN_IN_HOST}/realms/hookrelay/account`);
  await page.setViewportSize({ width: 320, height: 640 });
  await expectNoPageScroll(page, 'account at 320 px');
});

test('givenUnconfirmedDeletionState_whenKeycloakEndsTheSession_thenSignedOutSaysTheDeletionMayStillBeCompleting', async ({ page }, testInfo) => {
  // Given: a signed-in user, and the end-session request of a deletion whose answer did not arrive in
  // time (dal/account-actions.ts), here without an ID token hint, so Keycloak asks before it signs out
  await signIn(page, userFor(testInfo, 'accountKeeper'));
  const logout = new URL(END_SESSION);
  logout.search = new URLSearchParams({ client_id: 'hookrelay-dashboard', post_logout_redirect_uri: `${DASHBOARD}/signed-out`, state: 'deletion-unconfirmed' }).toString();

  // When
  await page.goto(logout.href);
  await page.locator('#kc-logout').click();

  // Then: Keycloak returns the state to /signed-out, which says why (CodeRabbit on #71)
  await page.waitForURL(/\/signed-out\?state=deletion-unconfirmed$/);
  await expect(page.getByRole('heading', { level: 1, name: 'You are signed out' })).toBeVisible();
  await expect(page.getByText('Your account deletion may still be completing.', { exact: false })).toBeVisible();
  // and a plain sign-out does not say it
  await page.goto('/signed-out');
  await expect(page.getByText(/may still be completing/)).toHaveCount(0);
});
