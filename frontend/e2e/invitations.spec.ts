import { randomBytes } from 'node:crypto';

import { expect, test } from '@playwright/test';
import type { Request } from '@playwright/test';

import { expectNoElementHolds, expectSecretAbsent, expectShape } from './leak-safe.ts';
import {
  acceptInvitation,
  createOrganization,
  DASHBOARD,
  expectNoSeriousAxeViolations,
  invite,
  newPersonContext,
  openAcceptLinkAndSignIn,
  reachSignIn,
  recordCspViolations,
  signIn,
  uniqueName,
  userFor,
} from './support.ts';

/**
 * Invitations end to end (docs/FRONTEND_PLAN.md F.4 J, H.2 and H.3): the link shown once, the
 * invitee joining after sign-in in a second browser context with a second Keycloak user, the email
 * mismatch, and the accept page's handling of the token: read from the fragment, removed from the
 * address bar at once, posted to the stash and never part of any request URL. axe scans the signed-in
 * "Join this organization?" state, the email-mismatch outcome and the used link's state.
 */

/** A token of the right shape that no invitation has (the stash accepts it; acceptance would not). */
function syntheticToken(): string {
  return `hri_${randomBytes(32).toString('base64url')}`;
}

// ==================== INVITE AND ACCEPT ====================

test('givenOwner_whenInvitingDeveloper_thenLinkShownOnceAndInviteeJoinsAfterSignIn', async ({ page, browser }, testInfo) => {
  // Given: an owner's organization
  const owner = userFor(testInfo, 'inviter');
  const invitee = userFor(testInfo, 'invitee');
  await signIn(page, owner);
  const name = uniqueName('Invitation journey');
  const organizationId = await createOrganization(page, name);

  // When: the owner invites a developer; the invitee opens the link in another browser, signs in, accepts
  const acceptUrl = await invite(page, organizationId, invitee.email, 'Developer');
  const token = new URL(acceptUrl).hash.slice('#token='.length);
  await expect(page.getByText(acceptUrl, { exact: true })).toHaveCount(1);
  // the warning takes focus (the submit button was disabled while pending)
  await expect(page.getByText('Copy this link now; it cannot be shown again.')).toBeFocused();
  // only a short line is announced; the link is in no live region, so no screen reader reads it out
  await expect(page.getByRole('status').filter({ hasText: 'Invitation created. Copy the link below.' })).toHaveCount(1);
  await expectNoElementHolds(page.getByRole('status'), token, 'a status region');
  await expectNoElementHolds(page.getByRole('alert'), token, 'an alert region');
  const inviteeContext = await newPersonContext(browser);
  const requests: Request[] = [];
  inviteeContext.on('request', (request) => requests.push(request));
  const inviteePage = await inviteeContext.newPage();
  const violations = await recordCspViolations(inviteePage);
  await acceptInvitation(inviteePage, acceptUrl, invitee);

  // Then: the invitee is a developer of the organization
  expect(new URL(inviteePage.url()).pathname).toBe(`/organizations/${organizationId}`);
  await expect(inviteePage.getByRole('status')).toContainText(`You joined ${name} as Developer.`);
  await expect(inviteePage.getByText('Your role: Developer')).toBeVisible();
  // the token was in no request URL, only in the stash requests' JSON bodies (one per opening of the
  // link; the helper opens it again when the sign-in limit refused it), never in browser storage
  expectShape(token, /hri_[A-Za-z0-9_-]{43}/, 'the invitation token');
  expect(requests.filter((request) => request.url().includes(token)).length, 'requests whose URL holds the token').toBe(0);
  const stashed = requests.filter((request) => request.url() === `${DASHBOARD}/invitations/stash`);
  expect(stashed.length).toBeGreaterThan(0);
  expect(
    stashed.every((request) => request.method() === 'POST' && JSON.stringify(request.postDataJSON()) === JSON.stringify({ token })),
    'every stash request is a POST of exactly the token',
  ).toBe(true);
  const storage = await inviteePage.evaluate(() => JSON.stringify([Object.entries(localStorage), Object.entries(sessionStorage), document.cookie]));
  expectSecretAbsent(storage, token, 'the browser storage');
  expect(violations).toEqual([]);
  // and the inviter's pages no longer show the link: the members list has the invitee, the open invitations do not
  await page.goto(`/organizations/${organizationId}/invitations`);
  await expect(page.getByText(acceptUrl)).toHaveCount(0);
  await expect(page.getByRole('row', { name: new RegExp(invitee.email) })).toHaveCount(0);
  await page.goto(`/organizations/${organizationId}/members`);
  await expect(page.getByLabel(`Role of ${invitee.name}`)).toHaveValue('developer');
  await inviteeContext.close();
});

