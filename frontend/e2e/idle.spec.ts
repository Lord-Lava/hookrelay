import { expect, test } from '@playwright/test';
import type { Page, Request, TestInfo } from '@playwright/test';

import { endServerSession, ENDED, IdleActions, idleDialog, live, pageNow, recordIdleDialog, ServerSession } from './idle-actions.ts';
import {
  createOrganization,
  DASHBOARD,
  endKeycloakSessions,
  expectNoSeriousAxeViolations,
  PROTECTED_HEADING,
  PROTECTED_PAGE,
  reachSignIn,
  SESSION_COOKIE,
  signIn,
  uniqueName,
  userFor,
  waitForIdleRead,
} from './support.ts';
import type { TestUser, UserLabel } from './support.ts';

/**
 * The session's time-limit warning (docs/FRONTEND_PLAN.md F.9 H and J; design D.20) in the real
 * browsers against the real stack. The browser's clock is Playwright's fake clock (`page.clock`):
 * `runFor` lets time pass on both its clocks, `pauseAt` with `setSystemTime` freezes
 * `performance.now()` while the wall clock jumps (a device sleep), `install({ time })` sets the
 * wall clock off the server's. The server's clock is the test's: the built image's cannot be
 * moved, so its two Server Actions run for real and the test rewrites the duration in their
 * answers (e2e/idle-actions.ts), or lets the real answer through. Where a test needs the server to
 * say "ended", the BFF session really ends (a sign-out of its cookie from elsewhere), as it would
 * at its idle or absolute timeout; the store's rules themselves (a read never touches, an extension
 * never moves the absolute deadline) are proven by test/idle-deadline.test.ts, the standalone
 * check and test/idle-session.test.ts.
 */

const MINUTE = 60_000;
const HOUR = 60 * MINUTE;
const WARNING_WINDOW = 2 * MINUTE;
const WATCHDOG_INTERVAL = 15_000;
const TITLE = 'Your session is about to end';
const IDLE_TEXT = 'You will be signed out in 2 minutes because you have been inactive.';
const ABSOLUTE_TEXT = 'Your session reaches its maximum length in 2 minutes. Sign in again to continue.';

interface Setup {
  readonly user: TestUser;
  readonly actions: IdleActions;
  /** Every opening and closing of the dialog ('open', 'closed'), across navigations. */
  readonly openings: string[];
  /** Every request to /auth/session-ended. */
  readonly sessionEnded: Request[];
}

/**
 * Signs in with the real clock, waits for the landing page's own hydration read to be answered,
 * leaves the dashboard (so no earlier document answers a planned read), then installs the idle
 * answers' rewriting and the fake clock, `offset` from the real time. Without the wait, the landing
 * page's read could still be in flight when the rewriting starts, and it took the place of the
 * protected page's first read in Firefox (main's Verify run 48668934286: four reads where the
 * bfcache test counts three, the first of them the sign-in page's real answer).
 */
async function signedInWithFakeClock(page: Page, testInfo: TestInfo, label: UserLabel, offset = 0): Promise<Setup> {
  const user = userFor(testInfo, label);
  await signIn(page, user);
  await waitForIdleRead(page);
  await page.goto('about:blank');
  const actions = await IdleActions.install(page);
  const openings = await recordIdleDialog(page);
  const sessionEnded: Request[] = [];
  page.on('request', (request) => {
    if (new URL(request.url()).pathname === '/auth/session-ended') {
      sessionEnded.push(request);
    }
  });
  await page.clock.install({ time: Date.now() + offset });
  return { user, actions, openings, sessionEnded };
}

/** Opens the protected page (the users of these tests have no membership) and waits for its first read. */
async function openProtectedPage(page: Page, actions: IdleActions): Promise<void> {
  const reads = actions.count('read');
  await page.goto(PROTECTED_PAGE);
  await expect(page.getByRole('heading', { level: 1, name: PROTECTED_HEADING })).toBeVisible();
  await actions.received('read', reads + 1);
}

