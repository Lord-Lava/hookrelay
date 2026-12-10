import { randomBytes } from 'node:crypto';

import { expect, test } from '@playwright/test';

import { activate, chooseByTyping, tabTo, typeInto } from './keyboard.ts';
import { deadLetteredDelivery, machineApi, oneTimeSigningSecret, projectWithKey, receiver } from './operations.ts';
import {
  accountMenu,
  createOrganization,
  createProject,
  DASHBOARD,
  newPersonContext,
  openAcceptLinkAndSignIn,
  ORGANIZATION_URL,
  PROJECT_URL,
  recordCreatedSecret,
  signIn,
  uniqueName,
  userFor,
} from './support.ts';

/**
 * Keyboard-only completion of the dashboard's journeys (docs/FRONTEND_PLAN.md F.9 H and J; design
 * G "Keyboard-only journeys", "Focus order", "Dialogs trap and restore focus"): one test per
 * journey of F.4 to F.7. Set-up that is not the journey (signing in through Keycloak's own form,
 * seeding through the helpers) uses the usual helpers; the journey itself moves focus only with
 * Tab and Shift+Tab and acts only with Enter, Space, typing and Escape (e2e/keyboard.ts), and every
 * element Tab reaches on the way must show the focus ring.
 */

// ==================== F.4: SHELL AND ORGANIZATIONS ====================

test('givenKeyboardOnly_whenCreatingTheFirstOrganization_thenSucceeds', async ({ page }, testInfo) => {
  // Given: a user without a membership on /onboarding
  await signIn(page, userFor(testInfo, 'keyboardNewcomer'));
  await expect(page).toHaveURL(`${DASHBOARD}/onboarding`);
  await page.reload();
  const name = uniqueName('Keyboard onboarding');

  // When: the first Tab reaches the skip link, which moves focus to main; then the name and Enter
  await page.keyboard.press('Tab');
  await expect(page.getByRole('link', { name: 'Skip to main content' })).toBeFocused();
  await expect(page.getByRole('link', { name: 'Skip to main content' })).toBeInViewport();
  await page.keyboard.press('Enter');
  // the next Tab lands in main, past the sidebar: on the name field
  const field = page.getByLabel('Organization name');
  await page.keyboard.press('Tab');
  await expect(field).toBeFocused();
  await typeInto(page, field, name);
  await page.keyboard.press('Enter');

  // Then: the new organization's overview
  await page.waitForURL(ORGANIZATION_URL);
  await expect(page.getByRole('heading', { level: 1, name })).toBeVisible();
  await expect(page.getByText('Your role: Owner')).toBeVisible();
});

