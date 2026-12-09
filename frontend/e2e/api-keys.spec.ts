import { randomBytes } from 'node:crypto';

import { expect, request as playwrightRequest, test } from '@playwright/test';
import type { BrowserContext, Page, Request, Response } from '@playwright/test';

import {
  acceptInvitation,
  createApiKey,
  createOrganization,
  createProject,
  DASHBOARD,
  expectNoPageScroll,
  expectNoSeriousAxeViolations,
  invite,
  keyForm,
  keyFormToggle,
  newPersonContext,
  oneTimeSecret,
  openKeyForm,
  postEvent,
  PROJECT_URL,
  recordCspViolations,
  signIn,
  uniqueName,
  userFor,
} from './support.ts';

/**
 * Projects and API keys end to end (docs/FRONTEND_PLAN.md F.5 J and M): a developer's key shown
 * once and accepted by the machine API, in exactly one HTTP response of the browser's network log;
 * nothing of it after a reload; a revoked key refused at once; a viewer without create or revoke
 * controls whose crafted Server Action gets the backend's 403; the project and key forms' field
 * errors; and axe on every page of the step.
 */

const STORE_NOW = 'Store this key now; it cannot be shown again.';
const PERMISSION_DENIED = 'You do not have permission. Your role does not allow this action.';
const SECRET_PATTERN = /^hr_live_([A-Za-z0-9]{12})_[A-Za-z0-9_-]{43}$/;
/** The secret part of a key: its last 43 base64url characters, which may themselves hold "_". */
const SECRET_TAIL_LENGTH = 43;

/** A response of the browser's network log with its body and headers, read as soon as it arrived. */
interface LoggedResponse {
  readonly url: string;
  readonly method: string;
  readonly status: number;
  readonly cacheControl: string | undefined;
  readonly isServerAction: boolean;
  /** Null when the browser kept no body (a redirect, 204, or a body the browser could not give). */
  readonly body: string | null;
  /** Every header as "name: value" lines, Set-Cookie included (`allHeaders`); null when unreadable. */
  readonly headers: string | null;
}

/** A request of the browser's network log: what the browser sent. */
interface LoggedRequest {
  readonly url: string;
  readonly postData: string;
  /** Every header as "name: value" lines, Cookie included (`allHeaders`; `headers` omits it); null when unreadable. */
  readonly headers: string | null;
  /** A Server Action request that failed: its answer, which could carry a secret, never arrived. */
  readonly failedServerAction: boolean;
}

interface NetworkLog {
  /**
   * Waits until no request of the context is in flight (each finished or failed, so every body has
   * arrived), then for every read so far. Call it before a navigation, after which the browser may
   * discard a body that was still streaming (a Server Action's answer) or abort a request whose
   * answer has not arrived yet. A request the page starts in the very moment of the call may not
   * be known yet; in this journey each call follows an assertion on the page's settled state.
   */
  readonly settled: () => Promise<{ readonly responses: LoggedResponse[]; readonly requests: LoggedRequest[] }>;
}

function headerLines(headers: Record<string, string>): string {
  return Object.entries(headers)
    .map(([name, value]) => `${name}: ${value}`)
    .join('\n');
}

/** Logs every request and response of a browser context; bodies and headers are read at once. */
function networkLog(context: BrowserContext): NetworkLog {
  const pending: Promise<LoggedResponse>[] = [];
  const requests: Request[] = [];
  const inFlight = new Set<Request>();
  const failed = new Set<Request>();
  context.on('request', (request) => {
    requests.push(request);
    inFlight.add(request);
  });
  context.on('requestfinished', (request) => inFlight.delete(request));
  context.on('requestfailed', (request) => {
    inFlight.delete(request);
    failed.add(request);
  });
  context.on('response', (response: Response) => {
    const request = response.request();
    pending.push(
      Promise.all([
        response.body().then(
          (body): string | null => body.toString('latin1'),
          (): string | null => null,
        ),
        response.allHeaders().then(headerLines, (): string | null => null),
      ]).then(([body, headers]) => ({
        url: response.url(),
        method: request.method(),
        status: response.status(),
        cacheControl: response.headers()['cache-control'],
        isServerAction: request.headers()['next-action'] !== undefined,
        body,
        headers,
      })),
    );
  });
  return {
    settled: async () => {
      await expect.poll(() => [...inFlight].map((request) => `${request.method()} ${request.url()}`), { message: 'requests still in flight' }).toEqual([]);
      const sent = await Promise.all(
        requests.map(async (request) => ({
          url: request.url(),
          postData: request.postData() ?? '',
          headers: await request.allHeaders().then(headerLines, (): string | null => null),
          failedServerAction: failed.has(request) && request.headers()['next-action'] !== undefined,
        })),
      );
      return { responses: await Promise.all(pending), requests: sent };
    },
  };
}