function warning(page: Page): ReturnType<Page['getByRole']> {
  return page.getByRole('dialog', { name: TITLE });
}

function toSessionEnded(page: Page): Promise<Request> {
  return page.waitForRequest((request) => new URL(request.url()).pathname === '/auth/session-ended');
}

/** Freezes performance.now() and moves the wall clock on by `milliseconds`: a device sleep (macOS, Linux). */
async function sleepDevice(page: Page, milliseconds: number): Promise<void> {
  await page.clock.pauseAt((await pageNow(page)) + 1_000);
  await page.clock.setSystemTime((await pageNow(page)) + milliseconds);
}

function reads(actions: IdleActions): IdleActions['seen'] {
  return actions.seen.filter((action) => action.kind === 'read');
}

/**
 * Records which control receives focus from now on, in this document, as a fixed label: the
 * warning's "Stay signed in" or "Sign out", or `other`. Never an element's text, which a failed
 * assertion would print into the run's output (a focused page element can hold a secret).
 */
async function recordFocus(page: Page): Promise<() => Promise<string[]>> {
  await page.evaluate(() => {
    const focused: string[] = [];
    Object.assign(window, { hookRelayFocused: focused });
    document.addEventListener('focusin', (event) => {
      const target = event.target;
      const name = target instanceof HTMLButtonElement && target.closest('[data-idle-warning]') !== null ? (target.textContent ?? '').trim() : '';
      focused.push(name === 'Stay signed in' ? 'stay-signed-in' : name === 'Sign out' ? 'sign-out' : 'other');
    });
  });
  return () => page.evaluate(() => (window as unknown as { hookRelayFocused: string[] }).hookRelayFocused);
}

// ==================== WARNING AND EXTENSION ====================

test('givenIdleSession_whenWarningShown_thenExtendKeepsSession', async ({ page }, testInfo) => {
  // Given: the server says the session ends in 2 minutes 30 seconds, and 1 minute 50 seconds when
  // it is asked again; focus is on the skip link
  const { actions, openings } = await signedInWithFakeClock(page, testInfo, 'idleExtender');
  actions.answer('read', live(WARNING_WINDOW + 30_000));
  actions.answer('read', live(110_000));
  await openProtectedPage(page, actions);
  await page.keyboard.press('Tab');
  const skipLink = page.getByRole('link', { name: 'Skip to main content' });
  await expect(skipLink).toBeFocused();
  const focused = await recordFocus(page);

  // When: the fake clock reaches the warning (the countdown asks the server again)
  await page.clock.runFor(31_000);

  // Then: the dialog, announced by its name and description, "Stay signed in" focused, focus trapped
  const dialog = warning(page);
  await expect(dialog).toBeVisible();
  await expect(dialog).toHaveAccessibleDescription(IDLE_TEXT);
  const stay = dialog.getByRole('button', { name: 'Stay signed in' });
  await expect(stay).toBeFocused();
  // focus went straight to it: the dialog opened with "Stay signed in" as its autofocus, never
  // through "Sign out", its first control (design D.20; F.9 PR review 11)
  expect(await focused(), 'the controls focused when the warning opened, as fixed labels').toEqual(['stay-signed-in']);
  await page.keyboard.press('Shift+Tab');
  await expect(dialog.getByRole('button', { name: 'Sign out' })).toBeFocused();
  await page.keyboard.press('Tab');
  await expect(stay).toBeFocused();
  await page.evaluate(() => document.querySelector<HTMLElement>('main a')?.focus());
  await expect(stay).toBeFocused();

  // When: "Stay signed in", by keyboard; the real extendSession() runs and its answer passes as it is
  await page.keyboard.press('Enter');

  // Then: the dialog closes and focus returns to the skip link; the server touched the session
  await expect(idleDialog(page)).toBeHidden();
  await expect(skipLink).toBeFocused();
  await actions.received('extend', 1);
  const extension = actions.seen.find((action) => action.kind === 'extend');
  expect(extension?.real.session === 'live' && extension.real.remainingMs > 29 * MINUTE, 'the real extension answered the full idle timeout').toBe(true);
  // the real deadline moved: the extension's real answer is later than the first read's, which ran
  // down from sign-in (inside the 60-second throttle no page load touches the session, so only the
  // extension can have moved it; the standalone check proves the same on a session aged past it)
  const firstRead = reads(actions)[0];
  expect(
    firstRead?.real.session === 'live' && extension?.real.session === 'live' && extension.real.remainingMs > firstRead.real.remainingMs,
    'the extension moved the real deadline past the first read\'s',
  ).toBe(true);
  // and the next page load succeeds without signing in; its first read is answered before the test
  // ends, so the page's route handler never reads a response the closing context has disposed
  const readsBeforeReload = actions.count('read');
  await page.reload();
  await expect(page).toHaveURL(`${DASHBOARD}${PROTECTED_PAGE}`);
  await expect(page.getByRole('heading', { level: 1, name: PROTECTED_HEADING })).toBeVisible();
  await actions.received('read', readsBeforeReload + 1);
  expect(openings).toEqual(['open', 'closed']);
});

