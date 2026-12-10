import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';

import {
  deadLetteredDelivery,
  deliveriesOf,
  endpointViaApi,
  eventViaApi,
  machineApi,
  oneTimeSigningSecret,
  openDelivery,
  projectWithKey,
  receiver,
} from './operations.ts';
import { DASHBOARD, expectNoPageScroll, expectNoSeriousAxeViolations, recordCreatedSecret, recordCspViolations, userFor } from './support.ts';

/**
 * Accessibility and reflow of the F.6 pages (docs/FRONTEND_PLAN.md F.6 J and M.5, design G): axe on
 * every page and dialog of the step (disable, rotate, delete, replay) without a serious or critical
 * violation and without a CSP violation, and no page-level horizontal scroll at 320 CSS px with a
 * long endpoint URL and a long event type, and at 768, 1024 and 1280 px.
 */

/** The event page's data region (`JsonText`'s `pre`, `role="region"`). */
const LARGE_DATA_REGION = 'pre[role="region"][aria-label="Event data"]';

/**
 * A list's table stays near its designed width with values at the contract's maximum (F.7 UI
 * review): a cut value caps its column, so the table's region scrolls by at most a little more than
 * the designed width, the wider of the region and the table's own minimum width. Before the fix a
 * 128-character event type made its column 979 px wide and the region scrolled to 2185 px.
 */
async function expectTableWithinItsWidth(page: Page, caption: string, label: string): Promise<void> {
  const region = page.getByRole('region', { name: caption, exact: true });
  const { scroll, designed } = await region.evaluate((element) => {
    const table = element.querySelector('table');
    const minimum = table === null ? 0 : Number.parseFloat(getComputedStyle(table).minWidth) || 0;
    return { scroll: element.scrollWidth, designed: Math.max(element.clientWidth, minimum) };
  });
  expect(scroll, `the ${caption} table's width on ${label} (designed ${designed} px)`).toBeLessThanOrEqual(designed + 160);
}

/** The endpoint ID of the first row of the endpoints table. */
async function firstEndpointId(page: Page): Promise<string> {
  const href = (await page.getByRole('table', { name: 'Endpoints' }).locator('tbody th a').first().getAttribute('href')) ?? '';
  return href.split('/').at(-1) ?? '';
}