test('givenKeyboardOnly_whenInvitingAcceptingAndManagingAMember_thenSucceeds', async ({ page, browser }, testInfo) => {
  // Given: an owner's organization and a second person
  const owner = userFor(testInfo, 'keyboardInviter');
  const invitee = userFor(testInfo, 'keyboardInvitee');
  await signIn(page, owner);
  const organizationName = uniqueName('Keyboard members');
  const organizationId = await createOrganization(page, organizationName);

  // When: the owner invites the person as a developer
  await page.goto(`/organizations/${organizationId}/invitations`);
  await typeInto(page, page.getByLabel('Email address'), invitee.email);
  await chooseByTyping(page, page.getByLabel('Role', { exact: true }), 'Developer', 'developer');
  await activate(page, page.getByRole('button', { name: 'Create invitation' }));

  // Then: the one-time link is shown; "Done" closes it
  const link = page.locator('code', { hasText: '/invitations/accept#token=' });
  await expect(link).toBeVisible();
  const acceptUrl = (await link.textContent()) ?? '';
  await activate(page, page.getByRole('button', { name: 'Done' }));
  await expect(link).toHaveCount(0);

  // When: the person signs in from the link and accepts with the keyboard
  const inviteeContext = await newPersonContext(browser);
  const inviteePage = await inviteeContext.newPage();
  await openAcceptLinkAndSignIn(inviteePage, acceptUrl, invitee);
  await activate(inviteePage, inviteePage.getByRole('button', { name: 'Accept invitation' }));

  // Then: the person is a member
  await inviteePage.waitForURL(ORGANIZATION_URL);
  await expect(inviteePage.getByRole('heading', { level: 1, name: organizationName })).toBeVisible();
  await inviteeContext.close();

  // When: the owner lowers the member's role, confirming in the dialog by keyboard
  await page.goto(`/organizations/${organizationId}/members`);
  const role = page.getByLabel(`Role of ${invitee.name}`);
  await chooseByTyping(page, role, 'Viewer', 'viewer');
  await activate(page, page.getByRole('button', { name: `Save (Role of ${invitee.name})` }));
  const lower = page.getByRole('dialog', { name: `Change ${invitee.name}'s role to Viewer?` });
  await expect(lower.getByRole('button', { name: 'Cancel' })).toBeFocused();
  await activate(page, lower.getByRole('button', { name: 'Change role' }));

  // Then: the change is announced
  await expect(page.getByRole('status').filter({ hasText: `${invitee.name} is now Viewer.` })).toBeVisible();

  // When: the owner removes the member: Escape first cancels and returns focus, then the removal
  const remove = page.getByRole('button', { name: `Remove ${invitee.name}` });
  await activate(page, remove);
  const removal = page.getByRole('dialog', { name: `Remove ${invitee.name} from ${organizationName}?` });
  await expect(removal.getByRole('button', { name: 'Cancel' })).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(removal).toHaveCount(0);
  await expect(remove).toBeFocused();
  await page.keyboard.press('Enter');
  await expect(removal.getByRole('button', { name: 'Cancel' })).toBeFocused();
  await page.keyboard.press('Tab');
  await expect(removal.getByRole('button', { name: 'Remove member' })).toBeFocused();
  await page.keyboard.press('Enter');

  // Then: removed; focus on the result, the row gone
  await expect(page.getByRole('status').filter({ hasText: `${invitee.name} was removed.` })).toBeFocused();
  await expect(remove).toHaveCount(0);
});

test('givenKeyboardOnly_whenRenamingAndNavigatingTheShell_thenSucceeds', async ({ page }, testInfo) => {
  // Given: an owner's organization settings
  await signIn(page, userFor(testInfo, 'keyboardSettingsOwner'));
  const organizationId = await createOrganization(page, uniqueName('Keyboard settings'));
  await page.goto(`/organizations/${organizationId}/settings`);
  const renamed = uniqueName('Keyboard renamed');

  // When: the name is replaced and saved with Enter
  await typeInto(page, page.getByLabel('Organization name', { exact: true }), renamed);
  await page.keyboard.press('Enter');

  // Then: saved and announced
  await expect(page.getByRole('status').filter({ hasText: 'Organization name saved.' })).toBeVisible();

  // When: the organization switcher opens with Space and closes with Escape
  const switcher = page.locator('details:visible').filter({ has: page.locator('summary', { hasText: 'switch organization' }) });
  await activate(page, switcher.locator('summary'), 'Space');
  await expect(switcher).toHaveAttribute('open');
  await page.keyboard.press('Escape');

  // Then: closed, focus back on its button; the sidebar's Members link opens the members page
  await expect(switcher).not.toHaveAttribute('open');
  await expect(switcher.locator('summary')).toBeFocused();
  await activate(page, page.getByRole('navigation', { name: 'Main' }).getByRole('link', { name: 'Members' }));
  await page.waitForURL(`${DASHBOARD}/organizations/${organizationId}/members`);
  await expect(page.getByRole('heading', { level: 1, name: 'Members' })).toBeVisible();

  // When: at 375 px the navigation drawer opens from its button and closes with Escape
  await page.setViewportSize({ width: 375, height: 800 });
  await page.reload();
  const opener = page.getByRole('button', { name: 'Open navigation' });
  await activate(page, opener);
  const drawer = page.getByRole('dialog', { name: 'Navigation' });

  // Then: focus moves into it and returns to the button
  await expect(drawer.getByRole('button', { name: 'Close navigation' })).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(drawer).toBeHidden();
  await expect(opener).toBeFocused();
  // and a link in the drawer navigates and closes it
  await activate(page, opener);
  await activate(page, drawer.getByRole('link', { name: 'Settings' }));
  await page.waitForURL(`${DASHBOARD}/organizations/${organizationId}/settings`);
  await expect(drawer).toBeHidden();
});