test('givenAbsoluteTimeoutReached_whenExtendClicked_thenSignedOut', async ({ page }, testInfo) => {
  // Given: the warning is open (the server said 1 minute 40 seconds); then the server's session ends
  // as at its absolute timeout (the BFF session signed out from elsewhere, Keycloak's SSO session
  // with it), while the page keeps its cookie
  const { user, actions } = await signedInWithFakeClock(page, testInfo, 'idleAbsolute');
  actions.answer('read', live(100_000));
  await openProtectedPage(page, actions);
  const stay = warning(page).getByRole('button', { name: 'Stay signed in' });
  await expect(stay).toBeFocused();
  await endServerSession(page);
  await endKeycloakSessions(user);

  // When: "Stay signed in"; the real extendSession() answers ended
  await reachSignIn(page, () => Promise.all([toSessionEnded(page), page.keyboard.press('Enter')]));

  // Then: signed out: the extension's real answer was ended, the session cookie is cleared, and
  // Keycloak asks for the password
  expect(actions.seen.filter((action) => action.kind === 'extend').map((action) => action.real)).toEqual([ENDED]);
  expect((await page.context().cookies(DASHBOARD)).some((cookie) => cookie.name === SESSION_COOKIE)).toBe(false);
  await expect(page.locator('#username')).toBeVisible();
});

test('givenClientNavigationWithinIdleWindow_whenWarningDue_thenNoDialog', async ({ page }, testInfo) => {
  // Given: an organization's overview; the server's session (the test's clock) has 30 minutes idle
  const user = userFor(testInfo, 'idleNavigator');
  await signIn(page, user);
  const organizationId = await createOrganization(page, uniqueName('Idle navigation'));
  // no read of an earlier document may reach the rewriting (signedInWithFakeClock)
  await waitForIdleRead(page);
  await page.goto('about:blank');
  const actions = await IdleActions.install(page);
  const openings = await recordIdleDialog(page);
  const server = new ServerSession();
  actions.answerAlways('read', () => server.deadline());
  await page.clock.install();
  const overview = `/organizations/${organizationId}`;
  await page.goto(overview);
  await actions.received('read', 1);
  const navigation = page.getByRole('navigation', { name: 'Main' });

  // When: forty minutes pass; every five minutes the user follows a sidebar link (a soft navigation:
  // a request the server counts as activity, without a new document)
  for (let minute = 1; minute <= 40; minute += 1) {
    server.advance(MINUTE);
    await page.clock.runFor(MINUTE);
    if (minute % 5 === 0) {
      const members = minute % 10 === 5;
      await navigation.getByRole('link', { name: members ? 'Members' : 'Overview' }).click();
      await page.waitForURL(`${DASHBOARD}${overview}${members ? '/members' : ''}`);
      server.request();
    }
  }

  // Then: one more read when the countdown reached two minutes before the first deadline (and no
  // other: the warning stayed mounted), its answer outside the window; the dialog never opened.
  // The server half (a render past the 60-second throttle moves the deadline the read returns) is
  // the standalone check's givenSessionOlderThanTheThrottle_whenPageRenderedAndExtended_thenEachMovesTheDeadline,
  // on the same build: this browser test keeps the server's clock itself (F.9 PR review 9)
  expect(reads(actions).map((action) => action.sent.session === 'live' && action.sent.remainingMs > WARNING_WINDOW)).toEqual([true, true]);
  expect(openings).toEqual([]);
});