/**
 * Where `secret` travelled: the responses whose body holds it, and the responses and requests that
 * carry it anywhere else (a header such as Set-Cookie, Location or Cookie; a request URL or body). It
 * fails when anything that could hold the secret was not readable: a response body (files under
 * /_next/static/ are the image's build output, and the browser may not hand out a preloaded font's
 * body, so they cannot hold a key created at run time), the headers of a response or request, or
 * the answer of a Server Action request that failed.
 */
function secretCarriers(
  log: { readonly responses: readonly LoggedResponse[]; readonly requests: readonly LoggedRequest[] },
  secret: string,
): { readonly bodies: LoggedResponse[]; readonly elsewhere: string[] } {
  const unreadable = [
    ...log.responses
      .filter(
        (entry) =>
          entry.body === null &&
          !(entry.status >= 300 && entry.status < 400) &&
          entry.status !== 204 &&
          !new URL(entry.url).pathname.startsWith('/_next/static/'),
      )
      .map((entry) => `body of ${entry.method} ${entry.url} ${entry.status}`),
    ...log.responses.filter((entry) => entry.headers === null).map((entry) => `headers of ${entry.method} ${entry.url} ${entry.status}`),
    ...log.requests.filter((entry) => entry.headers === null).map((entry) => `headers of the request ${entry.url}`),
    ...log.requests.filter((entry) => entry.failedServerAction).map((entry) => `answer of the failed Server Action request ${entry.url}`),
  ];
  expect(unreadable, 'parts of the network log that could not be read').toEqual([]);
  return {
    bodies: log.responses.filter((entry) => entry.body?.includes(secret) === true),
    elsewhere: [
      ...log.responses.filter((entry) => entry.headers?.includes(secret) === true).map((entry) => `response headers of ${entry.method} ${entry.url}`),
      ...log.requests
        .filter((entry) => entry.url.includes(secret) || entry.postData.includes(secret) || entry.headers?.includes(secret) === true)
        .map((entry) => `request ${entry.url}`),
    ],
  };
}

async function openApiKeys(page: Page, projectId: string): Promise<void> {
  await page.goto(`/projects/${projectId}/api-keys`);
  await expect(page.getByRole('heading', { level: 1, name: 'API keys' })).toBeVisible();
}

// ==================== CREATING A KEY ====================