// ==================== F.5: PROJECTS AND API KEYS ====================

test('givenKeyboardOnly_whenCreatingAProjectAndRevokingAnApiKey_thenSucceeds', async ({ page }, testInfo) => {
  // Given: an owner's organization overview
  await signIn(page, userFor(testInfo, 'keyboardProjectOwner'));
  const organizationId = await createOrganization(page, uniqueName('Keyboard projects'));
  await page.goto(`/organizations/${organizationId}`);
  const projectName = `keyboard-${randomBytes(2).toString('hex')}`;

  // When: "New project", its name and environment, Enter
  await activate(page, page.getByRole('link', { name: 'New project' }));
  await page.waitForURL(`${DASHBOARD}/organizations/${organizationId}/projects/new`);
  await typeInto(page, page.getByLabel('Project name'), projectName);
  await chooseByTyping(page, page.getByLabel('Environment'), 'Production', 'production');
  await activate(page, page.getByRole('button', { name: 'Create project' }));

  // Then: the project
  await page.waitForURL(PROJECT_URL);
  await expect(page.getByRole('heading', { level: 1, name: projectName })).toBeVisible();
  const projectId = PROJECT_URL.exec(new URL(page.url()).pathname)?.[1] ?? '';

  // When: its settings rename it with Enter
  await activate(page, page.getByRole('navigation', { name: 'Main' }).getByRole('link', { name: 'Settings' }).first());
  await page.waitForURL(`${DASHBOARD}/projects/${projectId}/settings`);
  await typeInto(page, page.getByLabel('Project name'), `${projectName}-renamed`);
  await page.keyboard.press('Enter');
  await expect(page.getByRole('status').filter({ hasText: /saved\.$/ })).toBeVisible();

  // When: an API key is created (the disclosure moves focus to its name field) and dismissed
  await page.goto(`/projects/${projectId}/api-keys`);
  await activate(page, page.locator('button[aria-controls="create-api-key"]'));
  await expect(page.getByLabel('Key name')).toBeFocused();
  await page.keyboard.type('keyboard service');
  await page.keyboard.press('Enter');
  const secret = page.locator('code', { hasText: /^hr_live_[A-Za-z0-9]{12}_[A-Za-z0-9_-]{43}$/ });
  await expect(secret).toBeVisible();
  recordCreatedSecret((await secret.textContent()) ?? '');
  await activate(page, page.getByRole('button', { name: 'Done' }));
  await expect(secret).toHaveCount(0);
  await expect(page.getByRole('status').filter({ hasText: 'API key "keyboard service" created. The key is no longer shown.' })).toBeFocused();

  // When: it is revoked through the dialog
  await activate(page, page.getByRole('button', { name: 'Revoke keyboard service' }));
  const dialog = page.getByRole('dialog', { name: 'Revoke API key "keyboard service"?' });
  await expect(dialog.getByRole('button', { name: 'Cancel' })).toBeFocused();
  await activate(page, dialog.getByRole('button', { name: 'Revoke key' }));

  // Then: revoked; focus on the result
  await expect(page.getByRole('status').filter({ hasText: 'API key "keyboard service" revoked.' })).toBeFocused();
});

// ==================== F.6: ENDPOINTS, DELIVERIES AND EVENTS ====================

