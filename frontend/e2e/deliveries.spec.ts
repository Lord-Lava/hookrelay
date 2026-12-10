import { readFileSync } from 'node:fs';

import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';

import {
  cycleCount,
  cyclesTable,
  deadLetteredDelivery,
  deliveriesOf,
  endpointViaApi,
  eventViaApi,
  machineApi,
  openDelivery,
  projectWithKey,
  receiver,
} from './operations.ts';
import { acceptInvitation, DASHBOARD, invite, newPersonContext, recordCspViolations, userFor, waitForIdleRead } from './support.ts';

/**
 * Events, deliveries and replay end to end (docs/FRONTEND_PLAN.md F.6 J and M) against the e2e
 * stack's dispatcher and the R7.3 receiver: event data rendered as inert text with every digit, a
 * large payload shown in part and read whole only from the event's data route, a dead-lettered delivery replayed (202, a new
 * cycle), the same form submitted twice (one new cycle, then "already started"), a disabled
 * endpoint's 409, no replay control for a delivered delivery or a viewer, and fifty deliveries paged
 * in order.
 */

/** The text of the event page's data (the `<code>` of JsonText). */
function eventData(page: Page) {
  return page.getByRole('region', { name: 'Event data', exact: true }).locator('code');
}

async function openEvent(page: Page, projectId: string, eventId: string): Promise<void> {
  await page.goto(`/projects/${projectId}/events/${eventId}`);
  await expect(page.getByRole('heading', { level: 2, name: 'Data' })).toBeVisible();
}

/** Starts a replay through the confirmation dialog of the delivery's page. */
async function replay(page: Page, deliveryId: string, reason?: string): Promise<void> {
  if (reason !== undefined) {
    await page.getByLabel('Reason (optional)').fill(reason);
  }
  await page.getByRole('button', { name: 'Replay delivery' }).click();
  const dialog = page.getByRole('dialog', { name: `Replay delivery ${deliveryId.slice(0, 8)}…?` });
  await expect(dialog.getByRole('button', { name: 'Cancel' })).toBeFocused();
  await dialog.getByRole('button', { name: 'Replay delivery' }).click();
  await expect(dialog).toHaveCount(0);
}

// ==================== SAFE RENDERING (H.2, H.3) ====================

test('givenEventWithHtmlAndScriptPayload_whenViewed_thenRenderedAsTextAndNothingExecutes', async ({ page }, testInfo) => {
  test.slow();
  // Given: an endpoint whose description and an event whose data hold markup, script and javascript: URLs
  const violations = await recordCspViolations(page);
  const dialogs: string[] = [];
  page.on('dialog', (dialog) => {
    dialogs.push(dialog.message());
    void dialog.dismiss();
  });
  const setup = await projectWithKey(page, userFor(testInfo, 'payloadOwner'), 'Payload journey');
  const api = await machineApi(setup.apiKey);
  const description = '<img src=x onerror="window.hrXss=1"><b>bold</b>';
  const endpointId = await endpointViaApi(api, `${receiver()}/hook/ok`, ['order.created'], description);
  const data =
    '{"note":"<script>window.hrXss=2</script>","image":"<img src=x onerror=\\"window.hrXss=3\\">",' +
    '"link":"javascript:window.hrXss=4","markdown":"[open](javascript:window.hrXss=5) **bold**"}';
  const eventId = await eventViaApi(api, 'order.created', data);

  // When: the event page
  await openEvent(page, setup.projectId, eventId);

  // Then: every value as text; the code element holds one text node and no element at all
  const code = eventData(page);
  await expect(code).toContainText('"note": "<script>window.hrXss=2</script>"');
  await expect(code).toContainText('"image": "<img src=x onerror=\\"window.hrXss=3\\">"');
  await expect(code).toContainText('"markdown": "[open](javascript:window.hrXss=5) **bold**"');
  expect(await code.evaluate((element) => [element.childElementCount, element.childNodes.length, element.firstChild?.nodeType])).toEqual([0, 1, 3]);
  // and nothing anywhere became markup or ran
  const inert = async (): Promise<unknown> =>
    page.evaluate(() => ({
      flag: (window as unknown as { hrXss?: unknown }).hrXss ?? null,
      images: document.querySelectorAll('main img').length,
      bold: document.querySelectorAll('main b').length,
      javascriptLinks: document.querySelectorAll('a[href^="javascript:" i]').length,
    }));
  expect(await inert()).toEqual({ flag: null, images: 0, bold: 0, javascriptLinks: 0 });

  // When / Then: the endpoint's description on its list and its page, as text
  await page.goto(`/projects/${setup.projectId}/endpoints`);
  await expect(page.getByRole('table', { name: 'Endpoints' })).toContainText(description);
  expect(await inert()).toEqual({ flag: null, images: 0, bold: 0, javascriptLinks: 0 });
  await page.goto(`/projects/${setup.projectId}/endpoints/${endpointId}`);
  await expect(page.getByRole('heading', { level: 1, name: description })).toBeVisible();
  await expect(page.getByLabel('Description (optional)')).toHaveValue(description);
  expect(await inert()).toEqual({ flag: null, images: 0, bold: 0, javascriptLinks: 0 });
  // and the browser saw no script run, no dialog and no CSP violation
  expect(dialogs).toEqual([]);
  expect(violations).toEqual([]);
  await api.dispose();
});

