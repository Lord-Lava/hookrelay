import { expect, request as playwrightRequest, test } from '@playwright/test';

import { actionHeaders, captureAction } from './offboarding.ts';
import { expectTextPresent } from './leak-safe.ts';
import {
  acceptInvitation,
  createApiKey,
  createOrganization,
  createProject,
  DASHBOARD,
  expectNoPageScroll,
  expectNoSeriousAxeViolations,
  invite,
  newPersonContext,
  postEvent,
  recordCspViolations,
  signIn,
  uniqueName,
  userFor,
  waitForIdleRead,
} from './support.ts';

/**
 * The organization's danger zone of step F.7 (docs/FRONTEND_PLAN.md F.7 J and M): a wrong name
 * changes nothing, the exact name deactivates the organization and its API keys stop working at
 * once, and an admin, who sees no control, gets the backend's 403 for a crafted call. An owner's
 * crafted call without the confirmation field, or replayed after a rename, is refused and the
 * organization stays active (M.2; the backend's own refusal of a wrong `confirmName` is
 * OrganizationDeactivationHttpIntegrationTest.givenWrongConfirmName_whenDeactivate_then400AndNothingChanged).
 */

const DEACTIVATE = 'Deactivate organization';

function confirmationLabel(name: string): string {
  return `Type the organization name, ${name}, to confirm`;
}

test('givenOwner_whenDeactivatingWithWrongName_thenErrorAndNothingChanged', async ({ page }, testInfo) => {
  // Given: an owner on the settings page of an organization with a long unbroken name
  const owner = userFor(testInfo, 'deactivationOwner');
  const violations = await recordCspViolations(page);
  await signIn(page, owner);
  const name = `Deactivate${'x'.repeat(100)}${uniqueName('').trim()}`;
  const organizationId = await createOrganization(page, name);
  const settings = `/organizations/${organizationId}/settings`;
  await page.goto(settings);
  await expect(page.getByRole('heading', { level: 3, name: 'Danger zone' })).toBeVisible();
  await expectNoSeriousAxeViolations(page, testInfo, 'organization settings with the danger zone');
  await page.setViewportSize({ width: 320, height: 640 });
  await expectNoPageScroll(page, 'organization settings with a long name at 320 px');
  await page.setViewportSize({ width: 1280, height: 720 });
  // A new document for the typing: Playwright 1.65.2's Firefox crashed its content process when
  // typing followed a scan in the same document (F.4's settings page does the same).
  await page.reload();

  // When: the name without its last character
  await page.getByLabel(confirmationLabel(name)).fill(name.slice(0, -1));
  await page.getByRole('button', { name: DEACTIVATE }).click();

  // Then: the error summary has focus, the field keeps the text; the organization is still active
  const summary = page.locator('main [tabindex="-1"]', { hasText: 'There is a problem' });
  await expect(summary).toBeFocused();
  await expect(summary.getByRole('link', { name: 'Type the text exactly as shown.' })).toBeVisible();
  await expect(page.getByLabel(confirmationLabel(name))).toHaveValue(name.slice(0, -1));
  if (testInfo.project.name === 'chromium') {
    // Chromium only: Playwright 1.65.2's Firefox crashes when a full scan follows typing in the document (F.4; review T3).
    await expectNoSeriousAxeViolations(page, testInfo, 'organization settings, wrong name typed');
  }
  await page.goto(settings);
  await expect(page.getByRole('heading', { level: 1, name: 'Organization settings' })).toBeVisible();
  await expect(page.getByLabel('Organization name', { exact: true })).toHaveValue(name);
  await page.goto('/organizations');
  await expect(page.getByRole('link', { name })).toBeVisible();
  expect(violations).toEqual([]);
});

test('givenOwner_whenDeactivatingOrganization_thenApiKeysStopWorking', async ({ page, request }, testInfo) => {
  // Given: an organization with a project whose API key works against the machine API
  const owner = userFor(testInfo, 'deactivationOwner');
  const violations = await recordCspViolations(page);
  await signIn(page, owner);
  const name = uniqueName('Deactivation journey');
  const organizationId = await createOrganization(page, name);
  const projectId = await createProject(page, organizationId, uniqueName('deactivated-api'), 'Production');
  await page.goto(`/projects/${projectId}/api-keys`);
  const apiKey = await createApiKey(page, 'deactivation check');
  expect((await postEvent(request, apiKey)).status()).toBe(202);
  await page.goto(`/organizations/${organizationId}/settings`);

  // When: the exact name
  await page.getByLabel(confirmationLabel(name)).fill(name);
  await page.getByRole('button', { name: DEACTIVATE }).click();

  // Then: the result replaces the panel and has focus; the key is refused from the next request on
  const result = page.getByRole('status').filter({ hasText: `${name} is deactivated.` });
  await expect(result).toBeFocused();
  await expect(result).toContainText(`${name} is deactivated. 1 API key and 0 invitations were revoked. Deliveries already queued still complete.`);
  await expect(page.getByRole('button', { name: DEACTIVATE })).toHaveCount(0);
  if (testInfo.project.name === 'chromium') {
    // Chromium only: Playwright 1.65.2's Firefox crashes when a full scan follows typing in the document (F.4).
    await expectNoSeriousAxeViolations(page, testInfo, 'organization deactivated');
  }
  expect((await postEvent(request, apiKey)).status()).toBe(401);
  // and the organization's pages answer "not found"
  await result.getByRole('link', { name: 'Go to your organizations' }).click();
  await page.waitForURL(/\/(organizations|onboarding)$/);
  await expect(page.getByRole('link', { name })).toHaveCount(0);
  await page.goto(`/organizations/${organizationId}`);
  await expect(page.getByRole('heading', { level: 1, name: 'Page not found' })).toBeVisible();
  expect(violations).toEqual([]);
});