test('givenKeyboardOnly_whenCreatingSubscribingAndDisablingAnEndpoint_thenSucceeds', async ({ page }, testInfo) => {
  // Given: an owner's project
  await signIn(page, userFor(testInfo, 'keyboardEndpointsOwner'));
  const organizationId = await createOrganization(page, uniqueName('Keyboard endpoints'));
  const projectId = await createProject(page, organizationId, `keyboard-hooks-${randomBytes(2).toString('hex')}`, 'Production');
  await page.goto(`/projects/${projectId}/endpoints`);
  const url = `${receiver()}/hook/ok`;

  // When: "New endpoint" (focus moves to its URL field), the URL, Enter
  await activate(page, page.getByRole('button', { name: 'New endpoint' }));
  await expect(page.getByLabel('Endpoint URL')).toBeFocused();
  await page.keyboard.type(url);
  await page.keyboard.press('Enter');

  // Then: the signing secret once; "Done", then the endpoint's page from its link
  await expect(oneTimeSigningSecret(page)).toBeVisible();
  recordCreatedSecret((await oneTimeSigningSecret(page).textContent()) ?? '');
  await activate(page, page.getByRole('button', { name: 'Done' }));
  await expect(page.getByRole('status').filter({ hasText: `Endpoint ${url} created. The signing secret is no longer shown.` })).toBeFocused();
  // the link's tooltip (the whole URL, design D.13) shows on focus and Escape hides it, focus
  // staying (WCAG 1.4.13)
  const endpointLink = page.getByRole('table', { name: 'Endpoints' }).getByRole('link', { name: url });
  await tabTo(page, endpointLink);
  const urlTooltip = page.locator(`[id="${(await endpointLink.getAttribute('aria-describedby')) ?? 'none'}"]`);
  await expect(urlTooltip).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(urlTooltip).toBeHidden();
  await expect(endpointLink).toBeFocused();
  await page.keyboard.press('Enter');
  await page.waitForURL(/\/endpoints\/[0-9a-f-]{36}$/);
  await expect(page.getByRole('heading', { level: 1, name: url })).toBeVisible();

  // When: a subscription by its event type and Enter
  await typeInto(page, page.getByLabel('Event type'), 'order.created');
  await page.keyboard.press('Enter');

  // Then: subscribed, focus on the result
  await expect(page.getByRole('status').filter({ hasText: 'Subscribed to order.created.' })).toBeFocused();

  // When: the endpoint is disabled through its dialog, then enabled again
  await activate(page, page.getByRole('button', { name: 'Disable endpoint' }));
  const dialog = page.getByRole('dialog', { name: `Disable the endpoint ${url}?` });
  await expect(dialog.getByRole('button', { name: 'Cancel' })).toBeFocused();
  await activate(page, dialog.getByRole('button', { name: 'Disable endpoint' }));
  await expect(page.getByRole('status').filter({ hasText: 'Endpoint disabled.' })).toBeFocused();
  await activate(page, page.getByRole('button', { name: 'Enable endpoint' }));

  // Then: enabled again
  await expect(page.getByRole('status').filter({ hasText: 'Endpoint enabled.' })).toBeVisible();
});

test('givenKeyboardOnly_whenFilteringDeliveriesReplayingAndReadingTheEvent_thenSucceeds', async ({ page }, testInfo) => {
  test.slow();
  // Given: a project with a dead-lettered delivery
  const setup = await projectWithKey(page, userFor(testInfo, 'keyboardDeliveriesOwner'), 'Keyboard deliveries');
  const api = await machineApi(setup.apiKey);
  const { deliveryId, eventId } = await deadLetteredDelivery(api);
  await api.dispose();
  await page.goto(`/projects/${setup.projectId}/deliveries`);

  // When: the status filter by typing "Dead", then "Apply filters"
  await chooseByTyping(page, page.getByLabel('Status'), 'Dead', 'DEAD_LETTERED');
  await activate(page, page.getByRole('button', { name: 'Apply filters' }));

  // Then: the dead letters
  await page.waitForURL(/[?&]status=DEAD_LETTERED/);
  const table = page.getByRole('table', { name: 'Deliveries, newest first' });
  await expect(table.locator('tbody tr')).toHaveCount(1);

  // When: the delivery's link, then "Replay delivery" through its dialog
  await activate(page, table.locator(`a[href="/projects/${setup.projectId}/deliveries/${deliveryId}"]`).first());
  await page.waitForURL(`${DASHBOARD}/projects/${setup.projectId}/deliveries/${deliveryId}`);
  await activate(page, page.getByRole('button', { name: 'Replay delivery' }));
  const dialog = page.getByRole('dialog', { name: `Replay delivery ${deliveryId.slice(0, 8)}…?` });
  await expect(dialog.getByRole('button', { name: 'Cancel' })).toBeFocused();
  await activate(page, dialog.getByRole('button', { name: 'Replay delivery' }));

  // Then: started, focus on the result
  await expect(page.getByRole('status').filter({ hasText: 'Replay started: cycle 1.' })).toBeFocused();

  // When: the event's page from its link; its data region takes focus for scrolling
  await activate(page, page.getByRole('link', { name: new RegExp(`event ${eventId}`) }));
  await page.waitForURL(`${DASHBOARD}/projects/${setup.projectId}/events/${eventId}`);
  const data = page.getByRole('region', { name: 'Event data', exact: true });
  await tabTo(page, data);

  // Then
  await expect(data).toBeFocused();
  await expect(data).toContainText('"amount": 1499.10');
});