test('givenIdleDeadlineBeyondAbsoluteExpiry_whenWarningDue_thenWarnAtAbsoluteDeadline', async ({ page }, testInfo) => {
  // Given: a session created 11 hours 50 minutes ago and active a minute ago: its idle deadline (29
  // minutes away) lies beyond its absolute one (10 minutes away)
  const { actions, openings } = await signedInWithFakeClock(page, testInfo, 'idleBeyondAbsolute');
  let server = new ServerSession({ createdAgoMs: 12 * HOUR - 10 * MINUTE, lastSeenAgoMs: MINUTE });
  actions.answerAlways('read', () => server.deadline());
  actions.answerAlways('extend', () => {
    server.extend();
    return server.deadline();
  });
  await openProtectedPage(page, actions);

  // When: 7 minutes 50 seconds pass: no warning yet; then 20 seconds more
  server.advance(7 * MINUTE + 50_000);
  await page.clock.runFor(7 * MINUTE + 50_000);
  expect(openings).toEqual([]);
  server.advance(20_000);
  await page.clock.runFor(20_000);

  // Then: the warning two minutes before the absolute deadline, with its copy: "Close" focused,
  // "Sign out now", and no "Stay signed in"
  const dialog = warning(page);
  await expect(dialog).toHaveAccessibleDescription(ABSOLUTE_TEXT);
  await expect(dialog.getByRole('button', { name: 'Close' })).toBeFocused();
  await expect(dialog.getByRole('button', { name: 'Sign out now' })).toBeVisible();
  await expect(dialog.getByRole('button', { name: 'Stay signed in' })).toHaveCount(0);
  // and once closed (Escape) it stays closed: a resume asks the server, which still says the absolute limit
  await page.keyboard.press('Escape');
  await expect(idleDialog(page)).toBeHidden();
  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  await actions.received('read', 3);
  await expect(idleDialog(page)).toBeHidden();

  // When: on a new page load the idle limit comes first, 1 minute 40 seconds away, the absolute
  // one 1 minute 50 seconds away, and the user stays signed in
  server = new ServerSession({ createdAgoMs: 12 * HOUR - 110_000, lastSeenAgoMs: 30 * MINUTE - 100_000 });
  await openProtectedPage(page, actions);
  await expect(dialog).toHaveAccessibleDescription(IDLE_TEXT);
  await expect(dialog.getByRole('button', { name: 'Stay signed in' })).toBeFocused();
  await page.keyboard.press('Enter');

  // Then: the extension cannot pass the absolute deadline: the dialog stays, now with the absolute
  // copy, and focus on "Close"
  await actions.received('extend', 1);
  await expect(dialog).toHaveAccessibleDescription(ABSOLUTE_TEXT);
  await expect(dialog.getByRole('button', { name: 'Close' })).toBeFocused();
});

// ==================== ESCAPE ====================