test('givenDeveloper_whenCreatingApiKey_thenSecretShownOnceAndWorksAgainstMachineApi', async ({ page, browser }, testInfo) => {
  // Given: an owner's project, and a developer of its organization signed in in another browser
  const owner = userFor(testInfo, 'keysOwner');
  const developer = userFor(testInfo, 'developer');
  await signIn(page, owner);
  const organizationId = await createOrganization(page, uniqueName('Keys journey'));
  const projectId = await createProject(page, organizationId, `checkout-${randomBytes(2).toString('hex')}`, 'Production');
  const acceptUrl = await invite(page, organizationId, developer.email, 'Developer');
  const developerContext = await newPersonContext(browser);
  const developerPage = await developerContext.newPage();
  const violations = await recordCspViolations(developerPage);
  await acceptInvitation(developerPage, acceptUrl, developer);
  const log = networkLog(developerContext);

  // When: the developer creates a key on the project's API keys page
  await openApiKeys(developerPage, projectId);
  const secret = await createApiKey(developerPage, 'orders service');

  // Then: the secret, once, with the warning and the copy button; the list shows its prefix only
  const prefix = SECRET_PATTERN.exec(secret)?.[1];
  expect(prefix).toBeDefined();
  // the warning takes focus (the submit button was disabled while pending)
  await expect(developerPage.getByText(STORE_NOW)).toBeFocused();
  await expect(developerPage.getByText(secret, { exact: true })).toHaveCount(1);
  await expect(developerPage.getByRole('button', { name: 'Copy', exact: true })).toBeVisible();
  await expect(developerPage.getByText('Send it in the X-Api-Key header of the machine API.', { exact: true })).toBeVisible();
  // only a short line is announced; the key is in no live region, so no screen reader reads it out
  await expect(developerPage.getByRole('status').filter({ hasText: 'API key "orders service" created.' })).toHaveCount(1);
  await expect(developerPage.getByRole('status').filter({ hasText: secret })).toHaveCount(0);
  await expect(developerPage.getByRole('alert').filter({ hasText: secret })).toHaveCount(0);
  await expect(developerPage.locator('[aria-live]').filter({ hasText: secret })).toHaveCount(0);
  const row = developerPage.getByRole('table', { name: 'API keys' }).getByRole('row', { name: /orders service/ });
  await expect(row).toContainText(`hr_live_${prefix}_…`);
  await expect(row).toContainText(developer.email);
  await expect(row).toContainText('Never');
  await expect(row).toContainText('Active');
  expect(await row.textContent()).not.toContain(secret);

  // and the machine API accepts it: 202, a new event
  const api = await playwrightRequest.newContext({ ignoreHTTPSErrors: true });
  const accepted = await postEvent(api, secret);
  expect(accepted.status()).toBe(202);
  expect(accepted.headers()['idempotent-replayed']).toBe('false');

  // and a second key from the same form: the first secret never travels back to the server
  const second = await createApiKey(developerPage, 'billing job');
  expect(second).not.toBe(secret);
  await expect(developerPage.getByText(STORE_NOW)).toBeFocused();
  await expect(developerPage.getByText(secret, { exact: true })).toHaveCount(0);
  await log.settled();
  await developerPage.reload();
  await expect(developerPage.getByRole('table', { name: 'API keys' }).getByRole('row')).toHaveCount(3);

  // and the network log: each secret in exactly one HTTP response, the body of the Server Action's,
  // never stored; in no header of any response or request (Set-Cookie, Location, Cookie), and in no
  // request URL or body
  const network = await log.settled();
  for (const value of [secret, second]) {
    const carriers = secretCarriers(network, value);
    expect(carriers.bodies.map((entry) => [entry.method, new URL(entry.url).pathname, entry.isServerAction, entry.status])).toEqual([
      ['POST', `/projects/${projectId}/api-keys`, true, 200],
    ]);
    expect((carriers.bodies[0]?.cacheControl ?? '').split(',').map((directive) => directive.trim())).toContain('no-store');
    expect(carriers.elsewhere).toEqual([]);
  }
  const storage = await developerPage.evaluate(() => JSON.stringify([Object.entries(localStorage), Object.entries(sessionStorage), document.cookie]));
  expect(storage).not.toContain(secret);
  expect(violations).toEqual([]);
  await api.dispose();
  await developerContext.close();
});

