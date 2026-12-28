// The waitlist form and its pages in the browser (MW.4: SEC-2 and SEC-3 on the form route, SEC-10,
// A11Y-2's MW.4 part, A11Y-8; plan 6.4, 11.8). The API is answered by routes of the test (the Worker
// itself is tested by worker/test and the integration suite), and Turnstile's script by a local stub
// served for its URL, so nothing reaches another server.
import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Page, type Request } from '@playwright/test';
import { closing, consent, eligibility } from '../src/content/waitlist.ts';

const ORIGIN = 'http://127.0.0.1:4323';
const TURNSTILE = 'https://challenges.cloudflare.com';
const TOKEN = `${'A'.repeat(42)}A`;
const MANAGE = `m1.1.${'0'.repeat(8)}-0000-4000-8000-${'0'.repeat(12)}.1.${'B'.repeat(42)}A`;
const STUB = `window.turnstile = { n: 0, render(el, options) { this.options = options; el.setAttribute('data-stub', 'rendered');
  setTimeout(() => options.callback('stub-pass-e2e-' + (++this.n)), 5); return 'w1'; },
  reset() { setTimeout(() => this.options.callback('stub-pass-e2e-' + (++this.n)), 5); } };`;

/** The form closes by the visitor's clock: every test sets it, so none depends on the day it runs. */
const CLOSES = closing!.at;
const setClock = (page: Page, now: number) => page.clock.setFixedTime(now);

interface Watched {
  violations: string[];
  foreign: string[];
  api: Request[];
}

async function watch(page: Page, options: { turnstile?: 'stub' | 'blocked' } = {}): Promise<Watched> {
  const watched: Watched = { violations: [], foreign: [], api: [] };
  await setClock(page, CLOSES - 86_400_000);
  await page.addInitScript(() => {
    document.addEventListener('securitypolicyviolation', (event) => console.error(`CSP violation: ${event.violatedDirective} ${event.blockedURI}`));
  });
  page.on('console', (message) => { if (message.text().startsWith('CSP violation')) watched.violations.push(message.text()); });
  page.on('request', (request) => {
    if (!request.url().startsWith(`${ORIGIN}/`)) watched.foreign.push(request.url());
    if (request.url().startsWith(`${ORIGIN}/api/`)) watched.api.push(request);
  });
  if (options.turnstile === 'blocked') await page.route(`${TURNSTILE}/**`, (route) => route.abort());
  else await page.route(`${TURNSTILE}/**`, (route) => route.fulfill({ contentType: 'text/javascript', body: STUB }));
  return watched;
}

function answer(page: Page, path: string, ...replies: { status: number; body?: unknown; headers?: Record<string, string> }[]): void {
  let index = 0;
  void page.route(`**${path}`, (route) => {
    const reply = replies[Math.min(index, replies.length - 1)]!;
    index += 1;
    return route.fulfill({
      status: reply.status,
      headers: { 'Cache-Control': 'no-store', ...reply.headers },
      contentType: reply.status >= 400 ? 'application/problem+json' : 'application/json',
      body: reply.body === undefined ? '' : JSON.stringify(reply.body),
    });
  });
}

/** Types an address and ticks the required box, as a person who may join does. */
async function fillIn(page: Page, address = 'person@mail.example'): Promise<void> {
  await page.locator('#email').fill(address);
  await page.locator('#statement').check();
}

async function seriousAxeViolations(page: Page): Promise<string[]> {
  const axe = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa']).analyze();
  return axe.violations.filter((violation) => violation.impact === 'serious' || violation.impact === 'critical').map((violation) => violation.id);
}

/** Pixels by which the page is wider than its window. */
const sidewaysScroll = (page: Page) => page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);

const problem = (status: number, code: string) => ({ status, body: { type: 'about:blank', title: 'x', status, code, requestId: '0' } });