test('givenIdleWarning_whenEscapePressed_thenOneExtensionMovesTheDeadlineAndDialogStaysOpenWhilePending', async ({ page }, testInfo) => {
  // Given: the warning at the idle limit (the server said 1 minute 40 seconds), "Stay signed in"
  // focused; the extension's answer will be held, and every Server Action request is counted
  const { actions, openings } = await signedInWithFakeClock(page, testInfo, 'idleEscape');
  actions.answer('read', live(100_000));
  await openProtectedPage(page, actions);
  const dialog = warning(page);
  await expect(dialog.getByRole('button', { name: 'Stay signed in' })).toBeFocused();
  const actionRequests: Request[] = [];
  page.on('request', (request) => {
    if (request.headers()['next-action'] !== undefined) {
      actionRequests.push(request);
    }
  });
  const held = actions.hold('extend');

  // When: Escape, which means carrying on, and Escape again while the real extension runs
  await page.keyboard.press('Escape');
  await held.arrived;
  const staying = dialog.getByRole('button', { name: 'Staying signed in…' });
  await expect(staying).toBeFocused();
  await page.keyboard.press('Escape');

  // Then: the dialog stays open while the request runs, focus on its button
  await expect(dialog).toBeVisible();
  await expect(staying).toBeFocused();
  await expect(staying).toHaveAttribute('aria-disabled', 'true');

  // When: the real answer arrives
  held.release();

  // Then: the dialog closes; one request in all, the extension, whose real answer moved the
  // deadline past the first read's (inside the throttle only the extension can have moved it)
  await expect(idleDialog(page)).toBeHidden();
  await actions.received('extend', 1);
  expect(actionRequests).toHaveLength(1);
  expect(actions.count('extend')).toBe(1);
  const extension = actions.seen.find((action) => action.kind === 'extend');
  const firstRead = reads(actions)[0];
  expect(
    firstRead?.real.session === 'live' && extension?.real.session === 'live' && extension.real.remainingMs > firstRead.real.remainingMs,
    'the extension moved the real deadline past the first read\'s',
  ).toBe(true);
  expect(openings).toEqual(['open', 'closed']);
});

test('givenCouldNotCheckDialog_whenEscapePressed_thenHiddenAndAutomaticRetriesGoOn', async ({ page }, testInfo) => {
  // Given: the warning (the server said 1 minute 40 seconds); at zero the server cannot be asked,
  // and neither can it at the first automatic retry
  const { actions, openings, sessionEnded } = await signedInWithFakeClock(page, testInfo, 'idleUnconfirmedEscape');
  actions.answer('read', live(100_000));
  await openProtectedPage(page, actions);
  await expect(warning(page)).toBeVisible();
  actions.fail('read');
  actions.fail('read');
  await page.clock.runFor(100_000);
  const unconfirmed = page.getByRole('dialog', { name: 'We could not check your session' });
  await expect(unconfirmed.getByRole('button', { name: 'Try again' })).toBeFocused();

  // When: Escape
  await page.keyboard.press('Escape');

  // Then: the dialog closes
  await expect(idleDialog(page)).toBeHidden();
  await expect.poll(() => openings.at(-1), { message: 'the recorder saw the dialog close' }).toBe('closed');
  const openingsAtEscape = openings.length;

  // When: the first automatic retry is due, 30 seconds after the failed check, and fails
  await page.clock.runFor(30_000);

  // Then: it was sent, and the dialog stays closed
  await expect.poll(() => actions.failed, { message: 'the zero check and the first automatic retry failed' }).toBe(2);
  await expect(idleDialog(page)).toBeHidden();

  // When: the next retry, a minute later, reaches the server (its real answer: the session is live)
  const answered = actions.count('read');
  await page.clock.runFor(60_000);

  // Then: asked again; the dialog stays closed, no redirect
  await actions.received('read', answered + 1);
  await expect(idleDialog(page)).toBeHidden();
  expect(sessionEnded).toEqual([]);
  await expect(page).toHaveURL(`${DASHBOARD}${PROTECTED_PAGE}`);
  // closed by Escape, it never opened again (the recorder reads `open` when its callback runs, so
  // the close and reopen into "could not check" within one task reads as two openings)
  expect(openings.slice(openingsAtEscape)).toEqual([]);
});

// ==================== BROWSER CLOCK SKEW ====================