test('givenCreatedKey_whenPageReloaded_thenSecretNotShownAgain', async ({ page }, testInfo) => {
  // Given: a key just created, its secret on the page
  const owner = userFor(testInfo, 'keysOwner');
  await signIn(page, owner);
  const organizationId = await createOrganization(page, uniqueName('Reload journey'));
  const projectId = await createProject(page, organizationId, 'ledger-sync', 'Staging');
  await openApiKeys(page, projectId);
  const secret = await createApiKey(page, 'nightly export');
  const tail = secret.slice(-SECRET_TAIL_LENGTH);
  expect(tail).toHaveLength(SECRET_TAIL_LENGTH);

  // When: the page is reloaded
  await page.reload();
  await expect(page.getByRole('heading', { level: 1, name: 'API keys' })).toBeVisible();

  // Then: no secret and no warning, only the public prefix in the list
  await expect(oneTimeSecret(page)).toHaveCount(0);
  await expect(page.getByText(STORE_NOW)).toHaveCount(0);
  expect(await page.content()).not.toContain(tail);
  await expect(page.getByRole('row', { name: /nightly export/ })).toContainText(/hr_live_[A-Za-z0-9]{12}_…/);
  // and neither after leaving the page and coming back, by a link or the browser's Back
  await page.getByRole('navigation', { name: 'Main' }).getByRole('link', { name: 'Overview' }).first().click();
  await page.waitForURL(/\/organizations\/[0-9a-f-]{36}$/);
  await page.goBack();
  await page.waitForURL(`${DASHBOARD}/projects/${projectId}/api-keys`);
  await expect(page.getByRole('row', { name: /nightly export/ })).toBeVisible();
  await expect(oneTimeSecret(page)).toHaveCount(0);
  expect(await page.content()).not.toContain(tail);
});

// ==================== REVOKING A KEY ====================

test('givenRevokedKey_whenUsedAgainstMachineApi_then401', async ({ page }, testInfo) => {
  // Given: a key that the machine API accepts
  const owner = userFor(testInfo, 'revoker');
  await signIn(page, owner);
  const organizationId = await createOrganization(page, uniqueName('Revoke journey'));
  const projectId = await createProject(page, organizationId, 'payments', 'Development');
  await openApiKeys(page, projectId);
  const secret = await createApiKey(page, 'billing job');
  const api = await playwrightRequest.newContext({ ignoreHTTPSErrors: true });
  expect((await postEvent(api, secret)).status()).toBe(202);
  // Done removes its own button: focus moves to the message that replaces the panel
  await page.getByRole('button', { name: 'Done' }).click();
  const createdMessage = page.getByRole('status').filter({ hasText: 'API key "billing job" created. The key is no longer shown.' });
  await expect(createdMessage).toBeFocused();

  // When: it is revoked through the confirmation dialog
  await page.getByRole('button', { name: 'Revoke billing job' }).click();
  const dialog = page.getByRole('dialog', { name: 'Revoke API key "billing job"?' });
  await expect(dialog).toBeVisible();
  await expect(dialog.getByRole('button', { name: 'Cancel' })).toBeFocused();
  await expect(dialog).toContainText(
    'Requests that use this key are refused from the next request on. This cannot be undone; create a new key if a service still needs access.',
  );
  await dialog.getByRole('button', { name: 'Revoke key' }).click();

  // Then: the page says so, in place of the creation's message (a result lasts until the next
  // action), the active list no longer has it, the machine API refuses it at once
  const revokedMessage = page.getByRole('status').filter({ hasText: 'API key "billing job" revoked.' });
  await expect(revokedMessage).toBeFocused();
  await expect(createdMessage).toHaveCount(0);
  await expect(dialog).toHaveCount(0);
  await expect(page.getByRole('heading', { level: 2, name: 'No API keys yet' })).toBeVisible();
  const refused = await postEvent(api, secret);
  expect(refused.status()).toBe(401);
  // and the next creation ends the revocation's message
  await createApiKey(page, 'ledger export');
  await expect(revokedMessage).toHaveCount(0);
  // and "Show revoked keys" lists it as revoked by the owner, without a Revoke control
  await page.getByRole('link', { name: 'Show revoked keys' }).click();
  await page.waitForURL(/includeRevoked=true/);
  const row = page.getByRole('row', { name: /billing job/ });
  await expect(row).toContainText('Revoked');
  await expect(row).toContainText(`by ${owner.email}`);
  await expect(row.getByRole('button')).toHaveCount(0);
  await api.dispose();
});

// ==================== ROLES ====================