test.describe('the waitlist form', () => {
  test('givenFormRoute_whenFocused_thenOnlyTurnstileOriginRequested', async ({ page }) => {
    const watched = await watch(page);
    await page.goto('/early-access/');
    await page.waitForLoadState('networkidle');
    expect(watched.foreign, 'nothing before the form is focused').toEqual([]);
    await page.locator('#email').focus();
    await page.locator('waitlist-form[data-ready]').waitFor();
    expect(watched.foreign.length).toBeGreaterThan(0);
    expect(watched.foreign.every((url) => url.startsWith(`${TURNSTILE}/turnstile/v0/api.js`))).toBe(true);
    expect(watched.violations).toEqual([]);
  });

  test('givenOtherWaitlistPages_whenUsed_thenNoThirdPartyRequest', async ({ page }) => {
    const watched = await watch(page);
    for (const path of ['/', `/confirm/#token=${TOKEN}`, `/manage/#token=${MANAGE}`, '/waitlist/check-email/']) {
      await page.goto(path);
      await page.locator('body').click({ position: { x: 5, y: 5 } });
      await page.keyboard.press('Tab');
    }
    expect(watched.foreign).toEqual([]);
    expect(watched.violations).toEqual([]);
  });

  test('givenInvalidEmail_whenSubmitted_thenErrorSummaryTakesFocusAndFieldIsInvalid', async ({ page }) => {
    const watched = await watch(page);
    await page.goto('/early-access/');
    await page.locator('#email').fill('not-an-address');
    await page.locator('#waitlist button[type="submit"]').click();
    const summary = page.locator('[data-summary]');
    await expect(summary).toBeVisible();
    await expect(summary).toBeFocused();
    await expect(summary).toContainText('Enter a complete email address.');
    await expect(page.locator('#email')).toHaveAttribute('aria-invalid', 'true');
    await expect(page.locator('#email')).toHaveAttribute('aria-describedby', 'email-hint email-error');
    await expect(page.locator('#email-error')).toHaveText('Enter a complete email address.');
    expect(watched.api).toEqual([]);
    // The summary's link takes focus to the field.
    await summary.getByRole('link').click();
    await expect(page.locator('#email')).toBeFocused();
    expect(await seriousAxeViolations(page)).toEqual([]);
  });

  test('givenServerRefusesTheAddress_whenSubmitted_thenFieldMarkedInvalid', async ({ page }) => {
    await watch(page);
    answer(page, '/api/v1/waitlist', problem(400, 'invalid-email'));
    await page.goto('/early-access/');
    await fillIn(page);
    await page.locator('waitlist-form[data-ready]').waitFor();
    await page.locator('#waitlist button[type="submit"]').click();
    await expect(page.locator('[data-summary]')).toBeFocused();
    await expect(page.locator('#email')).toHaveAttribute('aria-invalid', 'true');
  });

  test('givenTurnstileScriptBlocked_whenSubmitting_thenNoRequestAndRetryMessage', async ({ page }) => {
    const watched = await watch(page, { turnstile: 'blocked' });
    await page.goto('/early-access/');
    await fillIn(page);
    await page.waitForTimeout(200);
    await page.locator('#waitlist button[type="submit"]').click();
    await expect(page.locator('[data-summary]')).toContainText('Our spam check could not load. Check that your browser allows challenges.cloudflare.com, then try again.');
    expect(watched.api).toEqual([]);
  });

  test('givenTurnstileScriptBlockedThenReachable_whenSubmittingAgain_thenChallengeLoadsWithoutReload', async ({ page }) => {
    const watched = await watch(page, { turnstile: 'blocked' });
    answer(page, '/api/v1/waitlist', { status: 202, body: { status: 'check-your-inbox', mailDelayed: false } });
    await page.goto('/early-access/');
    await fillIn(page);
    await page.waitForTimeout(200);
    await page.locator('#waitlist button[type="submit"]').click();
    await expect(page.locator('[data-summary]')).toBeFocused();
    // The network comes back: the retry the first attempt started now loads the widget.
    await page.unroute(`${TURNSTILE}/**`);
    await page.route(`${TURNSTILE}/**`, (route) => route.fulfill({ contentType: 'text/javascript', body: STUB }));
    await page.locator('#waitlist button[type="submit"]').click();
    await page.locator('waitlist-form[data-ready]').waitFor();
    await page.locator('#waitlist button[type="submit"]').click();
    await page.waitForURL('**/waitlist/check-email/');
    expect(watched.api.length).toBe(1);
  });

  test('givenValidSubmission_whenAccepted_thenCheckEmailPageWithoutAddressInUrl', async ({ page }) => {
    const watched = await watch(page);
    answer(page, '/api/v1/waitlist', { status: 202, body: { status: 'check-your-inbox', mailDelayed: false } });
    await page.goto('/early-access/');
    // Keyboard only (A11Y-2): Tab into the field, type, Space on the box, Enter to send.
    await page.locator('#email').focus();
    await page.keyboard.type('person@mail.example');
    await page.keyboard.press('Tab');
    await expect(page.locator('input[name="design-partner"]')).toBeFocused();
    await page.keyboard.press('Space');
    await page.keyboard.press('Tab');
    await expect(page.locator('input[name="age-and-country"]')).toBeFocused();
    await page.keyboard.press('Space');
    await page.locator('waitlist-form[data-ready]').waitFor();
    await page.locator('#email').focus();
    await page.keyboard.press('Enter');
    await page.waitForURL('**/waitlist/check-email/');
    expect(page.url()).toBe(`${ORIGIN}/waitlist/check-email/`);
    const request = watched.api[0]!;
    expect(request.method()).toBe('POST');
    expect(request.headers()['content-type']).toBe('application/json');
    expect(request.headers()['idempotency-key']).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
    expect(JSON.parse(request.postData() ?? '')).toEqual({ email: 'person@mail.example', challengeToken: 'stub-pass-e2e-1', noticeVersion: consent.noticeVersion, formVersion: consent.formVersion, ageAndCountryConfirmed: true, designPartnerContact: true, company: '' });
    expect(watched.violations).toEqual([]);
  });

  test('givenFieldEditedAfterResponse_whenResubmitted_thenNewKeyAndNewChallengeToken', async ({ page }) => {
    const watched = await watch(page);
    answer(page, '/api/v1/waitlist', { ...problem(503, 'temporarily-unavailable'), headers: { 'Retry-After': '30' } }, { status: 202, body: { status: 'check-your-inbox', mailDelayed: false } });
    await page.goto('/early-access/');
    await fillIn(page);
    await page.locator('waitlist-form[data-ready]').waitFor();
    await page.locator('#waitlist button[type="submit"]').click();
    await expect(page.locator('[data-summary]')).toContainText('Something went wrong on our side. Please try again in a minute.');
    await page.locator('#email').fill('person2@mail.example');
    await page.locator('waitlist-form[data-ready]').waitFor();
    await page.locator('#waitlist button[type="submit"]').click();
    await page.waitForURL('**/waitlist/check-email/');
    const [first, second] = watched.api;
    expect(first!.headers()['idempotency-key']).not.toBe(second!.headers()['idempotency-key']);
    expect(JSON.parse(first!.postData()!).challengeToken).not.toBe(JSON.parse(second!.postData()!).challengeToken);
  });

  test('givenRefusalsAndOutages_whenSubmitted_thenEachExplainedInTheSummary', async ({ page }) => {
    await watch(page);
    answer(page, '/api/v1/waitlist', problem(403, 'challenge-failed'), problem(429, 'rate-limited'), { ...problem(503, 'temporarily-unavailable'), headers: { 'Retry-After': '300' } });
    await page.goto('/early-access/');
    await fillIn(page);
    for (const text of ['We could not verify the request. Please try again.', 'Too many attempts from your network. Please wait a minute and try again.', 'We are doing maintenance. Please try again shortly.']) {
      await page.locator('waitlist-form[data-ready]').waitFor();
      await page.locator('#waitlist button[type="submit"]').click();
      await expect(page.locator('[data-summary]')).toContainText(text);
    }
  });

  test('givenForm_whenRead_thenItNamesTheListedCountriesAndTheAgeBeforeTheFields', async ({ page }) => {
    await watch(page);
    await page.goto('/early-access/');
    const who = page.locator('#waitlist [data-countries]');
    await expect(who).toHaveText(eligibility.who.text);
    await expect(who).toContainText('18 or older');
    await expect(page.locator('#waitlist')).toContainText('You may be refused if you use a VPN or travel.');
    expect(await page.evaluate(() => Boolean(document.querySelector('[data-countries]')!.compareDocumentPosition(document.querySelector('#email')!) & Node.DOCUMENT_POSITION_FOLLOWING))).toBe(true);
  });

  test('givenRequiredBoxLeftEmpty_whenSubmitted_thenNoRequestAndTheErrorLeadsToTheBox', async ({ page }) => {
    const watched = await watch(page);
    await page.goto('/early-access/');
    const box = page.locator('#statement');
    await expect(box).not.toBeChecked();
    await page.locator('#email').fill('person@mail.example');
    await page.locator('waitlist-form[data-ready]').waitFor();
    await page.locator('#waitlist button[type="submit"]').click();
    const summary = page.locator('[data-summary]');
    await expect(summary).toBeFocused();
    await expect(box).toHaveAttribute('aria-invalid', 'true');
    await expect(box).toHaveAccessibleDescription('Tick the box about your age and your country.');
    await expect(page.locator('#email')).not.toHaveAttribute('aria-invalid', 'true');
    expect(watched.api).toEqual([]);
    expect(await seriousAxeViolations(page)).toEqual([]);
    // By keyboard: the ring of the focus replaces the mark of the error, so a reader sees where they are.
    const outline = () => box.evaluate((element) => { const { outlineColor, outlineWidth, outlineOffset, outlineStyle } = getComputedStyle(element); return { outlineColor, outlineWidth, outlineOffset, outlineStyle }; });
    const marked = await outline();
    await summary.getByRole('link').press('Enter');
    await expect(box).toBeFocused();
    const focused = await outline();
    expect(focused).not.toEqual(marked);
    expect(focused.outlineColor).not.toBe(marked.outlineColor);
    await page.keyboard.press('Space');
    await page.keyboard.press('Shift+Tab');
    expect(focused, 'the same ring as on every other control').toEqual(await page.locator('input[name="design-partner"]').evaluate((element) => { const { outlineColor, outlineWidth, outlineOffset, outlineStyle } = getComputedStyle(element); return { outlineColor, outlineWidth, outlineOffset, outlineStyle }; }));
    answer(page, '/api/v1/waitlist', { status: 202, body: { status: 'check-your-inbox', mailDelayed: false } });
    await page.locator('#waitlist button[type="submit"]').click();
    await page.waitForURL('**/waitlist/check-email/');
    expect(JSON.parse(watched.api[0]!.postData()!).ageAndCountryConfirmed).toBe(true);
  });

  test('givenForm_whenRead_thenConsentParagraphsStatementAndLinksAreShown', async ({ page }) => {
    await watch(page);
    await page.goto('/early-access/');
    await expect(page.locator('.wl-consent p')).toHaveText(consent.paragraphs);
    await expect(page.getByRole('checkbox', { name: consent.statement })).toHaveAttribute('required', '');
    await expect(page.locator('.wl-links a')).toHaveText(['Privacy notice', 'Terms of use']);
  });

  test.describe('at 320 pixels', () => {
    test.use({ viewport: { width: 320, height: 640 } });
    for (const [code, text] of [
      ['country-not-open', 'Your connection seems to come from a country that is not on our list, so we did not store your address.'],
      ['country-unknown', 'We could not tell which country your connection comes from, so we did not store your address.'],
    ] as const) {
      test(`givenCountryRefused_whenSubmittedByKeyboardAt320Pixels_thenExplainedAndTheFormCanBeSentAgain (${code})`, async ({ page, browserName }) => {
        const watched = await watch(page);
        answer(page, '/api/v1/waitlist', problem(403, code), { status: 202, body: { status: 'check-your-inbox', mailDelayed: false } });
        await page.goto('/early-access/');
        await page.locator('#email').focus();
        await page.keyboard.type('person@mail.example');
        await page.locator('#statement').check();
        await page.locator('#email').focus();
        await page.locator('waitlist-form[data-ready]').waitFor();
        await page.keyboard.press('Enter');
        const summary = page.locator('[data-summary]');
        await expect(summary).toBeFocused();
        await expect(summary).toContainText(text);
        // Nothing is wrong with the address, and it stays in the field.
        await expect(page.locator('#email')).not.toHaveAttribute('aria-invalid', 'true');
        await expect(page.locator('#email')).toHaveValue('person@mail.example');
        expect(await sidewaysScroll(page)).toBe(0);
        // Not in Firefox: that of Playwright 1.65.2 can crash when a scan follows typing in the same document
        // (docs/dependency-review.md, @axe-core/playwright), here in about one of ten runs and in none of 80 without
        // the scan. The two other browsers check this state. Try it again at the next Playwright upgrade.
        if (browserName !== 'firefox') expect(await seriousAxeViolations(page)).toEqual([]);
        await page.locator('waitlist-form[data-ready]').waitFor();
        await page.locator('#email').focus();
        await page.keyboard.press('Enter');
        await page.waitForURL('**/waitlist/check-email/');
        expect(watched.api[0]!.headers()['idempotency-key']).not.toBe(watched.api[1]!.headers()['idempotency-key']);
      });
    }
  });

  test('givenTheEndOfTheWaitlist_whenThePageOpens_thenTheFormIsGoneAndThePageSaysClosed', async ({ page }) => {
    const watched = await watch(page);
    await setClock(page, CLOSES);
    await page.goto('/early-access/');
    const closed = page.locator('[data-closed]');
    await expect(closed).toBeVisible();
    await expect(closed).toContainText('Waitlist closed');
    await expect(closed).toContainText(closing!.closed.text);
    await expect(page.locator('#waitlist form')).toBeHidden();
    expect(await seriousAxeViolations(page)).toEqual([]);
    expect(watched.foreign, 'no spam check without a form').toEqual([]);
    await setClock(page, CLOSES - 1);
    await page.reload();
    await expect(closed).toBeHidden();
    await expect(page.locator('#email')).toBeEnabled();
    await expect(page.locator('[data-end-dates]')).toHaveText(closing!.dates.text);
  });

  test('givenPageOpenOverTheEnd_whenSubmitted_thenTheClosedMessageTakesTheFormsPlaceAndTheFocus', async ({ page }) => {
    await watch(page);
    await page.setViewportSize({ width: 320, height: 640 });
    answer(page, '/api/v1/waitlist', problem(410, 'waitlist-closed'));
    await page.goto('/early-access/');
    await fillIn(page);
    await page.locator('waitlist-form[data-ready]').waitFor();
    await page.locator('#waitlist button[type="submit"]').click();
    await expect(page.locator('[data-closed]')).toBeFocused();
    await expect(page.locator('#waitlist form')).toBeHidden();
    await expect(page.locator('[data-summary]')).toBeHidden();
    expect(await sidewaysScroll(page)).toBe(0);
  });

  test('givenFormByKeyboard_whenTabbing_thenHoneypotNeverReachedAndFocusVisible', async ({ page }) => {
    await watch(page);
    await page.goto('/early-access/');
    await page.locator('#email').focus();
    const reached: string[] = [];
    for (let index = 0; index < 6; index += 1) {
      await page.keyboard.press('Tab');
      reached.push(await page.evaluate(() => `${document.activeElement?.tagName}:${document.activeElement?.getAttribute('name') ?? document.activeElement?.textContent?.trim().slice(0, 20)}`));
      const outline = await page.evaluate(() => getComputedStyle(document.activeElement!).outlineStyle);
      expect(outline).not.toBe('none');
    }
    expect(reached.some((entry) => entry.includes('company'))).toBe(false);
    expect(reached[0]).toBe('INPUT:design-partner');
  });

  test('givenMailDelayed_whenAccepted_thenDelayedLineShownAndFragmentRemoved', async ({ page }) => {
    await watch(page);
    answer(page, '/api/v1/waitlist', { status: 202, body: { status: 'check-your-inbox', mailDelayed: true } });
    await page.goto('/early-access/');
    await fillIn(page);
    await page.locator('waitlist-form[data-ready]').waitFor();
    await page.locator('#waitlist button[type="submit"]').click();
    await page.waitForURL('**/waitlist/check-email/**');
    await expect(page.getByText('Confirmation emails can take longer than usual to arrive.')).toBeVisible();
    expect(page.url()).toBe(`${ORIGIN}/waitlist/check-email/`);
  });
});