test('givenBrowserClockOneHourAhead_whenSessionActive_thenNoRedirectLoopAndWarningOnServerDuration', async ({ page }, testInfo) => {
  // Given: the browser's clock an hour ahead of the server's; the server says 30 minutes, and 1
  // minute 55 seconds when it is asked two minutes before that end
  const { actions, openings, sessionEnded } = await signedInWithFakeClock(page, testInfo, 'idleClockAhead', HOUR);
  actions.answer('read', live(30 * MINUTE));
  actions.answer('read', live(115_000));
  await openProtectedPage(page, actions);

  // When: 28 minutes pass
  await page.clock.runFor(28 * MINUTE);

  // Then: no redirect and no loop of reads (the hydration read and the one at the warning), and the
  // warning on the server's two minutes
  await expect(warning(page)).toHaveAccessibleDescription(IDLE_TEXT);
  expect(reads(actions).map((action) => action.sent)).toEqual([live(30 * MINUTE), live(115_000)]);
  expect(sessionEnded).toEqual([]);
  await expect(page).toHaveURL(`${DASHBOARD}${PROTECTED_PAGE}`);
  expect(openings).toEqual(['open']);
});

test('givenBrowserClockOneHourBehind_whenSessionExpires_thenWarningAndServerConfirmedRedirect', async ({ page }, testInfo) => {
  // Given: the browser's clock an hour behind the server's; the server says 30 minutes, then 1
  // minute 55 seconds at the warning
  const { actions, sessionEnded } = await signedInWithFakeClock(page, testInfo, 'idleClockBehind', -HOUR);
  actions.answer('read', live(30 * MINUTE));
  actions.answer('read', live(115_000));
  await openProtectedPage(page, actions);

  // When: 28 minutes pass
  await page.clock.runFor(28 * MINUTE);

  // Then: the warning on the server's duration, and no redirect yet
  await expect(warning(page)).toHaveAccessibleDescription(IDLE_TEXT);
  expect(sessionEnded).toEqual([]);

  // When: the server's session ends (the real one, signed out from elsewhere) and the countdown
  // reaches zero; the zero recheck's real answer passes unchanged
  await endServerSession(page);
  const redirected = toSessionEnded(page);
  await page.clock.runFor(WARNING_WINDOW);
  const request = await redirected;

  // Then: the redirect followed the server's own "ended", the answer of the zero recheck
  expect(reads(actions)[2]).toEqual({ kind: 'read', real: ENDED, sent: ENDED });
  expect(new URL(request.url()).searchParams.get('returnTo')).toBe(PROTECTED_PAGE);
});

// ==================== LOCAL COUNTDOWN AT ZERO ====================

test('givenLocalCountdownZeroAndPositiveServerDuration_whenRechecked_thenRearmedWithoutRedirect', async ({ page }, testInfo) => {
  // Given: the warning is open (the server said 1 minute 50 seconds)
  const { actions, openings, sessionEnded } = await signedInWithFakeClock(page, testInfo, 'idleRearm');
  actions.answer('read', live(110_000));
  await openProtectedPage(page, actions);
  await expect(warning(page)).toBeVisible();

  // When: the local countdown reaches zero, and the server says 20 minutes (activity elsewhere)
  actions.answer('read', live(20 * MINUTE));
  await page.clock.runFor(110_000);

  // Then: re-armed: the dialog closed, no redirect
  await actions.received('read', 2);
  await expect(idleDialog(page)).toBeHidden();
  expect(sessionEnded).toEqual([]);
  await expect(page).toHaveURL(`${DASHBOARD}${PROTECTED_PAGE}`);
  expect(openings).toEqual(['open', 'closed']);
});

// ==================== RESUME AFTER SLEEP ====================

