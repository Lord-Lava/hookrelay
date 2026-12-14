import { randomBytes } from 'node:crypto';

import { expect, test } from '@playwright/test';
import type { Locator, Page } from '@playwright/test';

import { activate, chooseByTyping, expectFocusRing, tabTo, typeInto } from './keyboard.ts';
import { deadLetteredDelivery, endpointViaApi, machineApi, oneTimeSigningSecret, projectWithKey, receiver } from './operations.ts';
import {
  acceptInvitation,
  accountMenu,
  createOrganization,
  createProject,
  DASHBOARD,
  emailedInvitationLink,
  invite,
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
 * element Tab reaches on the way must show the focus ring, as must a control the page focuses itself
 * (a dialog's Cancel, a form's first field). The F.9 review added the journeys the first pass left
 * out: revoking an invitation and leaving, editing, rotating, unsubscribing and deleting an
 * endpoint, paging, copying a one-time secret and signing out.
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
  const since = Date.now() - 1_000;
  await activate(page, page.getByRole('button', { name: 'Create invitation' }));

  // Then: the page confirms the email; the link reaches the person by email only (docs/EMAIL_PLAN.md E3)
  await expect(page.getByRole('status').filter({ hasText: `Invitation sent to ${invitee.email}` })).toBeVisible();
  await expect(page.locator('code', { hasText: '/invitations/accept#token=' })).toHaveCount(0);
  const acceptUrl = await emailedInvitationLink(invitee.email, since);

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
  await expectFocusRing(lower.getByRole('button', { name: 'Cancel' }));
  await activate(page, lower.getByRole('button', { name: 'Change role' }));

  // Then: the change is announced
  await expect(page.getByRole('status').filter({ hasText: `${invitee.name} is now Viewer.` })).toBeVisible();

  // When: the owner removes the member: Escape first cancels and returns focus, then the removal
  const remove = page.getByRole('button', { name: `Remove ${invitee.name}` });
  await activate(page, remove);
  const removal = page.getByRole('dialog', { name: `Remove ${invitee.name} from ${organizationName}?` });
  await expectFocusRing(removal.getByRole('button', { name: 'Cancel' }));
  await page.keyboard.press('Escape');
  await expect(removal).toHaveCount(0);
  await expect(remove).toBeFocused();
  await page.keyboard.press('Enter');
  await expect(removal.getByRole('button', { name: 'Cancel' })).toBeFocused();
  // Escape and at once Enter, three times in a row: each time the dialog opens again and stays open
  // (the close event of the earlier opening, delivered after the reopening, must not cancel it)
  for (let round = 1; round <= 3; round += 1) {
    await page.keyboard.press('Escape');
    await page.keyboard.press('Enter');
    await expect(removal.getByRole('button', { name: 'Cancel' }), `the removal dialog open after round ${round}`).toBeFocused();
  }
  await expect(removal).toBeVisible();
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
  await expectFocusRing(drawer.getByRole('button', { name: 'Close navigation' }));
  await page.keyboard.press('Escape');
  await expect(drawer).toBeHidden();
  await expect(opener).toBeFocused();
  // and a link in the drawer navigates and closes it
  await activate(page, opener);
  await activate(page, drawer.getByRole('link', { name: 'Settings' }));
  await page.waitForURL(`${DASHBOARD}/organizations/${organizationId}/settings`);
  await expect(drawer).toBeHidden();

  // When: at the desktop width, the account menu (Space), then "Sign out"
  await page.setViewportSize({ width: 1280, height: 720 });
  await activate(page, accountMenu(page).locator('summary'), 'Space');
  await activate(page, accountMenu(page).getByRole('button', { name: 'Sign out' }));

  // Then: signed out
  await page.waitForURL(`${DASHBOARD}/signed-out`);
  await expect(page.getByRole('heading', { level: 1, name: 'You are signed out' })).toBeVisible();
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
  await expectFocusRing(page.getByLabel('Key name'));
  await page.keyboard.type('keyboard service');
  await page.keyboard.press('Enter');
  const secret = page.locator('code', { hasText: /^hr_live_[A-Za-z0-9]{12}_[A-Za-z0-9_-]{43}$/ });
  await expect(secret).toBeVisible();
  recordCreatedSecret((await secret.textContent()) ?? '');
  // its Copy button by keyboard: the result is announced (the headless clipboard may refuse)
  await activate(page, page.getByRole('button', { name: 'Copy', exact: true }));
  await expect(page.getByText(/^(Copied to clipboard\.|Copy failed\. Select the value and copy it with your keyboard\.)$/)).toBeVisible();
  await activate(page, page.getByRole('button', { name: 'Done' }));
  await expect(secret).toHaveCount(0);
  await expect(page.getByRole('status').filter({ hasText: 'API key "keyboard service" created. The key is no longer shown.' })).toBeFocused();

  // When: it is revoked through the dialog
  await activate(page, page.getByRole('button', { name: 'Revoke keyboard service' }));
  const dialog = page.getByRole('dialog', { name: 'Revoke API key "keyboard service"?' });
  await expectFocusRing(dialog.getByRole('button', { name: 'Cancel' }));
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
  await expectFocusRing(page.getByLabel('Endpoint URL'));
  await page.keyboard.type(url);
  await page.keyboard.press('Enter');

  // Then: the signing secret once; "Done", then the endpoint's page from its link
  await expect(oneTimeSigningSecret(page)).toBeVisible();
  recordCreatedSecret((await oneTimeSigningSecret(page).textContent()) ?? '');
  await activate(page, page.getByRole('button', { name: 'Done' }));
  await expect(page.getByRole('status').filter({ hasText: `Endpoint ${url} created. The signing secret is no longer shown.` })).toBeFocused();
  await activate(page, page.getByRole('table', { name: 'Endpoints' }).getByRole('link', { name: url }));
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
  await expectFocusRing(dialog.getByRole('button', { name: 'Cancel' }));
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
  await expectFocusRing(dialog.getByRole('button', { name: 'Cancel' }));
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

  // When: the list's "Show exact times" button (its times are not Tab stops: decision Q-D8 as
  // refined in F.9)
  const time = table.locator('time').first();
  await expect(table.locator('time[tabindex]')).toHaveCount(0);
  await activate(page, page.getByRole('button', { name: /^Show exact times/ }));

  // Then: the times show the exact local and UTC time, the button says what it does next, and the
  // polite live region beside it announces the change (F.9 PR review 16)
  await expect(time).toContainText('UTC');
  await expect(page.getByRole('button', { name: /^Show relative times/ })).toBeFocused();
  const announcement = page.getByRole('button', { name: /^Show (exact|relative) times in / }).locator('xpath=following-sibling::*[@aria-live="polite"]');
  await expect(announcement).toHaveText('Exact times shown');

  // When: the button again
  await page.keyboard.press('Enter');

  // Then: relative times again, announced
  await expect(time).not.toContainText('UTC');
  await expect(page.getByRole('button', { name: /^Show exact times/ })).toBeFocused();
  await expect(announcement).toHaveText('Exact times hidden');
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

// ==================== F.9 REVIEW: FURTHER JOURNEYS ====================

test('givenKeyboardOnly_whenRevokingAnInvitationAndLeavingTheOrganization_thenSucceeds', async ({ page, browser }, testInfo) => {
  // Given: an owner's organization with two open invitations, one of them for a second person
  const leaver = userFor(testInfo, 'keyboardLeaver');
  await signIn(page, userFor(testInfo, 'keyboardRevoker'));
  const organizationName = uniqueName('Keyboard leaving');
  const organizationId = await createOrganization(page, organizationName);
  const acceptUrl = await invite(page, organizationId, leaver.email, 'Developer');
  const revoked = `keyboard-revoked-${randomBytes(4).toString('hex')}@example.test`;
  await invite(page, organizationId, revoked, 'Viewer');

  // When: the owner revokes the other invitation through its dialog
  await page.goto(`/organizations/${organizationId}/invitations`);
  await activate(page, page.getByRole('button', { name: `Revoke the invitation for ${revoked}` }));
  const dialog = page.getByRole('dialog', { name: `Revoke the invitation for ${revoked}?` });
  await expectFocusRing(dialog.getByRole('button', { name: 'Cancel' }));
  await activate(page, dialog.getByRole('button', { name: 'Revoke invitation' }));

  // Then: revoked, focus on the result
  await expect(page.getByRole('status').filter({ hasText: `Invitation for ${revoked} revoked.` })).toBeFocused();

  // When: the second person accepts, then leaves with the keyboard
  const leaverContext = await newPersonContext(browser);
  const leaverPage = await leaverContext.newPage();
  await acceptInvitation(leaverPage, acceptUrl, leaver);
  await leaverPage.goto(`/organizations/${organizationId}/members`);
  await activate(leaverPage, leaverPage.getByRole('button', { name: 'Leave', exact: true }));
  const leave = leaverPage.getByRole('dialog', { name: `Leave ${organizationName}?` });
  await expectFocusRing(leave.getByRole('button', { name: 'Cancel' }));
  await activate(leaverPage, leave.getByRole('button', { name: 'Leave organization' }));

  // Then: out of the organization
  await leaverPage.waitForURL(`${DASHBOARD}/organizations?left=1`);
  await expect(leaverPage.getByText('You left the organization.')).toBeVisible();
  await leaverContext.close();
});

test('givenKeyboardOnly_whenEditingUnsubscribingRotatingAndDeletingAnEndpoint_thenSucceeds', async ({ page }, testInfo) => {
  test.slow();
  // Given: an endpoint subscribed to order.created
  const setup = await projectWithKey(page, userFor(testInfo, 'keyboardEndpointEditor'), 'Keyboard endpoint edits');
  const api = await machineApi(setup.apiKey);
  const url = `${receiver()}/hook/ok`;
  const endpointId = await endpointViaApi(api, url, ['order.created']);
  await api.dispose();
  await page.goto(`/projects/${setup.projectId}/endpoints/${endpointId}`);
  await expect(page.getByRole('heading', { level: 1, name: url })).toBeVisible();

  // When: a description, saved with Enter
  await typeInto(page, page.getByLabel('Description (optional)'), 'Order events');
  await page.keyboard.press('Enter');

  // Then
  await expect(page.getByRole('status').filter({ hasText: 'Endpoint saved.' })).toBeFocused();

  // When: unsubscribed (no dialog: it is reversible)
  await activate(page, page.getByRole('button', { name: 'Unsubscribe order.created' }));

  // Then
  await expect(page.getByRole('status').filter({ hasText: 'Unsubscribed from order.created.' })).toBeFocused();

  // When: the signing secret rotated through its dialog
  await activate(page, page.getByRole('button', { name: 'Rotate signing secret' }));
  const rotate = page.getByRole('dialog', { name: `Rotate the signing secret of ${url}?` });
  await expectFocusRing(rotate.getByRole('button', { name: 'Cancel' }));
  await activate(page, rotate.getByRole('button', { name: 'Rotate secret' }));

  // Then: the new secret, once; "Done" dismisses it
  await expect(oneTimeSigningSecret(page)).toBeVisible();
  recordCreatedSecret((await oneTimeSigningSecret(page).textContent()) ?? '');
  await activate(page, page.getByRole('button', { name: 'Done' }));
  await expect(oneTimeSigningSecret(page)).toHaveCount(0);

  // When: the endpoint deleted through its dialog
  await activate(page, page.getByRole('button', { name: 'Delete endpoint' }));
  const removal = page.getByRole('dialog', { name: `Delete the endpoint ${url}?` });
  await expectFocusRing(removal.getByRole('button', { name: 'Cancel' }));
  await activate(page, removal.getByRole('button', { name: 'Delete endpoint' }));

  // Then: the list says so
  await page.waitForURL(new RegExp(`/projects/${setup.projectId}/endpoints\\?deleted=1$`));
  await expect(page.getByText('Endpoint deleted. Queued deliveries to it were cancelled.')).toBeVisible();
});

test('givenKeyboardOnly_whenPagingTheEndpointList_thenNextAndPreviousPagesReached', async ({ page }, testInfo) => {
  test.slow();
  // Given: 21 endpoints, one more than a page
  const setup = await projectWithKey(page, userFor(testInfo, 'keyboardPagerOwner'), 'Keyboard pager');
  const api = await machineApi(setup.apiKey);
  for (let index = 1; index <= 21; index += 1) {
    await endpointViaApi(api, `${receiver()}/hook/ok?n=${String(index).padStart(2, '0')}`, []);
  }
  await api.dispose();
  await page.goto(`/projects/${setup.projectId}/endpoints`);
  const table = page.getByRole('table', { name: 'Endpoints' });
  await expect(table.locator('tbody tr')).toHaveCount(20);
  const pager = page.getByRole('navigation', { name: 'Pagination' });

  // When: Tab reaches "Next page" past the 20 rows, and Enter follows it
  await activate(page, pager.getByRole('link', { name: 'Next page' }));

  // Then: the second page
  await page.waitForURL(/[?&]page=1&size=20#endpoint-list$/);
  await expect(table.locator('tbody tr')).toHaveCount(1);
  await expect(pager).toContainText('Page 2 of 2');

  // When: "Previous page"
  await activate(page, pager.getByRole('link', { name: 'Previous page' }));

  // Then: the first page again
  await page.waitForURL(/[?&]page=0&size=20#endpoint-list$/);
  await expect(table.locator('tbody tr')).toHaveCount(20);
  await expect(pager).toContainText('Page 1 of 2');
});

// ==================== SKIP LINK WHILE THE PAGE LOADS ====================

/**
 * The shell's binding of a Tab from main is in place (`data-pending-content-focus`, set once the
 * shell has hydrated). A Tab before that is the browser's own, a known limit (design D.1), so every
 * key sequence below starts after it.
 */
async function waitForShellBinding(page: Page): Promise<void> {
  await expect(page.locator('#main[data-pending-content-focus="bound"]')).toBeAttached();
}

/**
 * Puts the page behind a loading skeleton, as `loading.tsx` shows it while React's streaming
 * runtime holds a page back (design D.1): the page's nodes leave main's content column (all of
 * them, or all but its header with `keepHeader`) and an element with `data-loading-skeleton`, which
 * holds no control, takes their place. `showPage` puts them back, as React's reveal does. Links do
 * not prefetch, so a held navigation keeps the previous page rather than showing the skeleton, and
 * the console answers at once: the state is made in the document itself so it lasts as long as the
 * test needs.
 */
async function showSkeleton(page: Page, options: { readonly keepHeader?: boolean } = {}): Promise<void> {
  await page.evaluate((keepHeader) => {
    const column = document.querySelector('#main > div');
    if (column === null) {
      throw new Error('no content column in main');
    }
    // the page's header is the column's first element (React's boundary comments may precede it)
    const header = column.firstElementChild;
    const moved = Array.from(column.childNodes).filter((node) => !keepHeader || node !== header);
    for (const node of moved) {
      node.remove();
    }
    const skeleton = document.createElement('div');
    skeleton.setAttribute('data-loading-skeleton', '');
    column.append(skeleton);
    Object.assign(window, { hookRelayHeldPage: { column, moved, skeleton } });
  }, options.keepHeader === true);
}

async function showPage(page: Page): Promise<void> {
  await page.evaluate(() => {
    const { column, moved, skeleton } = (window as unknown as { hookRelayHeldPage: { column: Element; moved: Node[]; skeleton: Element } }).hookRelayHeldPage;
    skeleton.remove();
    column.append(...moved);
  });
}

function breadcrumbStart(page: Page): Locator {
  return page.getByRole('navigation', { name: 'Breadcrumb' }).getByRole('link', { name: 'Organizations' });
}

/** From a freshly loaded page: Tab to the skip link, Enter (focus on main), Tab. */
async function skipLinkThenTab(page: Page): Promise<void> {
  await page.keyboard.press('Tab');
  await expect(page.getByRole('link', { name: 'Skip to main content' })).toBeFocused();
  await page.keyboard.press('Enter');
  await expect(page.locator('#main')).toBeFocused();
  await page.keyboard.press('Tab');
}

test('givenPageBehindItsLoadingSkeleton_whenSkipLinkActivatedAndTabPressed_thenTabWaitsForThePageOrItsTimeLimit', async ({ page }, testInfo) => {
  // Given: an organization's overview. Playwright's clock runs while each load renders and is paused
  // before each key sequence, so the 1 s limit passes only when the test lets it (a slow CI runner
  // between the Tab and the page's return cannot end the wait)
  await signIn(page, userFor(testInfo, 'keyboardSkeleton'));
  const organizationId = await createOrganization(page, uniqueName('Keyboard skeleton'));
  const overview = `/organizations/${organizationId}`;
  const main = page.locator('#main');
  const skeleton = page.locator('#main [data-loading-skeleton]');
  const footerLink = page.locator('#main > footer').getByRole('link', { name: 'Third-party notices' });
  await page.clock.install();
  /** A fresh load, shown and bound, then the clock paused. */
  const loadThenPauseClock = async (): Promise<void> => {
    await page.clock.resume();
    await page.goto(overview);
    await waitForShellBinding(page);
    await expect(breadcrumbStart(page)).toBeVisible();
    await page.clock.pauseAt((await page.evaluate(() => Date.now())) + 1_000);
  };
  await loadThenPauseClock();
  await showSkeleton(page);

  // When: the skip link, Enter and Tab while the page is behind the skeleton
  await skipLinkThenTab(page);

  // Then: the Tab waits on main; once the page is shown, its first control has focus
  await expect(main).toBeFocused();
  await expect(skeleton).toHaveCount(1);
  await showPage(page);
  await expectFocusRing(breadcrumbStart(page));

  // When / Then: a second Tab during the wait is the browser's own, onto the footer past the skeleton
  await loadThenPauseClock();
  await showSkeleton(page);
  await skipLinkThenTab(page);
  await expect(main).toBeFocused();
  await page.keyboard.press('Tab');
  await expect(footerLink).toBeFocused();

  // When / Then: with a control of the page before the skeleton (its header), nothing waits
  await loadThenPauseClock();
  await showSkeleton(page, { keepHeader: true });
  await skipLinkThenTab(page);
  await expect(breadcrumbStart(page)).toBeFocused();

  // When / Then: a page that takes longer than the time limit (1 s): main keeps focus until then,
  // and the first control in main, the footer's link past the skeleton, then has it
  await loadThenPauseClock();
  await showSkeleton(page);
  await skipLinkThenTab(page);
  await page.clock.runFor(999);
  await expect(main).toBeFocused();
  await page.clock.runFor(1);
  await expect(footerLink).toBeFocused();
  await expect(skeleton).toHaveCount(1);
});

// ==================== SKIP LINK ON A FRESH LOAD ====================

/**
 * Rounds of fresh loads with the skip link and an immediate Tab. Before the fix about one Firefox
 * load in twelve to fifteen showed the page late; the test above proves the wait itself, so these
 * rounds check the real streamed loads end to end, whether a round needs the wait or not.
 */
const SKIP_LINK_ROUNDS = 10;

test('givenFreshlyLoadedOrganizationOverview_whenSkipLinkActivatedAndTabPressedAtOnce_thenFirstControlInMainFocused', async ({ page }, testInfo) => {
  // Given: an organization's overview, loaded afresh in every round, and a recorder of where focus
  // is after each key (on keyup, after the key's own focus move: a focusin recorder missed some
  // moves in Chromium). The page arrives behind its loading skeleton on some
  // loads, which React's streaming runtime then shows for at least 300 ms (design D.1): the
  // 2026-12-11 manual Firefox run found the Tab after the skip link on the footer's "Third-party
  // notices" then, the last control in main
  await signIn(page, userFor(testInfo, 'keyboardSkipper'));
  const organizationId = await createOrganization(page, uniqueName('Keyboard skip link'));
  await page.addInitScript(() => {
    // where focus is, as a fixed label (never an element's text)
    const focusLabel = (): string => {
      const focused = document.activeElement;
      const main = document.getElementById('main');
      if (focused === null || main === null) {
        return 'other';
      }
      if (focused.matches('a.skipLink')) {
        return 'skip-link';
      }
      if (focused === main) {
        return 'main';
      }
      if (focused === main.querySelector('nav[aria-label="Breadcrumb"] a[href]')) {
        return 'first-control';
      }
      return focused.closest('#main footer') !== null ? 'footer' : 'other';
    };
    const afterKeys: string[] = [];
    Object.assign(window, { hookRelayAfterKeys: afterKeys, hookRelayFocusLabel: focusLabel });
    document.addEventListener('keyup', () => afterKeys.push(focusLabel()), true);
  });

  // When: in each round, once the shell is bound (a Tab before that is the browser's own, design
  // D.1), Tab to the skip link, Enter and Tab, without a pause
  const rounds: string[] = [];
  for (let round = 0; round < SKIP_LINK_ROUNDS; round += 1) {
    await page.goto(`/organizations/${organizationId}`);
    await waitForShellBinding(page);
    await page.keyboard.press('Tab');
    await page.keyboard.press('Enter');
    await page.keyboard.press('Tab');
    // the Tab may wait for the page; the round ends when focus has left main
    await expect.poll(() => page.evaluate(() => document.activeElement?.id === 'main'), { message: 'focus left main after the Tab' }).toBe(false);
    const [afterTab, afterEnter, afterSecondTab] = await page.evaluate(() => (window as unknown as { hookRelayAfterKeys: string[] }).hookRelayAfterKeys);
    const final = await page.evaluate(() => (window as unknown as { hookRelayFocusLabel: () => string }).hookRelayFocusLabel());
    // right after the second Tab, focus is on the first control, or still on main while the Tab
    // waits for the page; never on the footer past it
    const held = afterSecondTab === 'main' || afterSecondTab === final ? '' : ` (after the Tab: ${afterSecondTab ?? 'none'})`;
    rounds.push(`${afterTab ?? 'none'} > ${afterEnter ?? 'none'} > ${final}${held} ${new URL(page.url()).hash}`);
  }

  // Then: every round went from the skip link to main (the address ending in #main) and then to
  // the first control in main, the breadcrumb's "Organizations"
  expect(rounds).toEqual(Array.from({ length: SKIP_LINK_ROUNDS }, () => 'skip-link > main > first-control #main'));
  await expectFocusRing(breadcrumbStart(page));
});