test.describe('the confirmation page', () => {
  test('givenConfirmPageLoaded_whenTokenRead_thenFragmentRemovedFromAddressBar', async ({ page }) => {
    const watched = await watch(page);
    await page.goto(`/confirm/#token=${TOKEN}`);
    await expect(page.locator('[data-confirm]')).toBeVisible();
    expect(page.url()).toBe(`${ORIGIN}/confirm/`);
    expect(await page.evaluate(() => window.location.hash)).toBe('');
    // Loading the page never confirms: a link scanner's visit changes nothing.
    await page.waitForTimeout(200);
    expect(watched.api).toEqual([]);
  });

  test('givenConfirmPage_whenButtonPressedByKeyboard_thenConfirmedAndQuestionsSavedOnce', async ({ page }) => {
    const watched = await watch(page);
    answer(page, '/api/v1/waitlist/confirmations', { status: 200, body: { status: 'confirmed', followUpToken: TOKEN, followUpExpiresAt: '2026-12-16T11:00:00.000Z' } });
    answer(page, '/api/v1/waitlist/follow-up', { status: 204 });
    await page.goto(`/confirm/#token=${TOKEN}`);
    await page.locator('[data-confirm]').focus();
    await page.keyboard.press('Enter');
    await expect(page.locator('[data-state="confirmed"]')).toBeFocused();
    await expect(page.locator('[data-state="confirmed"]')).toContainText('Joining the waitlist does not grant access.');
    expect(JSON.parse(watched.api[0]!.postData()!)).toEqual({ token: TOKEN });
    await page.locator('#q-useCase').selectOption('replace_in_house');
    await page.locator('#q-receiverRegion').selectOption('north_america');
    await page.locator('input[name="designPartnerContact"]').check();
    await page.getByRole('button', { name: 'Save answers' }).click();
    await expect(page.locator('[data-state="saved"]')).toBeVisible();
    expect(JSON.parse(watched.api[1]!.postData()!)).toEqual({ followUpToken: TOKEN, formVersion: consent.formVersion, useCase: 'replace_in_house', receiverRegion: 'north_america', designPartnerContact: true });
    expect(watched.violations).toEqual([]);
  });

  test('givenDesignPartnerBoxLeftEmpty_whenAnswersSaved_thenTheRequestSaysNothingAboutTheChoice', async ({ page }) => {
    const watched = await watch(page);
    answer(page, '/api/v1/waitlist/confirmations', { status: 200, body: { status: 'confirmed', followUpToken: TOKEN, followUpExpiresAt: '2026-12-16T11:00:00.000Z' } });
    answer(page, '/api/v1/waitlist/follow-up', { status: 204 });
    await page.goto(`/confirm/#token=${TOKEN}`);
    await page.locator('[data-confirm]').click();
    await expect(page.locator('input[name="designPartnerContact"]')).not.toBeChecked();
    await page.locator('#q-useCase').selectOption('exploring');
    await page.getByRole('button', { name: 'Save answers' }).click();
    await expect(page.locator('[data-state="saved"]')).toBeVisible();
    // The page cannot know an earlier choice, so an empty box must not be sent as "no".
    expect(JSON.parse(watched.api[1]!.postData()!)).toEqual({ followUpToken: TOKEN, formVersion: consent.formVersion, useCase: 'exploring' });
  });

  test('givenExpiredOrUsedLink_whenConfirmed_thenStateLinksToTheForm', async ({ page }) => {
    await watch(page);
    answer(page, '/api/v1/waitlist/confirmations', problem(410, 'link-expired'), { status: 200, body: { status: 'confirmed' } });
    await page.goto(`/confirm/#token=${TOKEN}`);
    await page.locator('[data-confirm]').click();
    const expired = page.locator('[data-state="expired"]');
    await expect(expired).toContainText('This link has expired.');
    await expect(expired.getByRole('link', { name: 'Join the beta waitlist' })).toHaveAttribute('href', '/early-access/#waitlist');
    // A new document (a fragment change alone would stay in the same one).
    await page.goto('/waitlist/check-email/');
    await page.goto(`/confirm/#token=${TOKEN}`);
    await page.locator('[data-confirm]').click();
    await expect(page.locator('[data-state="already"]')).toContainText('You are already confirmed.');
  });

  test('givenNoToken_whenConfirmPageOpened_thenExplainsWhereTheLinkComesFrom', async ({ page }) => {
    await watch(page);
    await page.goto('/confirm/');
    await expect(page.locator('[data-state="noToken"]')).toBeVisible();
    await expect(page.locator('[data-confirm]')).toBeHidden();
  });
});