test('givenOperationsPages_whenScannedWithAxe_thenNoSeriousOrCriticalViolations', async ({ page }, testInfo) => {
  test.setTimeout(300_000);
  // Given
  const violations = await recordCspViolations(page);
  // Playwright 1.65.2's Firefox crashes its content process when complete axe-core scans meet typing
  // into a form field in one document (F.4 and F.5), and in F.6's runs also when they meet the
  // re-render of a Server Action: after axe had scanned the confirm dialog of the same document (the
  // first two runs, at the rotation and the replay), and when axe scanned the rotated secret in a
  // fresh document (the run after the F.6 review). So the form with a typed URL, the one-time secret
  // after it, the rotated secret and the delivery after a replay are scanned in Chromium only, and
  // the rotation and the replay start in a fresh document. Every page and dialog is scanned in a
  // fresh document in both browsers.
  const scanAfterAction = testInfo.project.name !== 'firefox';
  await page.emulateMedia({ reducedMotion: 'reduce' });
  const setup = await projectWithKey(page, userFor(testInfo, 'operationsAuditor'), 'Operations accessibility');
  const api = await machineApi(setup.apiKey);
  const base = `/projects/${setup.projectId}`;

  // When / Then: the overview and the endpoints page, empty
  await page.goto(base);
  await expect(page.getByRole('heading', { level: 2, name: 'Recent dead letters' })).toBeVisible();
  await expectNoSeriousAxeViolations(page, testInfo, 'project overview, no endpoints');
  await page.goto(`${base}/endpoints`);
  await expectNoSeriousAxeViolations(page, testInfo, 'endpoints, empty');
  // the creation form and the one-time signing secret
  await page.getByRole('button', { name: 'New endpoint' }).click();
  await page.getByLabel('Endpoint URL').fill(`${receiver()}/hook/ok`);
  if (scanAfterAction) {
    await expectNoSeriousAxeViolations(page, testInfo, 'endpoints with the form open');
  }
  await page.getByRole('region', { name: 'New endpoint' }).getByRole('button', { name: 'Create endpoint' }).click();
  await expect(oneTimeSigningSecret(page)).toBeVisible();
  recordCreatedSecret((await oneTimeSigningSecret(page).textContent()) ?? '');
  if (scanAfterAction) {
    await expectNoSeriousAxeViolations(page, testInfo, 'endpoints with the one-time signing secret');
  }
  await page.getByRole('button', { name: 'Done' }).click();
  await page.goto(`${base}/endpoints`);
  await expectNoSeriousAxeViolations(page, testInfo, 'endpoints, one endpoint');

  // the endpoint page, its disable and rotate dialogs and the rotated secret
  const endpointId = await firstEndpointId(page);
  await page.goto(`${base}/endpoints/${endpointId}`);
  await expectNoSeriousAxeViolations(page, testInfo, 'endpoint');
  await page.getByRole('button', { name: 'Disable endpoint' }).click();
  await expect(page.getByRole('dialog').getByRole('button', { name: 'Cancel' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'disable dialog');
  await page.keyboard.press('Escape');
  await page.getByRole('button', { name: 'Rotate signing secret' }).click();
  await expect(page.getByRole('dialog').getByRole('button', { name: 'Cancel' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'rotate dialog');
  await page.keyboard.press('Escape');
  await page.getByRole('button', { name: 'Delete endpoint' }).click();
  await expect(page.getByRole('dialog').getByRole('button', { name: 'Cancel' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'delete dialog');
  await page.goto(`${base}/endpoints/${endpointId}`);
  await page.getByRole('button', { name: 'Rotate signing secret' }).click();
  await page.getByRole('dialog').getByRole('button', { name: 'Rotate secret' }).click();
  await expect(oneTimeSigningSecret(page)).toBeVisible();
  recordCreatedSecret((await oneTimeSigningSecret(page).textContent()) ?? '');
  if (scanAfterAction) {
    await expectNoSeriousAxeViolations(page, testInfo, 'endpoint with the rotated secret');
  }
  await page.getByRole('button', { name: 'Done' }).click();

  // the deliveries, the dead letters and refused filters
  const { deliveryId, eventId } = await deadLetteredDelivery(api);
  await page.goto(`${base}/deliveries`);
  await expect(page.getByRole('table', { name: 'Deliveries, newest first' })).toBeVisible();
  await expectNoSeriousAxeViolations(page, testInfo, 'deliveries');
  await page.goto(`${base}/deliveries?limit=20&status=DEAD_LETTERED`);
  await expectNoSeriousAxeViolations(page, testInfo, 'dead letters');
  await page.goto(`${base}/deliveries?limit=20&status=gone&createdAfter=yesterday`);
  await expect(page.getByText('There is a problem')).toBeVisible();
  await expectNoSeriousAxeViolations(page, testInfo, 'deliveries with refused filters');

  // the delivery with its replay form, the replay dialog and the outcome
  await openDelivery(page, setup.projectId, deliveryId);
  await expectNoSeriousAxeViolations(page, testInfo, 'dead-lettered delivery');
  await page.getByRole('button', { name: 'Replay delivery' }).click();
  await expect(page.getByRole('dialog').getByRole('button', { name: 'Cancel' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'replay dialog');
  await openDelivery(page, setup.projectId, deliveryId);
  await page.getByRole('button', { name: 'Replay delivery' }).click();
  await page.getByRole('dialog').getByRole('button', { name: 'Replay delivery' }).click();
  await expect(page.getByRole('status').filter({ hasText: 'Replay started: cycle 1.' })).toBeFocused();
  if (scanAfterAction) {
    await expectNoSeriousAxeViolations(page, testInfo, 'delivery after a replay');
  }

  // the events, a small one and one above 64 KiB
  await page.goto(`${base}/events/${eventId}`);
  await expectNoSeriousAxeViolations(page, testInfo, 'event');
  const large = await eventViaApi(api, 'report.ready', `{"rows":"${'x'.repeat(70_000)}"}`);
  await page.goto(`${base}/events/${large}`);
  await expect(page.getByRole('button', { name: 'Show all' })).toBeVisible();
  // Firefox crashed its content process in this scan in CI (run 48387584654, a fresh document with
  // 64 KiB of text in the data region): there the region itself is left out, and the page, the note
  // and "Show all" and "Download JSON" are still scanned. Chromium scans the whole page, and the small
  // event's data region above is scanned in both browsers.
  await expectNoSeriousAxeViolations(page, testInfo, 'event above 64 KiB', testInfo.project.name === 'firefox' ? { exclude: [LARGE_DATA_REGION] } : {});

  // the overview with its panels, and the filters' disclosure at 375 px
  await page.goto(base);
  await expect(page.getByRole('table', { name: 'Recent dead letters' })).toBeVisible();
  await expectNoSeriousAxeViolations(page, testInfo, 'project overview with endpoints and a dead letter');
  // "+ Endpoint" opens the endpoints page with the creation form open and its URL focused (design E.10)
  await page.getByRole('link', { name: 'Endpoint', exact: true }).click();
  await page.waitForURL(`${DASHBOARD}${base}/endpoints?new=1`);
  await expect(page.getByLabel('Endpoint URL')).toBeFocused();
  await page.setViewportSize({ width: 375, height: 800 });
  await page.goto(`${base}/deliveries?limit=20&status=DEAD_LETTERED`);
  const toggle = page.getByRole('button', { name: 'Filters (1 active)' });
  await expect(toggle).toHaveAttribute('aria-expanded', 'false');
  await expect(page.getByLabel('Status')).toBeHidden();
  await toggle.click();
  await expect(page.getByLabel('Status')).toBeVisible();
  await expectNoSeriousAxeViolations(page, testInfo, 'deliveries with the filters open at 375 px');
  expect(violations).toEqual([]);
  await api.dispose();
});

// ==================== REFLOW ====================

test('givenLongEndpointUrlAndEventType_whenOperationsPagesOpenedAt320_thenNoPageLevelHorizontalScroll', async ({ page }, testInfo) => {
  test.slow();
  // Given: an endpoint URL and an event type at the contract's maximum (2048 and 128 characters)
  // without a break opportunity, and a dead letter of both
  const setup = await projectWithKey(page, userFor(testInfo, 'operationsNarrowOwner'), 'Operations reflow');
  const api = await machineApi(setup.apiKey);
  const prefix = `${receiver()}/hook/gone?`;
  const url = `${prefix}${'q'.repeat(2048 - prefix.length)}`;
  const eventType = `order.${'a'.repeat(128 - 'order.'.length)}`;
  const endpointId = await endpointViaApi(api, url, [eventType]);
  const eventId = await eventViaApi(api, eventType, '{"orderId":"88412"}');
  const [deliveryId = ''] = await deliveriesOf(api, eventId, 'DEAD_LETTERED');
  const base = `/projects/${setup.projectId}`;
  await page.setViewportSize({ width: 320, height: 640 });

  // When / Then: the endpoints list and the endpoint page (the URL is its title and breadcrumb)
  await page.goto(`${base}/endpoints`);
  await expectNoPageScroll(page, 'endpoints at 320 px');
  // the list cuts the URL with an ellipsis; the whole URL is the link's name and description (design F.4)
  const listed = page.getByRole('table', { name: 'Endpoints' }).getByRole('link', { name: url });
  expect(await listed.evaluate((element) => [getComputedStyle(element).textOverflow, element.scrollWidth > element.clientWidth])).toEqual(['ellipsis', true]);
  await expect(listed).toHaveAccessibleDescription(url);
  await expectTableWithinItsWidth(page, 'Endpoints', 'endpoints at 320 px');
  await page.goto(`${base}/endpoints/${endpointId}`);
  await expect(page.getByRole('heading', { level: 1, name: url })).toBeVisible();
  await expectNoPageScroll(page, 'endpoint at 320 px');
  for (const [button, title] of [
    ['Disable endpoint', `Disable the endpoint ${url}?`],
    ['Rotate signing secret', `Rotate the signing secret of ${url}?`],
    ['Delete endpoint', `Delete the endpoint ${url}?`],
  ] as const) {
    await page.getByRole('button', { name: button }).click();
    const dialog = page.getByRole('dialog', { name: title });
    await expect(dialog).toBeVisible();
    expect(await dialog.evaluate((element) => element.scrollWidth - element.clientWidth), `the ${button} dialog scrolls sideways`).toBeLessThanOrEqual(0);
    await expectNoPageScroll(page, `the ${button} dialog at 320 px`);
    await page.keyboard.press('Escape');
    await expect(dialog).toHaveCount(0);
  }
  // the deliveries with their filters, the delivery and its replay dialog, the event and the overview
  await page.goto(`${base}/deliveries`);
  await page.getByRole('button', { name: 'Filters' }).click();
  await expectNoPageScroll(page, 'deliveries with the filters open at 320 px');
  await expectTableWithinItsWidth(page, 'Deliveries, newest first', 'deliveries at 320 px');
  await page.goto(`${base}/deliveries/${deliveryId}`);
  await expectNoPageScroll(page, 'delivery at 320 px');
  await page.getByRole('button', { name: 'Replay delivery' }).click();
  await expect(page.getByRole('dialog')).toBeVisible();
  await expectNoPageScroll(page, 'the replay dialog at 320 px');
  await page.keyboard.press('Escape');
  await page.goto(`${base}/events/${eventId}`);
  await expect(page.getByRole('heading', { level: 1, name: `Event ${eventType}` })).toBeVisible();
  await expectNoPageScroll(page, 'event at 320 px');
  await page.goto(base);
  await expectNoPageScroll(page, 'project overview at 320 px');

  // and the deliveries with their filters at tablet and desktop widths: the datetime controls stay in
  // their columns, and the disclosure button exists below 768 px only (UI review U3 and U4)
  for (const width of [768, 1024, 1280]) {
    await page.setViewportSize({ width, height: 800 });
    await page.goto(`${base}/deliveries`);
    await expect(page.getByLabel('Created from')).toBeVisible();
    await expect(page.getByRole('button', { name: /^Filters/ })).toBeHidden();
    await expectNoPageScroll(page, `deliveries with the filters at ${width} px`);
    await expectTableWithinItsWidth(page, 'Deliveries, newest first', `deliveries at ${width} px`);
  }
  await page.goto(`${base}/endpoints`);
  await expectTableWithinItsWidth(page, 'Endpoints', 'endpoints at 1280 px');
  await api.dispose();
});