// ==================== F.7: ACCOUNT, DANGER ZONE AND AUDIT LOG ====================

test('givenKeyboardOnly_whenFilteringTheAuditLogAndReadingATimestamp_thenSucceeds', async ({ page }, testInfo) => {
  // Given: an owner's organization with two projects (each creation is an audit event)
  await signIn(page, userFor(testInfo, 'keyboardAuditOwner'));
  const organizationId = await createOrganization(page, uniqueName('Keyboard audit'));
  const first = `audit-first-${randomBytes(2).toString('hex')}`;
  const firstId = await createProject(page, organizationId, first, 'Production');
  await createProject(page, organizationId, `audit-second-${randomBytes(2).toString('hex')}`, 'Staging');
  await page.goto(`/organizations/${organizationId}/audit`);

  // When: the project filter by typing the first project's name, then "Apply"
  await chooseByTyping(page, page.getByLabel('Project', { exact: true }), first, firstId);
  await activate(page, page.getByRole('button', { name: 'Apply' }));

  // Then: the filtered log
  await page.waitForURL(new RegExp(`[?&]projectId=${firstId}`));
  const table = page.getByRole('table', { name: 'Changes, newest first' });
  await expect(table.locator('tbody tr').first()).toBeVisible();

  // When: Tab reaches the first row's time (design D.13: focusable in lists)
  const time = table.locator('time').first();
  await tabTo(page, time);

  // Then: its tooltip (the time's description) shows on focus and Escape hides it, focus staying
  // (WCAG 1.4.13)
  const tooltip = page.locator(`[id="${(await time.getAttribute('aria-describedby')) ?? 'none'}"]`);
  await expect(tooltip).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(tooltip).toBeHidden();
  await expect(time).toBeFocused();
});

test('givenKeyboardOnly_whenDeactivatingAnOrganization_thenSucceeds', async ({ page }, testInfo) => {
  // Given: an owner's organization settings
  await signIn(page, userFor(testInfo, 'keyboardDeactivationOwner'));
  const name = uniqueName('Keyboard deactivation');
  const organizationId = await createOrganization(page, name);
  await page.goto(`/organizations/${organizationId}/settings`);

  // When: the typed confirmation, then the danger button
  await typeInto(page, page.getByRole('textbox', { name: /^Type the organization name/ }), name);
  await activate(page, page.getByRole('button', { name: 'Deactivate organization' }));

  // Then: deactivated; focus on the result, which links onwards
  const result = page.getByRole('status').filter({ hasText: `${name} is deactivated.` });
  await expect(result).toBeFocused();
  await activate(page, result.getByRole('link', { name: 'Go to your organizations' }));
  await page.waitForURL(/\/(organizations|onboarding)$/);
});

test('givenKeyboardOnly_whenDeletingTheAccount_thenSucceeds', async ({ page }, testInfo) => {
  // Given: a user without memberships (deleted by this test only)
  await signIn(page, userFor(testInfo, 'keyboardDeleter'));

  // When: the account menu (Space), "Account", the typed phrase and the danger button
  await activate(page, accountMenu(page).locator('summary'), 'Space');
  await activate(page, accountMenu(page).getByRole('link', { name: 'Account' }));
  await page.waitForURL(`${DASHBOARD}/account`);
  await typeInto(page, page.getByLabel('Type delete my account to confirm'), 'delete my account');
  await activate(page, page.getByRole('button', { name: 'Delete my account' }));

  // Then: signed out
  await page.waitForURL(`${DASHBOARD}/signed-out`);
  await expect(page.getByRole('heading', { level: 1, name: 'You are signed out' })).toBeVisible();
});