test('givenFrozenPerformanceNowAcrossSimulatedSleep_whenVisibilityChangesToVisible_thenDialogHiddenUntilPostResumeDeadlineAndExpiredRedirects', async ({ page }, testInfo) => {
  // Given: the warning is open; its zero recheck is in flight (held) when the device sleeps an hour
  const { actions, openings } = await signedInWithFakeClock(page, testInfo, 'idleSleeper');
  actions.answer('read', live(110_000));
  await openProtectedPage(page, actions);
  await expect(warning(page)).toBeVisible();
  const preResume = actions.hold('read');
  await page.clock.runFor(110_000);
  await preResume.arrived;
  await sleepDevice(page, HOUR);
  const postResume = actions.hold('read');

  // When: the tab becomes visible
  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));

  // Then: the dialog is hidden at once; the pre-resume answer (1 minute left) arrives and is
  // discarded; the dialog stays hidden until the post-resume answer, whose duration it then shows
  await expect(idleDialog(page)).toBeHidden();
  preResume.release(live(60_000));
  await postResume.arrived;
  await expect(idleDialog(page)).toBeHidden();
  postResume.release(live(110_000));
  await expect(warning(page)).toHaveAccessibleDescription(IDLE_TEXT);
  expect(openings).toEqual(['open', 'closed', 'open']);

  // When: the device sleeps again, the server's session ends meanwhile, and the tab becomes visible
  await endServerSession(page);
  await page.clock.setSystemTime((await pageNow(page)) + HOUR);
  const redirected = toSessionEnded(page);
  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));

  // Then: hidden at once, and the post-resume read's real answer, ended, sends the browser to /auth/session-ended
  await redirected;
  expect(reads(actions)[3]).toEqual({ kind: 'read', real: ENDED, sent: ENDED });
  expect(openings).toEqual(['open', 'closed', 'open', 'closed']);
});

test('givenBfcacheRestore_whenPageshowPersistedFires_thenStaleDeadlineDiscardedAndFreshDeadlineChecked', async ({ page }, testInfo) => {
  // Given: the check two minutes before the end is in flight (held) when the page is put in the
  // back-forward cache
  const { actions } = await signedInWithFakeClock(page, testInfo, 'idleBfcache');
  actions.answer('read', live(10 * MINUTE));
  await openProtectedPage(page, actions);
  const stale = actions.hold('read');
  await page.clock.runFor(8 * MINUTE);
  await stale.arrived;
  const fresh = actions.hold('read');

  // When: the page is shown from the back-forward cache (pageshow with persisted)
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })));

  // Then: the stale answer (1 minute left) arrives first and is discarded; the fresh check decides
  // (1 minute 50 seconds: the dialog says 2 minutes, not the stale 1)
  stale.release(live(60_000));
  await fresh.arrived;
  await expect(idleDialog(page)).toBeHidden();
  fresh.release(live(110_000));
  await expect(warning(page)).toHaveAccessibleDescription(IDLE_TEXT);
  // and a pageshow that is not a restore asks nothing: the page's reads are, in order, its
  // hydration read, the stale check and the fresh one, and no other
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: false })));
  await page.waitForLoadState('networkidle');
  expect(reads(actions).map((read) => read.sent)).toEqual([live(10 * MINUTE), live(60_000), live(110_000)]);
});

test('givenVisibleTabSleepWithoutVisibilityOrPageshowEvents_whenWallClockJumpsPastDeadline_thenWatchdogDetectsWakeHidesDialogAndRedirectsOnExpiredCheck', async ({ page }, testInfo) => {
  // Given: the warning is open; its zero recheck is in flight (held) when the device sleeps 45
  // minutes with the tab visible; the server's session ends meanwhile; performance.now() is frozen
  const { actions, openings } = await signedInWithFakeClock(page, testInfo, 'idleWatchdog');
  actions.answer('read', live(110_000));
  await openProtectedPage(page, actions);
  await expect(warning(page)).toBeVisible();
  const preWake = actions.hold('read');
  await page.clock.runFor(110_000);
  await preWake.arrived;
  await endServerSession(page);
  await sleepDevice(page, 45 * MINUTE);
  const redirected = toSessionEnded(page);

  // When: the watchdog's next tick; no visibilitychange and no pageshow event
  await page.clock.runFor(WATCHDOG_INTERVAL);

  // Then: the wake is detected: the dialog is hidden; the pre-wake answer (1 minute left) is
  // discarded, and the post-wake read's real answer, ended, sends the browser to /auth/session-ended
  await expect(idleDialog(page)).toBeHidden();
  preWake.release(live(60_000));
  await redirected;
  expect(reads(actions)[2]).toEqual({ kind: 'read', real: ENDED, sent: ENDED });
  expect(openings).toEqual(['open', 'closed']);
});