test('givenInviteeWithOtherEmail_whenAccepting_thenEmailMismatchMessage', async ({ page, browser }, testInfo) => {
  // Given: an invitation to an address that is not the signed-in user's
  const owner = userFor(testInfo, 'inviter');
  const stranger = userFor(testInfo, 'stranger');
  await signIn(page, owner);
  const organizationId = await createOrganization(page, uniqueName('Mismatch journey'));
  const acceptUrl = await invite(page, organizationId, `someone-else-${randomBytes(4).toString('hex')}@example.test`, 'Viewer');
  const strangerContext = await newPersonContext(browser);
  const strangerPage = await strangerContext.newPage();

  // When
  await openAcceptLinkAndSignIn(strangerPage, acceptUrl, stranger);
  await expectNoSeriousAxeViolations(strangerPage, testInfo, 'invitation accept, join');
  await strangerPage.getByRole('button', { name: 'Accept invitation' }).click();

  // Then: the specific message as an alert, focus on its title (the Accept button is gone), and no membership
  const title = strangerPage.getByRole('heading', { level: 1, name: 'This invitation is for a different email address' });
  await expect(title).toBeVisible();
  await expect(title).toBeFocused();
  await expect(strangerPage.getByRole('alert').filter({ hasText: `You are signed in as ${stranger.email}.` })).toBeVisible();
  await expectNoSeriousAxeViolations(strangerPage, testInfo, 'invitation accept, email mismatch');
  await strangerPage.goto(`/organizations/${organizationId}`);
  await expect(strangerPage.getByRole('heading', { level: 1, name: 'Page not found' })).toBeVisible();
  // and the stashed token was used once: the page has nothing left to accept
  await strangerPage.goto('/invitations/accept');
  await expect(strangerPage.getByRole('heading', { level: 1, name: 'This invitation link has expired in this browser; open it again' })).toBeVisible();
  await expectNoSeriousAxeViolations(strangerPage, testInfo, 'invitation accept, expired in this browser');
  await strangerContext.close();
});

// ==================== THE TOKEN IN THE BROWSER ====================

test('givenAcceptLink_whenOpened_thenFragmentRemovedFromAddressBar', async ({ page }) => {
  // Given: a signed-out browser and a link with a well-formed token; the stash request is held, so the
  // address bar can be read before the page goes on to sign-in
  const token = syntheticToken();
  const urls: string[] = [];
  page.on('request', (request) => urls.push(request.url()));
  let release: () => void = () => undefined;
  const held = new Promise<void>((resolve) => {
    release = resolve;
  });
  let stashed = false;
  await page.route(`${DASHBOARD}/invitations/stash`, async (route) => {
    stashed = true;
    await held;
    await route.continue();
  });

  // When
  await page.goto(`/invitations/accept#token=${token}`);
  await expect.poll(() => stashed).toBe(true);

  // Then: the fragment is gone from the address bar (history.replaceState replaced the entry)
  expect(page.url()).toBe(`${DASHBOARD}/invitations/accept`);
  expect(await page.evaluate(() => window.location.href)).toBe(`${DASHBOARD}/invitations/accept`);
  release();
  // A refused sign-in start is retried by itself (the token is stashed by then); a refused stash by
  // opening the link again, so each retry takes one token of the sign-in limit
  await reachSignIn(
    page,
    () => Promise.resolve(),
    async () => {
      if (new URL(page.url()).pathname === '/auth/login') {
        await page.reload();
        return;
      }
      await page.goto('about:blank');
      await page.goto(`/invitations/accept#token=${token}`);
    },
  );
  expect(urls.filter((url) => url.includes(token)).length, 'requests whose URL holds the token').toBe(0);
  // the cookies' attributes only: a failure must not print their values
  expect((await page.context().cookies(DASHBOARD)).map(({ name, httpOnly, secure, sameSite }) => ({ name, httpOnly, secure, sameSite }))).toContainEqual({
    name: '__Host-hr_invite',
    httpOnly: true,
    secure: true,
    sameSite: 'Lax',
  });
});

test('givenInvitationAcceptPage_whenLoaded_thenItsScriptRunsUnderCsp', async ({ page }) => {
  // Given: the public accept page with a fragment its script must read (a malformed token, so the
  // page stays on its own message instead of going to sign-in)
  const violations = await recordCspViolations(page);

  // When
  const response = await page.goto('/invitations/accept#token=hri_too-short');

  // Then: the nonce reached the public page (every script carries it) and the script ran under the
  // policy: it removed the fragment and showed the message, without a violation
  const policy = response?.headers()['content-security-policy'] ?? '';
  const nonce = /'nonce-([A-Za-z0-9+/=]+)'/.exec(policy)?.[1];
  expect(nonce).toBeDefined();
  expect(policy).not.toContain('unsafe-inline');
  await expect(page.getByRole('heading', { level: 1, name: 'This invitation link is incomplete' })).toBeVisible();
  expect(page.url()).toBe(`${DASHBOARD}/invitations/accept`);
  const nonces = await page.evaluate(() => Array.from(document.scripts, (script) => script.nonce));
  expect(nonces.length).toBeGreaterThan(0);
  expect(nonces.every((value) => value === nonce)).toBe(true);
  expect(violations).toEqual([]);
});
