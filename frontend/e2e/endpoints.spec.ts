import { randomBytes } from 'node:crypto';

import { expect, test } from '@playwright/test';

import { networkLog, secretCarriers } from './network-log.ts';
import { endpointViaApi, machineApi, oneTimeSigningSecret, projectWithKey, receiver, SIGNING_SECRET, STORE_SIGNING_SECRET } from './operations.ts';
import { expectNoElementHolds, expectSecretAbsent, expectShape } from './leak-safe.ts';
import {
  acceptInvitation,
  createOrganization,
  createProject,
  DASHBOARD,
  invite,
  newPersonContext,
  recordCreatedSecret,
  recordCspViolations,
  signIn,
  uniqueName,
  userFor,
  waitForIdleRead,
} from './support.ts';

/**
 * Endpoints end to end (docs/FRONTEND_PLAN.md F.6 J and M): a developer creates an endpoint, sees
 * its signing secret once (in exactly one HTTP response of the browser's network log, outside every
 * live region) and subscribes it; twenty-five endpoints page as two offset pages with the total.
 */

// ==================== CREATING AN ENDPOINT ====================

test('givenDeveloper_whenCreatingEndpointAndSubscribing_thenSecretShownOnceAndEndpointListed', async ({ page, browser }, testInfo) => {
  // Given: an owner's project, and a developer of its organization signed in in another browser
  const owner = userFor(testInfo, 'endpointsOwner');
  const developer = userFor(testInfo, 'endpointsDeveloper');
  await signIn(page, owner);
  const organizationId = await createOrganization(page, uniqueName('Endpoints journey'));
  const projectId = await createProject(page, organizationId, `checkout-${randomBytes(2).toString('hex')}`, 'Production');
  const acceptUrl = await invite(page, organizationId, developer.email, 'Developer');
  const developerContext = await newPersonContext(browser);
  const developerPage = await developerContext.newPage();
  const violations = await recordCspViolations(developerPage);
  await acceptInvitation(developerPage, acceptUrl, developer);
  // The organization page's idle-deadline read (F.9) answers before the log starts, so that leaving
  // the page cannot discard a body the log is waiting for.
  await waitForIdleRead(developerPage);
  const log = networkLog(developerContext);
  const url = `${receiver()}/hook/ok`;

  // When: the developer creates an endpoint on the project's endpoints page
  await developerPage.goto(`/projects/${projectId}/endpoints`);
  await expect(developerPage.getByRole('heading', { level: 1, name: 'Endpoints' })).toBeVisible();
  await expect(developerPage.getByRole('heading', { level: 2, name: 'No endpoints yet' })).toBeVisible();
  await developerPage.getByRole('button', { name: 'New endpoint' }).click();
  await expect(developerPage.getByLabel('Endpoint URL')).toBeFocused();
  await developerPage.getByLabel('Endpoint URL').fill(url);
  await developerPage.getByLabel('Description (optional)').fill('Order events');
  await developerPage.getByRole('region', { name: 'New endpoint' }).getByRole('button', { name: 'Create endpoint' }).click();

  // Then: the signing secret, once, with its warning focused and outside every live region
  await expect(oneTimeSigningSecret(developerPage)).toBeVisible();
  const secret = (await oneTimeSigningSecret(developerPage).textContent()) ?? '';
  recordCreatedSecret(secret);
  expectShape(secret, SIGNING_SECRET, 'the signing secret');
  await expect(developerPage.getByText(STORE_SIGNING_SECRET)).toBeFocused();
  await expect(developerPage.getByText(`Signing secret of ${url}`, { exact: true })).toBeVisible();
  await expect(developerPage.getByRole('status').filter({ hasText: `Endpoint ${url} created.` })).toHaveCount(1);
  await expectNoElementHolds(developerPage.getByRole('status'), secret, 'a status region');
  await expectNoElementHolds(developerPage.getByRole('alert'), secret, 'an alert region');
  await expectNoElementHolds(developerPage.locator('[aria-live]'), secret, 'a live region');
  // and the endpoint is listed: its URL as the link's text, its description and state
  const row = developerPage.getByRole('table', { name: 'Endpoints' }).getByRole('row', { name: new RegExp(url.replaceAll('.', '\\.')) });
  await expect(row).toContainText('Order events');
  await expect(row).toContainText('Enabled');
  expectSecretAbsent((await row.textContent()) ?? '', secret, 'the endpoint\'s row');
  await expect(developerPage.getByRole('navigation', { name: 'Pagination' })).toContainText('1 endpoint');
  await expect(developerPage.getByRole('navigation', { name: 'Pagination' })).toContainText('Page 1 of 1');

  // and the network log: the secret in exactly one HTTP response, the Server Action's, never
  // stored; in no header of any response or request and in no request URL or body
  const network = await log.settled();
  const carriers = secretCarriers(network, secret);
  expect(carriers.bodies.map((entry) => [entry.method, new URL(entry.url).pathname, entry.isServerAction, entry.status])).toEqual([
    ['POST', `/projects/${projectId}/endpoints`, true, 200],
  ]);
  expect((carriers.bodies[0]?.cacheControl ?? '').split(',').map((directive) => directive.trim())).toContain('no-store');
  expect(carriers.elsewhere).toEqual([]);

  // When: the developer follows "Add subscriptions" and subscribes it to an event type
  await developerPage.getByRole('link', { name: 'Add subscriptions' }).click();
  await developerPage.waitForURL(/\/endpoints\/[0-9a-f-]{36}#subscriptions$/);
  await expect(developerPage.getByRole('heading', { level: 1, name: 'Order events' })).toBeVisible();
  await developerPage.getByLabel('Event type').fill('order.created');
  await developerPage.getByRole('button', { name: 'Subscribe', exact: true }).click();

  // Then: the subscription is listed and the page says so; the secret is not on this page
  await expect(developerPage.getByRole('status').filter({ hasText: 'Subscribed to order.created.' })).toBeFocused();
  await expect(developerPage.getByRole('table', { name: 'Subscriptions' }).getByRole('row', { name: /order\.created/ })).toBeVisible();
  await expectNoElementHolds(developerPage.locator('body'), secret, 'the endpoint\'s page');
  // and neither a reload of the endpoints page nor the browser's storage shows it again
  await developerPage.goto(`/projects/${projectId}/endpoints`);
  await expect(developerPage.getByRole('table', { name: 'Endpoints' }).getByRole('row')).toHaveCount(2);
  expectSecretAbsent(await developerPage.content(), secret.slice('whsec_'.length), 'the reloaded endpoints page');
  const storage = await developerPage.evaluate(() => JSON.stringify([Object.entries(localStorage), Object.entries(sessionStorage), document.cookie]));
  expectSecretAbsent(storage, secret, 'the browser storage');
  expect(violations).toEqual([]);
  await developerContext.close();
});

// ==================== OFFSET PAGING ====================

test('givenTwentyFiveEndpoints_whenPaging_thenTwoOffsetPagesWithTotal', async ({ page }, testInfo) => {
  test.slow();
  // Given: 25 endpoints of a project, created through the machine API
  const setup = await projectWithKey(page, userFor(testInfo, 'endpointsPagingOwner'), 'Endpoint paging');
  const api = await machineApi(setup.apiKey);
  const urls = Array.from({ length: 25 }, (_, index) => `${receiver()}/hook/ok?n=${String(index + 1).padStart(2, '0')}`);
  for (const url of urls) {
    await endpointViaApi(api, url, []);
  }
  const path = `/projects/${setup.projectId}/endpoints`;
  const rowUrls = async (): Promise<string[]> =>
    page
      .getByRole('table', { name: 'Endpoints' })
      .locator('tbody th a')
      .evaluateAll((links) => links.map((link) => link.textContent ?? ''));

  // When: the first page
  await page.goto(path);

  // Then: 20 endpoints, "Page 1 of 2" from the total, no "Previous page" link
  const pager = page.getByRole('navigation', { name: 'Pagination' });
  await expect(page.getByRole('table', { name: 'Endpoints' }).locator('tbody tr')).toHaveCount(20);
  await expect(pager).toContainText('25 endpoints');
  await expect(pager).toContainText('Page 1 of 2');
  await expect(pager.getByRole('link', { name: 'Previous page' })).toHaveCount(0);
  const first = await rowUrls();

  // When: the next page, by keyboard
  await pager.getByRole('link', { name: 'Next page' }).focus();
  await page.keyboard.press('Enter');
  await page.waitForURL(`${DASHBOARD}${path}?page=1&size=20#endpoint-list`);

  // Then: the other 5, "Page 2 of 2", no "Next page" link; together each endpoint once
  await expect(page.getByRole('table', { name: 'Endpoints' }).locator('tbody tr')).toHaveCount(5);
  await expect(pager).toContainText('Page 2 of 2');
  await expect(pager.getByRole('link', { name: 'Next page' })).toHaveCount(0);
  await expect(pager.getByRole('link', { name: 'Previous page' })).toHaveAttribute('href', `${path}?page=0&size=20#endpoint-list`);
  // the view returns to the list, not to where the link was
  await expect(page.locator('#endpoint-list')).toBeInViewport();
  const second = await rowUrls();
  expect([...first, ...second].sort()).toEqual([...urls].sort());

  // and a page beyond the last links to the last page instead of an empty table
  await page.goto(`${path}?page=7&size=20`);
  await expect(page.getByRole('table', { name: 'Endpoints' })).toHaveCount(0);
  await page.getByRole('link', { name: 'Go to the last page' }).click();
  await page.waitForURL(`${DASHBOARD}${path}?page=1&size=20`);
  await expect(pager).toContainText('Page 2 of 2');
  // and an invalid page number is refused before any request
  await page.goto(`${path}?page=-1&size=20`);
  await expect(page.getByRole('heading', { level: 2, name: 'This page link is no longer valid' })).toBeVisible();
  await api.dispose();
});