test.describe('the manage page', () => {
  test('givenManageLink_whenUnsubscribeConfirmed_thenPostsTheTokenOnceAndFragmentRemoved', async ({ page }) => {
    const watched = await watch(page);
    answer(page, '/api/v1/waitlist/unsubscribe', { status: 200, body: { status: 'unsubscribed' } });
    await page.goto(`/manage/#token=${MANAGE}`);
    expect(page.url()).toBe(`${ORIGIN}/manage/`);
    await page.locator('[data-start="unsubscribe"]').focus();
    await page.keyboard.press('Enter');
    await expect(page.locator('[data-ask="unsubscribe"] [data-yes]')).toBeFocused();
    expect(watched.api).toEqual([]);
    await page.keyboard.press('Enter');
    await expect(page.locator('[data-state="unsubscribed"]')).toBeFocused();
    expect(watched.api.map((request) => JSON.parse(request.postData()!))).toEqual([{ manageToken: MANAGE }]);
  });

  test('givenManageLink_whenErasureCancelledThenConfirmed_thenDeletedState', async ({ page }) => {
    const watched = await watch(page);
    answer(page, '/api/v1/waitlist/erasure', { status: 200, body: { status: 'erased' } });
    await page.goto(`/manage/#token=${MANAGE}`);
    await page.locator('[data-start="erase"]').click();
    await page.locator('[data-ask="erase"] [data-no]').click();
    await expect(page.locator('[data-start="erase"]')).toBeFocused();
    expect(watched.api).toEqual([]);
    await page.locator('[data-start="erase"]').click();
    await page.locator('[data-ask="erase"] [data-yes]').click();
    await expect(page.locator('[data-state="erased"]')).toBeFocused();
    await expect(page.locator('[data-state="erased"]')).toContainText('a coded “do not email” record stays for up to about a year');
    await expect(page.locator('[data-actions]')).toBeHidden();
  });

  test('givenManageLink_whenDesignPartnerContactStoppedByKeyboardAt320Pixels_thenOnlyThatRequestAndTheOtherActionsStay', async ({ page }) => {
    const watched = await watch(page);
    await page.setViewportSize({ width: 320, height: 640 });
    answer(page, '/api/v1/waitlist/design-partner-withdrawal', { status: 200, body: { status: 'design-partner-withdrawn' } });
    await page.goto(`/manage/#token=${MANAGE}`);
    await page.locator('[data-start="unsubscribe"]').focus();
    await page.keyboard.press('Tab');
    await expect(page.locator('[data-start="partner"]')).toBeFocused();
    await page.keyboard.press('Enter');
    const ask = page.getByRole('group', { name: 'Stop design-partner contact' });
    await expect(ask).toContainText('Take back this choice and delete your answers to the three optional questions? Nothing else changes.');
    await expect(ask.locator('[data-yes]')).toBeFocused();
    expect(watched.api).toEqual([]);
    expect(await sidewaysScroll(page)).toBe(0);
    expect(await seriousAxeViolations(page)).toEqual([]);
    await page.keyboard.press('Enter');
    const done = page.locator('[data-state="partnerDone"]');
    await expect(done).toBeFocused();
    await expect(done).toHaveText('Your choice is taken back and your optional answers are deleted. Nothing else changed.');
    expect(watched.api.map((request) => [new URL(request.url()).pathname, JSON.parse(request.postData()!)])).toEqual([['/api/v1/waitlist/design-partner-withdrawal', { manageToken: MANAGE }]]);
    await expect(page.locator('[data-start="unsubscribe"]')).toBeVisible();
    await expect(page.locator('[data-start="erase"]')).toBeVisible();
    expect(await sidewaysScroll(page)).toBe(0);
    expect(await seriousAxeViolations(page)).toEqual([]);
    expect(watched.violations).toEqual([]);
  });

  test('givenLinkOfADeletedSignUp_whenUnsubscribing_thenSaidCalmlyAndNoActionIsLeft', async ({ page }) => {
    await watch(page);
    answer(page, '/api/v1/waitlist/unsubscribe', { status: 200, body: { status: 'already-deleted' } });
    await page.goto(`/manage/#token=${MANAGE}`);
    await page.locator('[data-start="unsubscribe"]').click();
    await page.locator('[data-ask="unsubscribe"] [data-yes]').click();
    await expect(page.locator('[data-state="gone"]')).toBeFocused();
    await expect(page.locator('[data-state="gone"]')).toContainText('This entry is deleted already and gets no email.');
    await expect(page.locator('[data-actions]')).toBeHidden();
    await expect(page.locator('[data-state="invalid"]')).toBeHidden();
  });

  test('givenInvalidLink_whenUsed_thenExplained', async ({ page }) => {
    await watch(page);
    answer(page, '/api/v1/waitlist/unsubscribe', problem(400, 'invalid-link'));
    await page.goto(`/manage/#token=${MANAGE}`);
    await page.locator('[data-start="unsubscribe"]').click();
    await page.locator('[data-ask="unsubscribe"] [data-yes]').click();
    await expect(page.locator('[data-state="invalid"]')).toContainText('This link is not valid. It may come from an older email.');
  });
});

test.describe('without JavaScript', () => {
  test.use({ javaScriptEnabled: false });

  test('givenNoJavaScript_whenWaitlistPagesLoad_thenEachExplainsThatItNeedsJavaScript', async ({ page }) => {
    for (const path of ['/early-access/', `/confirm/#token=${TOKEN}`, `/manage/#token=${MANAGE}`]) {
      await page.goto(path);
      await expect(page.getByText(/needs JavaScript\. To make a request by email instead, see the privacy page\./).first()).toBeVisible();
    }
    await page.goto('/waitlist/check-email/');
    await expect(page.getByText('Check your inbox.')).toBeVisible();
  });

  test('givenNoJavaScript_whenFormRead_thenTheCountriesAndTheAgeAreShown', async ({ page }) => {
    await page.goto('/early-access/');
    await expect(page.locator('#waitlist [data-countries]')).toBeVisible();
    await expect(page.locator('#waitlist [data-countries]')).toContainText('18 or older');
  });
});