test('givenAdmin_whenDeactivatingViaCraftedServerAction_thenBackend403AndOrganizationStillActive', async ({ page, browser }, testInfo) => {
  // Given: an admin of an owner's organization; the admin's settings page has no danger zone
  const owner = userFor(testInfo, 'deactivationOwner');
  const admin = userFor(testInfo, 'deactivationAdmin');
  await signIn(page, owner);
  const name = uniqueName('Crafted deactivation');
  const organizationId = await createOrganization(page, name);
  const settings = `/organizations/${organizationId}/settings`;
  const acceptUrl = await invite(page, organizationId, admin.email, 'Admin');
  const adminContext = await newPersonContext(browser);
  const adminPage = await adminContext.newPage();
  await acceptInvitation(adminPage, acceptUrl, admin);
  await adminPage.goto(settings);
  await expect(adminPage.getByRole('heading', { level: 1, name: 'Organization settings' })).toBeVisible();
  await expect(adminPage.getByRole('heading', { name: 'Danger zone' })).toHaveCount(0);
  await expect(adminPage.getByRole('button', { name: DEACTIVATE })).toHaveCount(0);
  // The owner's real deactivation request with the exact name, captured before it reaches the server
  await page.goto(settings);
  const action = await captureAction(page, settings, async () => {
    await page.getByLabel(confirmationLabel(name)).fill(name);
    await page.getByRole('button', { name: DEACTIVATE }).click();
  });
  const crafted = await playwrightRequest.newContext({ baseURL: DASHBOARD, ignoreHTTPSErrors: true, storageState: await adminContext.storageState() });

  // When: the admin's session sends it
  const answered = await crafted.post(settings, { headers: actionHeaders(action), data: action.body, maxRedirects: 0 });

  // Then: the action ran for the admin and the backend refused it; the organization is unchanged
  expect(answered.status()).toBe(200);
  expectTextPresent(await answered.text(), 'You do not have permission. Your role does not allow this action.', 'the crafted action\'s answer');
  await adminPage.reload();
  await expect(adminPage.getByRole('heading', { level: 1, name: 'Organization settings' })).toBeVisible();
  await page.goto(settings);
  await expect(page.getByRole('heading', { level: 3, name: 'Danger zone' })).toBeVisible();
  await crafted.dispose();
  await adminContext.close();
});

test('givenOwnerCraftedCallWithoutOrWithStaleConfirmation_whenDeactivating_thenRefusedAndOrganizationStillActive', async ({ page }, testInfo) => {
  // Given: an owner of an organization whose name holds a comma and two spaces in a row
  const owner = userFor(testInfo, 'deactivationOwner');
  await signIn(page, owner);
  const name = `Acme, Inc.  ${uniqueName('crafted').slice('crafted '.length)}`;
  const organizationId = await createOrganization(page, name);
  const settings = `/organizations/${organizationId}/settings`;
  await page.goto(settings);
  const field = page.getByRole('textbox', { name: /^Type the organization name/ });

  // Then: the name is its own element of the label, its two spaces kept as typed, and the field is
  // neither capitalised nor corrected by a phone keyboard (F.7 UI review U2 and U3)
  const shown = page.locator('label[for="deactivate-organization-confirmation"] span');
  expect(await shown.evaluate((element) => [element.textContent, getComputedStyle(element).whiteSpace])).toEqual([name, 'pre-wrap']);
  await expect(field).toHaveAttribute('autocapitalize', 'none');
  await expect(field).toHaveAttribute('autocorrect', 'off');

  // When: a crafted call, the exact name typed but the field removed from the form before it is sent
  await waitForIdleRead(page);
  await field.fill(name);
  await field.evaluate((element) => element.removeAttribute('name'));
  const [response] = await Promise.all([
    page.waitForResponse((candidate) => candidate.request().method() === 'POST' && candidate.request().headers()['next-action'] !== undefined),
    page.getByRole('button', { name: DEACTIVATE }).click(),
  ]);

  // Then: the Server Action refused it before any deactivation call
  expect(response.status()).toBe(200);
  await expect(page.locator('main [tabindex="-1"]', { hasText: 'There is a problem' })).toBeFocused();

  // When: the owner's real request with the exact name, captured before it reaches the server, sent
  // after the organization was renamed: the name it carries is no longer the organization's
  await page.goto(settings);
  const action = await captureAction(page, settings, async () => {
    await field.fill(name);
    await page.getByRole('button', { name: DEACTIVATE }).click();
  });
  await page.goto(settings);
  const renamed = uniqueName('Renamed before the replay');
  await page.getByLabel('Organization name', { exact: true }).fill(renamed);
  await page.getByRole('button', { name: 'Save name' }).click();
  await expect(page.getByText('Organization name saved.')).toBeVisible();
  const crafted = await playwrightRequest.newContext({ baseURL: DASHBOARD, ignoreHTTPSErrors: true, storageState: await page.context().storageState() });
  const answered = await crafted.post(settings, { headers: actionHeaders(action), data: action.body, maxRedirects: 0 });

  // Then: the typed-name mismatch, and the organization is still active under its new name
  expect(answered.status()).toBe(200);
  expectTextPresent(await answered.text(), 'Type the text exactly as shown.', 'the replayed action\'s answer');
  await page.goto(settings);
  await expect(page.getByRole('heading', { level: 3, name: 'Danger zone' })).toBeVisible();
  await expect(page.getByLabel('Organization name', { exact: true })).toHaveValue(renamed);
  await crafted.dispose();
});