test('givenEventWithFortyDigitNumber_whenViewed_thenAllDigitsShown', async ({ page }, testInfo) => {
  // Given: numbers beyond IEEE-754 precision, sent digit by digit (README "Numbers in event data")
  const setup = await projectWithKey(page, userFor(testInfo, 'payloadOwner'), 'Digits journey');
  const api = await machineApi(setup.apiKey);
  const amount = '1234567890123456789012345678901234567890';
  // The keys are in PostgreSQL jsonb's order (shorter keys first), so the stored order is the sent one.
  const eventId = await eventViaApi(api, 'payment.settled', `{"fee":1499.10,"rate":0.1234567890123456789012345678901234567890,"amount":${amount}}`);

  // When
  await openEvent(page, setup.projectId, eventId);

  // Then: exactly the indented text with every digit, the trailing zero and no exponent or rounding
  const code = eventData(page);
  await expect(code).toHaveText(`{\n  "fee": 1499.10,\n  "rate": 0.1234567890123456789012345678901234567890,\n  "amount": ${amount}\n}`);
  expect(await code.textContent()).toBe(`{\n  "fee": 1499.10,\n  "rate": 0.1234567890123456789012345678901234567890,\n  "amount": ${amount}\n}`);
  await api.dispose();
});

test('givenLargePayload_whenShownAllAndDownloaded_thenWholeTextOnlyFromTheDataRoute', async ({ page }, testInfo) => {
  // Given: an event of about 70 KiB of data whose marker member comes last (PostgreSQL jsonb orders
  // shorter keys first); the data route's answers are recorded
  const setup = await projectWithKey(page, userFor(testInfo, 'payloadOwner'), 'Download journey');
  const api = await machineApi(setup.apiKey);
  const eventId = await eventViaApi(api, 'report.ready', `{"rows":"${'x'.repeat(70_000)}","trailerMark":"zq-tail-91"}`);
  const dataPath = `/projects/${setup.projectId}/events/${eventId}/data`;
  const routeAnswers: { url: string; status: number; headers: Record<string, string> }[] = [];
  page.on('response', (response) => {
    if (new URL(response.url()).pathname === dataPath) {
      routeAnswers.push({ url: response.url(), status: response.status(), headers: response.headers() });
    }
  });

  // When: the event page
  await openEvent(page, setup.projectId, eventId);

  // Then: the first 64 KiB only, also in the page's own HTML and RSC payload
  await expect(page.getByText('Showing the first 64 KiB of 69 KiB.')).toBeVisible();
  expect(await eventData(page).textContent()).not.toContain('zq-tail-91');
  expect(await page.content()).not.toContain('zq-tail-91');

  // When: "Show all"
  await page.getByRole('button', { name: 'Show all' }).click();

  // Then: the whole text, read from the data route
  await expect(eventData(page)).toContainText('"trailerMark": "zq-tail-91"');
  await expect(page.getByText('Showing all 69 KiB.')).toBeVisible();
  const shown = (await eventData(page).textContent()) ?? '';

  // When: "Download JSON"
  const [download] = await Promise.all([page.waitForEvent('download'), page.getByRole('link', { name: 'Download JSON' }).click()]);

  // Then: the file is the shown text, named after the event, served without store or sniffing
  expect(download.suggestedFilename()).toBe(`event-${eventId}.json`);
  const file = readFileSync(await download.path(), 'utf8');
  expect(file).toBe(shown);
  expect((JSON.parse(file) as { rows: string }).rows).toHaveLength(70_000);
  await expect.poll(() => routeAnswers.length).toBeGreaterThanOrEqual(1);
  for (const answer of routeAnswers) {
    expect(answer.status).toBe(200);
    expect(answer.headers['cache-control']).toBe('no-store');
    expect(answer.headers['x-content-type-options']).toBe('nosniff');
    expect(answer.headers['content-type']).toBe('application/json; charset=utf-8');
  }
  await api.dispose();
});