// ==================== ACCESSIBILITY ====================

test('givenIdleWarning_whenScannedWithAxe_thenNoSeriousOrCriticalViolations', async ({ page }, testInfo) => {
  // Given: its three forms, each opened by the server's answers (Chromium scans them live, Firefox
  // as copies in a fresh page: support.ts, expectNoSeriousAxeViolations)
  const { actions } = await signedInWithFakeClock(page, testInfo, 'idleAxe');
  await page.emulateMedia({ reducedMotion: 'reduce' });

  // When / Then: at the idle limit
  actions.answer('read', live(100_000));
  await openProtectedPage(page, actions);
  await expect(warning(page).getByRole('button', { name: 'Stay signed in' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'idle warning');
  // at the absolute limit
  actions.answer('read', live(100_000, 'absolute'));
  await openProtectedPage(page, actions);
  await expect(warning(page).getByRole('button', { name: 'Close' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'idle warning at the absolute limit');
  // while "Stay signed in" runs: focus stays on its button, which is aria-disabled, never on the
  // page (F.9 review A8); its answer is held during the scan (no network-idle wait for it; Firefox's
  // copy is made while it is held)
  actions.answer('read', live(100_000));
  await openProtectedPage(page, actions);
  await expect(warning(page).getByRole('button', { name: 'Stay signed in' })).toBeFocused();
  const held = actions.hold('extend');
  await page.keyboard.press('Enter');
  await held.arrived;
  const staying = warning(page).getByRole('button', { name: 'Staying signed in…' });
  await expect(staying).toBeFocused();
  await expect(staying).toHaveAttribute('aria-disabled', 'true');
  await expectNoSeriousAxeViolations(page, testInfo, 'idle warning, staying signed in', { inFlight: true });
  held.release(live(100_000));
  await actions.received('extend', 1);
  // after a failed "Stay signed in": its alert, focus back on the button
  actions.answer('read', live(100_000));
  await openProtectedPage(page, actions);
  await expect(warning(page).getByRole('button', { name: 'Stay signed in' })).toBeFocused();
  actions.fail('extend');
  await page.keyboard.press('Enter');
  await expect(warning(page).getByRole('alert')).toHaveText('We could not keep you signed in. Check your connection, then try again.');
  await expect(warning(page).getByRole('button', { name: 'Stay signed in' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'idle warning, extension failed');
  // and when the server cannot be asked: the zero recheck fails; "Try again" asks again
  actions.answer('read', live(100_000));
  await openProtectedPage(page, actions);
  actions.fail('read');
  await page.clock.runFor(100_000);
  const unconfirmed = page.getByRole('dialog', { name: 'We could not check your session' });
  await expect(unconfirmed).toHaveAccessibleDescription('You may still be signed in. Check your connection, then try again.');
  const tryAgain = unconfirmed.getByRole('button', { name: 'Try again' });
  await expect(tryAgain).toBeFocused();
  // the failed extension above and this read
  expect(actions.failed).toBe(2);
  await page.keyboard.press('Enter');
  await expect(idleDialog(page)).toBeHidden();
  // a read after a wake is tried once more after 3 seconds before "could not check" shows
  actions.fail('read');
  actions.fail('read');
  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  await page.clock.runFor(3_000);
  await expect(tryAgain).toBeFocused();
  expect(actions.failed).toBe(4);
  await expectNoSeriousAxeViolations(page, testInfo, 'idle warning, session not confirmed');
});