test('givenViewer_whenOpeningApiKeys_thenNoCreateOrRevokeControls', async ({ page, browser }, testInfo) => {
  // Given: an owner's project with one key, and a viewer of the organization
  const owner = userFor(testInfo, 'keysViewerOwner');
  const viewer = userFor(testInfo, 'keysViewer');
  await signIn(page, owner);
  const organizationId = await createOrganization(page, uniqueName('Viewer keys journey'));
  const projectId = await createProject(page, organizationId, 'checkout-api', 'Production');
  await openApiKeys(page, projectId);
  await createApiKey(page, 'orders service');
  const acceptUrl = await invite(page, organizationId, viewer.email, 'Viewer');
  const viewerContext = await newPersonContext(browser);
  const viewerPage = await viewerContext.newPage();
  await acceptInvitation(viewerPage, acceptUrl, viewer);

  // When
  await openApiKeys(viewerPage, projectId);

  // Then: the key's metadata, but no Create key, no form and no Revoke; no project Settings item
  await expect(viewerPage.getByRole('row', { name: /orders service/ })).toContainText(owner.email);
  await expect(viewerPage.getByRole('button', { name: /Create/ })).toHaveCount(0);
  await expect(keyFormToggle(viewerPage)).toHaveCount(0);
  await expect(viewerPage.getByLabel('Key name')).toHaveCount(0);
  await expect(viewerPage.getByRole('button', { name: /^Revoke/ })).toHaveCount(0);
  const navigation = viewerPage.getByRole('navigation', { name: 'Main' });
  await expect(navigation.getByRole('link', { name: 'API keys' })).toHaveAttribute('aria-current', 'page');
  await expect(navigation.getByRole('link', { name: 'Settings' })).toHaveCount(0);
  await viewerPage.goto(`/projects/${projectId}/settings`);
  await expect(viewerPage.getByRole('heading', { level: 1, name: 'You do not have permission' })).toBeVisible();
  await viewerPage.goto(`/organizations/${organizationId}`);
  await expect(viewerPage.getByRole('link', { name: 'New project' })).toHaveCount(0);

  // and a crafted call of the creation action with the viewer's session gets the backend's 403:
  // the owner's browser captures the action's real request without sending it
  let captured: { actionId: string; contentType: string; routerStateTree: string | undefined; body: Buffer } | undefined;
  const keysPath = `/projects/${projectId}/api-keys`;
  await page.route(`${DASHBOARD}${keysPath}`, async (route) => {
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
  await openApiKeys(page, projectId);
  await openKeyForm(page);
  await page.getByLabel('Key name').fill('crafted by a viewer');
  await keyForm(page).getByRole('button', { name: 'Create key' }).click();
  await expect.poll(() => captured !== undefined).toBe(true);
  await page.unroute(`${DASHBOARD}${keysPath}`);
  const action = captured as NonNullable<typeof captured>;
  const viewerRequest = await playwrightRequest.newContext({ baseURL: DASHBOARD, ignoreHTTPSErrors: true, storageState: await viewerContext.storageState() });
  const response = await viewerRequest.post(keysPath, {
    headers: {
      Origin: DASHBOARD,
      'Next-Action': action.actionId,
      'Content-Type': action.contentType,
      Accept: 'text/x-component',
      ...(action.routerStateTree === undefined ? {} : { 'Next-Router-State-Tree': action.routerStateTree }),
    },
    data: action.body,
    maxRedirects: 0,
  });
  expect(response.status()).toBe(200);
  const answer = await response.text();
  expect(answer).toContain(PERMISSION_DENIED);
  expect(answer).not.toMatch(/hr_live_[A-Za-z0-9]{12}_[A-Za-z0-9_-]{43}/);
  await openApiKeys(page, projectId);
  await expect(page.getByRole('table', { name: 'API keys' }).getByRole('row')).toHaveCount(2);
  await expect(page.getByRole('row', { name: /crafted by a viewer/ })).toHaveCount(0);
  await viewerRequest.dispose();
  await viewerContext.close();
});

// ==================== FORM VALIDATION ====================

test('givenProjectFormWithoutEnvironment_whenSubmitted_thenFieldError', async ({ page }, testInfo) => {
  // Given: the new project form, whose environment select preselects nothing
  const owner = userFor(testInfo, 'projectOwner');
  await signIn(page, owner);
  const organizationId = await createOrganization(page, uniqueName('Project form journey'));
  await page.getByRole('link', { name: 'New project' }).click();
  await page.waitForURL(`${DASHBOARD}/organizations/${organizationId}/projects/new`);
  const environment = page.getByLabel('Environment');
  await expect(environment).toHaveValue('');
  await expect(environment.locator('option:checked')).toHaveText('Choose an environment');
  await page.getByLabel('Project name').fill('checkout-api');

  // When
  await page.getByRole('button', { name: 'Create project' }).click();

  // Then: the error summary takes focus, the select carries the error; nothing was created
  await expect(page.locator('main [tabindex="-1"]', { hasText: 'There is a problem' })).toBeFocused();
  await expect(page.getByRole('link', { name: 'Choose an environment.' })).toBeVisible();
  await expect(environment).toHaveAttribute('aria-invalid', 'true');
  await expect(environment).toHaveAccessibleDescription(/It cannot be changed later\. Error: Choose an environment\./);
  await expect(page.getByLabel('Project name')).toHaveValue('checkout-api');
  expect(page.url()).toBe(`${DASHBOARD}/organizations/${organizationId}/projects/new`);
  // and a refused submission keeps the chosen environment (React resets the form after an action),
  // so correcting only the name is enough
  await environment.selectOption({ label: 'Production' });
  await page.getByLabel('Project name').fill('');
  await page.getByRole('button', { name: 'Create project' }).click();
  await expect(page.getByRole('link', { name: 'Enter a project name.' })).toBeVisible();
  await expect(environment).toHaveValue('production');
  // and once both are valid the project exists; the same name and environment again is the backend's 409
  await page.getByLabel('Project name').fill('checkout-api');
  await page.getByRole('button', { name: 'Create project' }).click();
  await page.waitForURL(PROJECT_URL);
  await expect(page.getByRole('heading', { level: 1, name: 'checkout-api' })).toBeVisible();
  await expect(page.getByRole('main').getByText('Production', { exact: true })).toBeVisible();
  await page.goto(`/organizations/${organizationId}/projects/new`);
  await page.getByLabel('Project name').fill('checkout-api');
  await page.getByLabel('Environment').selectOption({ label: 'Production' });
  await page.getByRole('button', { name: 'Create project' }).click();
  await expect(page.locator('main [tabindex="-1"]', { hasText: 'A project with this name and environment already exists' })).toBeFocused();
  await expect(page.getByLabel('Project name')).toHaveValue('checkout-api');
  await expect(page.getByLabel('Environment')).toHaveValue('production');
  await page.goto(`/organizations/${organizationId}`);
  const projects = page.getByRole('table', { name: 'Projects' });
  await expect(projects.getByRole('row', { name: /checkout-api/ })).toContainText('Production');
});

test('givenApiKeyNameOver80Characters_whenSubmitted_thenFieldError', async ({ page }, testInfo) => {
  // Given: the key form of a project without keys
  const owner = userFor(testInfo, 'projectOwner');
  await signIn(page, owner);
  const organizationId = await createOrganization(page, uniqueName('Key form journey'));
  const projectId = await createProject(page, organizationId, 'webhooks', 'Development');
  await openApiKeys(page, projectId);
  await openKeyForm(page);

  // When: a name of 81 characters (the field has no maxlength; the server validates)
  await page.getByLabel('Key name').fill('k'.repeat(81));
  await keyForm(page).getByRole('button', { name: 'Create key' }).click();

  // Then: the field error, focus on the summary, no key and no secret
  await expect(page.locator('main [tabindex="-1"]', { hasText: 'There is a problem' })).toBeFocused();
  await expect(page.getByLabel('Key name')).toHaveAttribute('aria-invalid', 'true');
  await expect(page.getByLabel('Key name')).toHaveAccessibleDescription(/Error: Use at most 80 characters\./);
  await expect(page.getByLabel('Key name')).toHaveValue('k'.repeat(81));
  await expect(oneTimeSecret(page)).toHaveCount(0);
  await expect(page.getByRole('heading', { level: 2, name: 'No API keys yet' })).toBeVisible();
});

// ==================== ACCESSIBILITY ====================

test('givenProjectAndApiKeyPages_whenScannedWithAxe_thenNoSeriousOrCriticalViolations', async ({ page }, testInfo) => {
  test.slow();
  // Given
  const owner = userFor(testInfo, 'keysAuditor');
  const violations = await recordCspViolations(page);
  await signIn(page, owner);
  const organizationId = await createOrganization(page, uniqueName('Keys accessibility'));
  // Playwright 1.65.2's Firefox crashes its content process when a complete axe-core scan and typing
  // into a form field meet in one document (F.4, e2e/organizations.spec.ts); here it also crashed on
  // the scan after the key form opened and focused its field (2026-12-09). Every page is scanned in
  // a fresh document in both browsers; the states with a focused or typed field in the same document
  // are scanned in Chromium only, and their behaviour is still checked in both.
  const scanTypedForms = testInfo.project.name !== 'firefox';
  // The scans measure the final colours: with motion allowed, a button that turns from its pending
  // grey back to indigo is mid-transition (120 ms) right after the action returns.
  await page.emulateMedia({ reducedMotion: 'reduce' });

  // When / Then: the overview without projects, the creation form and its error summary
  await expectNoSeriousAxeViolations(page, testInfo, 'overview, no projects');
  await page.goto(`/organizations/${organizationId}/projects/new`);
  await expectNoSeriousAxeViolations(page, testInfo, 'new project');
  await page.reload();
  await page.getByLabel('Project name').fill('a'.repeat(121));
  await page.getByRole('button', { name: 'Create project' }).click();
  await expect(page.locator('main [tabindex="-1"]', { hasText: 'There is a problem' })).toBeFocused();
  if (scanTypedForms) {
    await expectNoSeriousAxeViolations(page, testInfo, 'new project with an error summary');
  }
  const projectId = await createProject(page, organizationId, 'checkout-api', 'Production');
  await page.reload();
  await expectNoSeriousAxeViolations(page, testInfo, 'project overview');
  await page.goto(`/projects/${projectId}/settings`);
  await expectNoSeriousAxeViolations(page, testInfo, 'project settings');
  await page.goto(`/projects/${projectId}/api-keys`);
  await expectNoSeriousAxeViolations(page, testInfo, 'API keys, empty');
  await openKeyForm(page);
  if (scanTypedForms) {
    await expectNoSeriousAxeViolations(page, testInfo, 'API keys with the form open');
  }
  const secret = await createApiKey(page, 'orders service');
  await expect(keyForm(page).getByRole('button', { name: 'Create key' })).toBeEnabled();
  if (scanTypedForms) {
    await expectNoSeriousAxeViolations(page, testInfo, 'API keys with the one-time secret');
  }
  await page.getByRole('button', { name: 'Done' }).click();
  await expect(page.getByText(secret)).toHaveCount(0);
  await page.reload();
  await expectNoSeriousAxeViolations(page, testInfo, 'API keys, one key');
  await page.getByRole('button', { name: 'Revoke orders service' }).click();
  await expect(page.getByRole('dialog').getByRole('button', { name: 'Cancel' })).toBeFocused();
  await expectNoSeriousAxeViolations(page, testInfo, 'revoke dialog');
  await page.getByRole('dialog').getByRole('button', { name: 'Revoke key' }).click();
  await expect(page.getByRole('status').filter({ hasText: 'API key "orders service" revoked.' })).toBeFocused();
  await page.goto(`/projects/${projectId}/api-keys?limit=50&includeRevoked=true`);
  await expectNoSeriousAxeViolations(page, testInfo, 'API keys with a revoked key');
  await page.goto(`/organizations/${organizationId}`);
  await expectNoSeriousAxeViolations(page, testInfo, 'overview with a project');
  await page.setViewportSize({ width: 375, height: 800 });
  await page.goto(`/projects/${projectId}/api-keys`);
  await page.getByRole('button', { name: 'Open navigation' }).click();
  const drawer = page.getByRole('dialog', { name: 'Navigation' });
  await expect(drawer.getByRole('button', { name: 'Close navigation' })).toBeFocused();
  await expect(drawer.getByRole('list', { name: 'checkout-api Production' }).getByRole('link', { name: 'API keys' })).toHaveAttribute('aria-current', 'page');
  await expectNoSeriousAxeViolations(page, testInfo, 'drawer at 375 px on a project page');
  await page.keyboard.press('Escape');
  await expect(page.getByRole('button', { name: 'Open navigation' })).toBeFocused();
  expect(violations).toEqual([]);
});

// ==================== REFLOW ====================

test('givenLongUnbrokenNames_whenProjectAndKeyPagesOpenedAt320_thenNoPageLevelHorizontalScroll', async ({ page }, testInfo) => {
  // Given: a project and a key whose names have no break opportunity (120 and 80 characters)
  const projectName = `checkout${'x'.repeat(112)}`;
  const keyName = `orders${'k'.repeat(74)}`;
  await signIn(page, userFor(testInfo, 'keysNarrowOwner'));
  const organizationId = await createOrganization(page, uniqueName('Keys reflow'));
  const projectId = await createProject(page, organizationId, projectName, 'Production');
  await page.setViewportSize({ width: 320, height: 640 });

  // When / Then: the project's overview and settings (the name in the breadcrumb and the heading)
  await page.goto(`/projects/${projectId}`);
  await expect(page.getByRole('heading', { level: 1, name: projectName })).toBeVisible();
  await expect(page.getByRole('navigation', { name: 'Breadcrumb' }).locator('[aria-current="page"]')).toHaveText(projectName);
  await expectNoPageScroll(page, 'project overview at 320 px');
  await page.goto(`/projects/${projectId}/settings`);
  await expect(page.getByRole('heading', { level: 1, name: 'Project settings' })).toBeVisible();
  await expectNoPageScroll(page, 'project settings at 320 px');
  // and the navigation drawer: the project's name ends in an ellipsis inside the drawer, in full as its title
  await page.getByRole('button', { name: 'Open navigation' }).click();
  const drawer = page.getByRole('dialog', { name: 'Navigation' });
  const sidebarName = drawer.getByRole('navigation', { name: 'Main' }).getByTitle(projectName, { exact: true });
  await expect(sidebarName).toHaveCSS('text-overflow', 'ellipsis');
  const fit = await sidebarName.evaluate((element) => ({
    truncated: element.scrollWidth > element.clientWidth,
    overhang: element.getBoundingClientRect().right - (element.closest('nav')?.getBoundingClientRect().right ?? 0),
  }));
  expect(fit.truncated, 'the name is cut short').toBe(true);
  expect(fit.overhang, 'the name ends past the navigation').toBeLessThanOrEqual(0);
  await expectNoPageScroll(page, 'the navigation drawer at 320 px');
  await page.keyboard.press('Escape');
  await expect(drawer).toHaveCount(0);
  // and the one-time panel with the key's name, and the message after Done
  await openApiKeys(page, projectId);
  await expectNoPageScroll(page, 'API keys at 320 px');
  await createApiKey(page, keyName);
  await expectNoPageScroll(page, 'the one-time key panel at 320 px');
  await page.getByRole('button', { name: 'Done' }).click();
  await expect(page.getByRole('status').filter({ hasText: 'The key is no longer shown.' })).toBeVisible();
  await expectNoPageScroll(page, 'the message after Done at 320 px');
  // and the revoke dialog, whose title names the key: wrapped inside the dialog, not clipped
  await page.getByRole('button', { name: `Revoke ${keyName}` }).click();
  const dialog = page.getByRole('dialog', { name: `Revoke API key "${keyName}"?` });
  await expect(dialog).toBeVisible();
  expect(await dialog.evaluate((element) => element.scrollWidth - element.clientWidth), 'the dialog scrolls sideways').toBeLessThanOrEqual(0);
  await expectNoPageScroll(page, 'the revoke dialog at 320 px');
  await page.keyboard.press('Escape');
  await expect(dialog).toHaveCount(0);
});