// ==================== REPLAY (H.4) ====================

test('givenDeadLetteredDelivery_whenReplayed_then202AndNewCycleListed', async ({ page }, testInfo) => {
  test.slow();
  // Given: a delivery dead-lettered by the receiver's 410
  const setup = await projectWithKey(page, userFor(testInfo, 'replayOwner'), 'Replay journey');
  const api = await machineApi(setup.apiKey);
  const { deliveryId, eventId } = await deadLetteredDelivery(api);
  await openDelivery(page, setup.projectId, deliveryId);
  await expect(page.getByRole('main').getByText('Dead-lettered', { exact: true }).first()).toBeVisible();
  // the summary's error code with its legend (the attempts table holds it too, for assistive technology)
  await expect(page.getByText(': The receiver answered 4XX (permanent).').first()).toBeVisible();
  await expect(cyclesTable(page).locator('tbody tr')).toHaveCount(1);

  // When: it is replayed with a reason
  await replay(page, deliveryId, 'ops-ticket-4711');

  // Then: "Replay started: cycle 1." takes focus, and the new cycle is listed
  await expect(page.getByRole('status').filter({ hasText: 'Replay started: cycle 1.' })).toBeFocused();
  await expect(cyclesTable(page).locator('tbody tr')).toHaveCount(2);
  await expect(cyclesTable(page).getByRole('row', { name: /^1\b/ })).toBeVisible();
  expect(await cycleCount(api, deliveryId)).toBe(2);
  // and the event links back from the delivery
  await expect(page.getByRole('link', { name: new RegExp(`event ${eventId}`) })).toHaveAttribute('href', `/projects/${setup.projectId}/events/${eventId}`);
  await api.dispose();
});

test('givenReplayFormSubmittedTwice_whenProcessed_thenOneNewCycleAndAlreadyStartedMessage', async ({ page }, testInfo) => {
  test.slow();
  // Given: a dead-lettered delivery's page, its form holding the idempotency key of this render
  const setup = await projectWithKey(page, userFor(testInfo, 'replayOwner'), 'Double replay');
  const api = await machineApi(setup.apiKey);
  const { deliveryId } = await deadLetteredDelivery(api);
  await openDelivery(page, setup.projectId, deliveryId);
  await waitForIdleRead(page);
  const posts: string[] = [];
  page.on('request', (request) => {
    if (request.method() === 'POST' && request.headers()['next-action'] !== undefined) {
      posts.push(new URL(request.url()).pathname);
    }
  });

  // When: the same form is submitted twice at once (a double click that beat the disabled button)
  await page.getByLabel('Reason (optional)').fill('double-submit');
  await page.locator('form:has(#replay-reason)').evaluate((form: HTMLFormElement) => {
    form.requestSubmit();
    form.requestSubmit();
  });

  // Then: two requests with one key; the second is the backend's idempotent repeat (200)
  await expect(page.getByRole('status').filter({ hasText: 'This replay was already started: cycle 1.' })).toBeVisible();
  expect(posts).toEqual([`/projects/${setup.projectId}/deliveries/${deliveryId}`, `/projects/${setup.projectId}/deliveries/${deliveryId}`]);
  // and exactly one new cycle
  expect(await cycleCount(api, deliveryId)).toBe(2);
  await page.reload();
  await expect(cyclesTable(page).locator('tbody tr')).toHaveCount(2);
  await api.dispose();
});

test('givenDisabledEndpoint_whenReplaying_then409MessageShown', async ({ page }, testInfo) => {
  test.slow();
  // Given: a dead-lettered delivery whose endpoint is then disabled in the dashboard
  const setup = await projectWithKey(page, userFor(testInfo, 'replayOwner'), 'Disabled replay');
  const api = await machineApi(setup.apiKey);
  const { endpointId, deliveryId } = await deadLetteredDelivery(api);
  await page.goto(`/projects/${setup.projectId}/endpoints/${endpointId}`);
  await page.getByRole('button', { name: 'Disable endpoint' }).click();
  const dialog = page.getByRole('dialog', { name: `Disable the endpoint ${receiver()}/hook/gone?` });
  await expect(dialog.getByRole('button', { name: 'Cancel' })).toBeFocused();
  await dialog.getByRole('button', { name: 'Disable endpoint' }).click();
  await expect(page.getByRole('status').filter({ hasText: 'Endpoint disabled.' })).toBeFocused();
  await expect(page.getByRole('button', { name: 'Enable endpoint' })).toBeVisible();

  // When: the delivery is replayed with a reason
  await openDelivery(page, setup.projectId, deliveryId);
  await replay(page, deliveryId, 'ops-ticket-4712');

  // Then: the backend's 409 with the way to the endpoint, and no new cycle
  const status = page.getByRole('status').filter({ hasText: "The delivery's endpoint is disabled; enable it before replaying." });
  await expect(status).toBeFocused();
  await expect(status.getByRole('link', { name: 'Open the endpoint' })).toHaveAttribute('href', `/projects/${setup.projectId}/endpoints/${endpointId}`);
  expect(await cycleCount(api, deliveryId)).toBe(1);
  // and the reason stays for the retry, which sends the same key with the same reason
  await expect(page.getByLabel('Reason (optional)')).toHaveValue('ops-ticket-4712');
  await api.dispose();
});

test('givenReasonOver160Characters_whenReplaying_thenErrorSummaryFocusedAndNoReplay', async ({ page }, testInfo) => {
  test.slow();
  // Given: a dead-lettered delivery; the field stops typing at 160, so a longer value is set directly
  const setup = await projectWithKey(page, userFor(testInfo, 'replayOwner'), 'Long reason');
  const api = await machineApi(setup.apiKey);
  const { deliveryId } = await deadLetteredDelivery(api);
  await openDelivery(page, setup.projectId, deliveryId);
  const reason = page.getByLabel('Reason (optional)');
  await expect(reason).toHaveAttribute('maxlength', '160');
  const long = 'r'.repeat(161);
  await reason.evaluate((input: HTMLInputElement, value: string) => {
    input.value = value;
  }, long);

  // When
  await page.getByRole('button', { name: 'Replay delivery' }).click();
  await page.getByRole('dialog').getByRole('button', { name: 'Replay delivery' }).click();

  // Then: the error summary takes focus and links to the field, which keeps the text; no new cycle
  const summary = page.locator('main [tabindex="-1"]', { hasText: 'There is a problem' });
  await expect(summary).toBeFocused();
  await expect(summary.getByRole('link')).toHaveAttribute('href', '#replay-reason');
  await expect(reason).toHaveAttribute('aria-invalid', 'true');
  await expect(reason).toHaveValue(long);
  expect(await cycleCount(api, deliveryId)).toBe(1);
  await api.dispose();
});

test('givenDeliveredDelivery_whenOpened_thenNoReplayButton', async ({ page }, testInfo) => {
  test.slow();
  // Given: a delivery the receiver accepted (200)
  const setup = await projectWithKey(page, userFor(testInfo, 'replayOwner'), 'Delivered journey');
  const api = await machineApi(setup.apiKey);
  await endpointViaApi(api, `${receiver()}/hook/ok`, ['order.paid']);
  const eventId = await eventViaApi(api, 'order.paid', '{"orderId":"88412"}');
  const [deliveryId = ''] = await deliveriesOf(api, eventId, 'DELIVERED');

  // When
  await openDelivery(page, setup.projectId, deliveryId);

  // Then: delivered in one attempt, and no replay control for an owner either
  await expect(page.getByRole('main').getByText('Delivered', { exact: true }).first()).toBeVisible();
  await expect(page.getByRole('table', { name: 'Attempts' }).getByRole('row', { name: /^1\b/ })).toContainText('Succeeded');
  await expect(page.getByRole('button', { name: 'Replay delivery' })).toHaveCount(0);
  await expect(page.getByLabel('Reason (optional)')).toHaveCount(0);
  await expect(page.getByRole('heading', { name: 'Replay' })).toHaveCount(0);
  await api.dispose();
});

test('givenViewer_whenOpeningDelivery_thenNoReplayButton', async ({ page, browser }, testInfo) => {
  test.slow();
  // Given: a dead-lettered delivery, and a viewer of the organization
  const viewer = userFor(testInfo, 'deliveriesViewer');
  const setup = await projectWithKey(page, userFor(testInfo, 'deliveriesViewerOwner'), 'Viewer deliveries');
  const api = await machineApi(setup.apiKey);
  const { endpointId, deliveryId } = await deadLetteredDelivery(api);
  const acceptUrl = await invite(page, setup.organizationId, viewer.email, 'Viewer');
  const viewerContext = await newPersonContext(browser);
  const viewerPage = await viewerContext.newPage();
  await acceptInvitation(viewerPage, acceptUrl, viewer);

  // When
  await openDelivery(viewerPage, setup.projectId, deliveryId);

  // Then: the dead letter and its attempts, without a replay control
  await expect(viewerPage.getByRole('main').getByText('Dead-lettered', { exact: true }).first()).toBeVisible();
  await expect(viewerPage.getByRole('table', { name: 'Attempts' })).toBeVisible();
  await expect(viewerPage.getByRole('button', { name: 'Replay delivery' })).toHaveCount(0);
  await expect(viewerPage.getByLabel('Reason (optional)')).toHaveCount(0);
  // and the endpoint pages without any control: no creation, details as text, no change
  await viewerPage.goto(`/projects/${setup.projectId}/endpoints`);
  await expect(viewerPage.getByRole('button', { name: 'New endpoint' })).toHaveCount(0);
  await viewerPage.goto(`/projects/${setup.projectId}/endpoints/${endpointId}`);
  await expect(viewerPage.getByRole('heading', { level: 2, name: 'Details' })).toBeVisible();
  for (const name of ['Save changes', 'Subscribe', 'Disable endpoint', 'Rotate signing secret', 'Delete endpoint']) {
    await expect(viewerPage.getByRole('button', { name })).toHaveCount(0);
  }
  await expect(viewerPage.getByLabel('Endpoint URL')).toHaveCount(0);
  await api.dispose();
  await viewerContext.close();
});

// ==================== KEYSET PAGING (H.1) ====================

test('givenFiftyDeliveries_whenPaging_thenEachShownOnceInOrder', async ({ page }, testInfo) => {
  test.slow();
  // Given: fifty deliveries of one endpoint, in the backend's order (newest first)
  const setup = await projectWithKey(page, userFor(testInfo, 'deliveriesPagingOwner'), 'Delivery paging');
  const api = await machineApi(setup.apiKey);
  await endpointViaApi(api, `${receiver()}/hook/ok`, ['order.created']);
  for (let index = 0; index < 50; index += 1) {
    await eventViaApi(api, 'order.created', `{"n":${index}}`);
  }
  let expected: string[] = [];
  await expect
    .poll(
      async () => {
        const answer = (await (await api.get('/v1/deliveries?limit=100')).json()) as { deliveries: { id: string }[] };
        expected = answer.deliveries.map((delivery) => delivery.id);
        return expected.length;
      },
      { timeout: 90_000, intervals: [500, 1_000, 2_000] },
    )
    .toBe(50);
  const path = `/projects/${setup.projectId}/deliveries`;
  const pageIds = async (): Promise<string[]> =>
    page
      .getByRole('table', { name: 'Deliveries, newest first' })
      .locator('tbody th a')
      .evaluateAll((links) => links.map((link) => (link.getAttribute('href') ?? '').split('/').at(-1) ?? ''));

  // When: the three keyset pages of 20, by "Next page"
  await page.goto(path);
  const shown: string[] = [];
  const pager = page.getByRole('navigation', { name: 'Pagination' });
  for (const size of [20, 20, 10]) {
    await expect(page.getByRole('table', { name: 'Deliveries, newest first' }).locator('tbody tr')).toHaveCount(size);
    await expect(pager).toContainText(`Showing ${size} deliveries`);
    shown.push(...(await pageIds()));
    if (shown.length < 50) {
      const next = pager.getByRole('link', { name: 'Next page' });
      const href = (await next.getAttribute('href')) ?? '';
      expect(new URL(href, DASHBOARD).searchParams.get('limit')).toBe('20');
      // by keyboard; the link returns the view to the list (#delivery-list)
      expect(href.endsWith('#delivery-list')).toBe(true);
      await next.focus();
      await page.keyboard.press('Enter');
      await page.waitForURL(`${DASHBOARD}${href}`);
      await expect(page.locator('#delivery-list')).toBeInViewport();
    }
  }

  // Then: each delivery once, in the backend's order; the last page has no "Next page" but "First page"
  expect(shown).toEqual(expected);
  await expect(pager.getByRole('link', { name: 'Next page' })).toHaveCount(0);
  await expect(pager.getByRole('link', { name: 'First page' })).toHaveAttribute('href', `${path}?limit=20#delivery-list`);

  // and a broken page link (a limit out of range, a malformed or 129-character cursor) offers the
  // first page of the same filters instead of an error summary that points at no field
  for (const broken of ['limit=500', 'limit=20&cursor=%25%25%25', `limit=20&cursor=${'a'.repeat(129)}`]) {
    await page.goto(`${path}?status=DELIVERED&${broken}`);
    await expect(page.getByRole('heading', { level: 2, name: 'This page link is no longer valid' })).toBeVisible();
    await expect(page.getByRole('link', { name: 'First page' })).toHaveAttribute('href', `${path}?limit=20&status=DELIVERED`);
    await expect(page.getByText('There is a problem')).toHaveCount(0);
  }
  await api.dispose();
});
