import { appendFileSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

import { expect, test } from '@playwright/test';
import type { Browser, BrowserContext, Locator, Page, Response } from '@playwright/test';

/**
 * The browser steps of the delegated conductor (staging-game-day.md, section 1, Delegated conductor
 * (P11), item 3): sign-ins of gd-owner and gd-member, the console loop's cookie, the re-keying of
 * staging-deployment.md section 20, and the dashboard steps of S-A1, S-A4, S-A5, G-A2, G-A3 and the
 * cleanup. scripts/game-day/gd-browser.py runs one step per container (GD_STEP). Inputs are the
 * read-only value files under /gd/in; outputs are 0600 files under /gd/out, which gd-browser.py
 * moves into the value store. Observations go to /gd/out/report, one line each, without a value.
 * No value is ever logged, and every failure is a fixed code (GD-CODE <code>), never a message.
 * The selectors are those of the dashboard's own end-to-end suite (frontend/e2e/support.ts).
 */
const IN = '/gd/in';
const OUT = '/gd/out';
const SESSION_COOKIE = '__Host-hr_session';
const KEYCLOAK_SESSION_COOKIE = 'KEYCLOAK_SESSION';
const PERMISSION_DENIED = 'You do not have permission. Your role does not allow this action.';
const API_KEY = /^hr_live_[A-Za-z0-9]{12}_[A-Za-z0-9_-]{43}$/;
const ACCEPT_LINK = /^https:\/\/[a-z0-9.-]+\/invitations\/accept#token=hri_[A-Za-z0-9_-]{43}$/;
const UUID = '[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}';
const ORGANIZATION_PATH = new RegExp(`^/organizations/(${UUID})$`);
const PROJECT_PATH = new RegExp(`^/projects/(${UUID})$`);
const TENANT_ORGANIZATION = /^gd-tenant-[a-d]$/;

class GdFail extends Error {
  constructor(code: string) {
    super(`GD-CODE ${code}`);
    this.name = 'GdFail';
  }
}

function setting(name: string): string {
  const value = process.env[name];
  if (value === undefined || value === '') {
    throw new GdFail('missing-setting');
  }
  return value;
}

const STEP = setting('GD_STEP');
const APP = setting('GD_APP_URL');
const AUTH = setting('GD_AUTH_URL');
const AUTHORIZATION = `${AUTH}/realms/hookrelay/protocol/openid-connect/auth`;

function input(name: string): string {
  try {
    return readFileSync(join(IN, name), 'utf8').replace(/\r?\n$/, '');
  } catch {
    throw new GdFail(`missing-input-${name}`);
  }
}

function output(name: string, data: string): void {
  try {
    writeFileSync(join(OUT, name), data, { mode: 0o600, flag: 'wx' });
  } catch {
    throw new GdFail(`output-${name}`);
  }
}

/** One observation line for the evidence: names, counts, booleans and UTC times only. */
function report(line: string): void {
  appendFileSync(join(OUT, 'report'), `${line}\n`, { mode: 0o600 });
}

function utc(): string {
  return new Date().toISOString().replace(/\.\d{3}Z$/, 'Z');
}

/** Runs `body`; any failure that is not already a fixed code becomes the fixed code `code`. */
async function phase<T>(code: string, body: () => Promise<T>): Promise<T> {
  try {
    return await body();
  } catch (error) {
    if (error instanceof GdFail) {
      throw error;
    }
    throw new GdFail(code);
  }
}

interface User {
  readonly label: 'gd-owner' | 'gd-member';
  readonly address: string;
  readonly password: string;
}

function user(label: 'gd-owner' | 'gd-member'): User {
  return { label, address: input(`${label}-address`), password: input(`${label}-password`) };
}

async function context(browser: Browser, state?: string): Promise<BrowserContext> {
  return phase('new-context', () =>
    browser.newContext({
      acceptDownloads: false,
      serviceWorkers: 'block',
      ...(state === undefined ? {} : { storageState: join(IN, state) }),
    }),
  );
}

async function saveState(browserContext: BrowserContext, name: string): Promise<void> {
  const state = await phase('read-state', () => browserContext.storageState());
  output(name, JSON.stringify(state));
}

function onKeycloakForm(page: Page): Promise<boolean> {
  return page.url().startsWith(AUTH) ? page.locator('#kc-login').isVisible() : Promise.resolve(false);
}

async function submitKeycloakForm(page: Page, who: User): Promise<void> {
  await phase('keycloak-form', async () => {
    await page.locator('#username').fill(who.address);
    await page.locator('#password').fill(who.password);
    await page.locator('#kc-login').click();
  });
}

async function onDashboard(page: Page, code: string): Promise<void> {
  await phase(code, () => page.waitForURL((url) => url.origin === APP && !url.pathname.startsWith('/auth/'), { timeout: 45_000 }));
}

/** A fresh sign-in through /auth/login, up to a dashboard page. */
async function signIn(page: Page, who: User, returnTo = '/organizations'): Promise<void> {
  await phase('open-sign-in', () => page.goto(`${APP}/auth/login?returnTo=${encodeURIComponent(returnTo)}`));
  await phase('keycloak-form', () => page.waitForURL((url) => url.href.startsWith(AUTHORIZATION), { timeout: 45_000 }));
  await phase('keycloak-form', () => expect(page.locator('#kc-login')).toBeVisible());
  await submitKeycloakForm(page, who);
  await onDashboard(page, 'sign-in-not-completed');
}

/** Opens a dashboard path with a stored session; signs in again when the session has ended. */
async function open(page: Page, who: User | undefined, path: string, code: string): Promise<void> {
  await phase(code, () => page.goto(`${APP}${path}`));
  await phase(code, () => page.waitForLoadState('load'));
  if (new URL(page.url()).origin !== APP || new URL(page.url()).pathname.startsWith('/auth/')) {
    await phase(code, () => page.waitForURL((url) => url.origin === APP && !url.pathname.startsWith('/auth/') || url.href.startsWith(AUTH), { timeout: 45_000 }));
    if (await onKeycloakForm(page)) {
      if (who === undefined) {
        throw new GdFail('password-prompt');
      }
      await submitKeycloakForm(page, who);
      report(`${who.label}: signed in again (the stored session had ended)`);
    }
    await onDashboard(page, code);
    if (new URL(page.url()).pathname !== path.split('?')[0]) {
      await phase(code, () => page.goto(`${APP}${path}`));
    }
  }
}

async function organizationNames(page: Page): Promise<string[]> {
  if (new URL(page.url()).pathname === '/onboarding') {
    return [];
  }
  const table = page.getByRole('table', { name: 'Your organizations' });
  await phase('organizations-list', () => expect(table).toBeVisible());
  return phase('organizations-list', () => table.getByRole('link').allTextContents());
}

function reportOrganizations(who: User, names: readonly string[]): void {
  const tenants = names.filter((name) => TENANT_ORGANIZATION.test(name)).sort();
  report(`${who.label}: organizations ${tenants.length === 0 ? 'none of gd-tenant-a to d' : tenants.join(' ')}; others: ${names.length - tenants.length}`);
}

async function organizationId(page: Page, who: User | undefined, name: string): Promise<string> {
  await open(page, who, '/organizations', 'open-organizations');
  const link = page.getByRole('table', { name: 'Your organizations' }).getByRole('link', { name, exact: true });
  await phase(`find-${name}`, () => expect(link).toHaveCount(1));
  const id = ORGANIZATION_PATH.exec((await phase(`find-${name}`, () => link.getAttribute('href'))) ?? '')?.[1];
  if (id === undefined) {
    throw new GdFail(`find-${name}`);
  }
  return id;
}

async function projectId(page: Page, who: User, organization: string, name: string): Promise<string> {
  await open(page, who, `/organizations/${organization}`, 'open-organization');
  const link = page.getByRole('table', { name: 'Projects' }).getByRole('link', { name, exact: true });
  await phase(`find-${name}`, () => expect(link).toHaveCount(1));
  const id = PROJECT_PATH.exec((await phase(`find-${name}`, () => link.getAttribute('href'))) ?? '')?.[1];
  if (id === undefined) {
    throw new GdFail(`find-${name}`);
  }
  return id;
}

function oneTimeSecret(page: Page): Locator {
  return page.locator('code', { hasText: /^hr_live_[A-Za-z0-9]{12}_[A-Za-z0-9_-]{43}$/ });
}

async function openKeyForm(page: Page): Promise<void> {
  const toggle = page.locator('button[aria-controls="create-api-key"]');
  await phase('key-form', async () => {
    if ((await toggle.getAttribute('aria-expanded')) !== 'true') {
      await toggle.click();
    }
    await expect(page.getByLabel('Key name')).toBeVisible();
  });
}

/**
 * Whether `locator` becomes visible within the assertion timeout. The dashboard's routes show a loading
 * state first and reveal the streamed content after the load event, so a single isVisible() or count()
 * right after open() can read the page too early.
 */
async function appears(locator: Locator): Promise<boolean> {
  return expect(locator.first()).toBeVisible().then(() => true, () => false);
}

function memberRow(page: Page, address: string): Locator {
  return page.getByRole('table', { name: 'Members' }).getByRole('row').filter({ hasText: address });
}

// ==================== steps ====================

async function signInStep(browser: Browser, label: 'gd-owner' | 'gd-member', save: boolean): Promise<void> {
  const who = user(label);
  const browserContext = await context(browser);
  const page = await browserContext.newPage();
  await signIn(page, who);
  await phase('dashboard-page', () => page.waitForLoadState('load'));
  if (await page.getByText('Verify your email').count() > 0) {
    throw new GdFail('email-verification-page');
  }
  reportOrganizations(who, await organizationNames(page));
  if (save) {
    const cookies = await phase('read-state', () => browserContext.cookies(APP));
    const session = cookies.find((cookie) => cookie.name === SESSION_COOKIE);
    if (session === undefined || !/^[A-Za-z0-9._~+/=-]{16,4096}$/.test(session.value)) {
      throw new GdFail('no-session-cookie');
    }
    await saveState(browserContext, `state-${label}`);
    if (label === 'gd-owner') {
      output('cookie-gd-owner', session.value);
    }
  }
  report(`${label}: signed in at ${utc()}`);
  await browserContext.close();
}

async function rekey(browser: Browser): Promise<void> {
  const owner = user('gd-owner');
  const browserContext = await context(browser, 'state-gd-owner');
  const page = await browserContext.newPage();
  const stamp = utc().replace(/[-:]/g, '').slice(0, 13);
  for (const tenant of setting('GD_TENANTS').split(',')) {
    if (!/^[a-d]$/.test(tenant)) {
      throw new GdFail('tenant');
    }
    const project = await projectId(page, owner, await organizationId(page, owner, `gd-tenant-${tenant}`), `gd-${tenant}`);
    await open(page, owner, `/projects/${project}/api-keys`, 'open-api-keys');
    await phase('api-keys-page', () => expect(page.getByRole('heading', { level: 1, name: 'API keys' })).toBeVisible());
    let revoked = 0;
    for (;;) {
      const revoke = page.getByRole('table', { name: 'API keys' }).getByRole('button', { name: /^Revoke / });
      const count = await phase('api-keys-page', () => revoke.count());
      if (count === 0) {
        break;
      }
      if (revoked >= 10) {
        throw new GdFail('too-many-keys');
      }
      await phase(`revoke-key-${tenant}`, async () => {
        await revoke.first().click();
        const dialog = page.getByRole('dialog', { name: /^Revoke API key / });
        await dialog.getByRole('button', { name: 'Revoke key' }).click();
        await expect(page.getByRole('status').filter({ hasText: / revoked\.$/ })).toBeVisible();
        await expect(revoke).toHaveCount(count - 1);
      });
      revoked += 1;
    }
    await openKeyForm(page);
    await phase(`create-key-${tenant}`, async () => {
      await page.getByLabel('Key name').fill(`gd-${tenant}-${stamp}`);
      await page.getByRole('region', { name: 'Create an API key' }).getByRole('button', { name: 'Create key' }).click();
      await expect(oneTimeSecret(page)).toBeVisible();
    });
    const secret = (await phase(`create-key-${tenant}`, () => oneTimeSecret(page).textContent())) ?? '';
    if (!API_KEY.test(secret)) {
      throw new GdFail(`create-key-${tenant}`);
    }
    output(`key-${tenant}`, secret);
    await phase(`create-key-${tenant}`, () => page.getByRole('button', { name: 'Done' }).click());
    report(`key-${tenant}: ${revoked} revoked, 1 created at ${utc()}`);
  }
  await saveState(browserContext, 'state-gd-owner');
  await browserContext.close();
}

async function sa4Invite(browser: Browser): Promise<void> {
  const owner = user('gd-owner');
  const member = input('gd-member-address');
  const browserContext = await context(browser, 'state-gd-owner');
  const page = await browserContext.newPage();
  const organization = await organizationId(page, owner, 'gd-tenant-a');
  await open(page, owner, `/organizations/${organization}/invitations`, 'open-invitations');
  await phase('create-invitation', async () => {
    await page.getByLabel('Email address').fill(member);
    await page.getByLabel('Role', { exact: true }).selectOption({ label: 'Developer' });
    await page.getByRole('button', { name: 'Create invitation' }).click();
    await expect(page.getByRole('status').filter({ hasText: 'Invitation sent to' })).toBeVisible();
  });
  report(`S-A4: invitation of gd-member to gd-tenant-a as developer created at ${utc()}`);
  await saveState(browserContext, 'state-gd-owner');
  await browserContext.close();
}

async function sa4Accept(browser: Browser): Promise<void> {
  const member = user('gd-member');
  const link = input('link-invitation');
  if (!ACCEPT_LINK.test(link) || new URL(link).origin !== APP) {
    throw new GdFail('invitation-link');
  }
  const browserContext = await context(browser);
  const page = await browserContext.newPage();
  await phase('open-invitation', () => page.goto(link));
  await phase('keycloak-form', () => page.waitForURL((url) => url.href.startsWith(AUTHORIZATION), { timeout: 45_000 }));
  await submitKeycloakForm(page, member);
  await phase('accept-page', async () => {
    await page.waitForURL(`${APP}/invitations/accept`, { timeout: 45_000 });
    await expect(page.getByRole('heading', { level: 1, name: 'Join this organization?' })).toBeVisible();
    await page.getByRole('button', { name: 'Accept invitation' }).click();
    await page.waitForURL((url) => ORGANIZATION_PATH.test(url.pathname), { timeout: 45_000 });
  });
  report(`S-A4: gd-member accepted the invitation at ${utc()}`);
  await saveState(browserContext, 'state-gd-member');
  await browserContext.close();
}

async function sa4Lower(browser: Browser): Promise<void> {
  const owner = user('gd-owner');
  const member = user('gd-member');
  const ownerContext = await context(browser, 'state-gd-owner');
  const memberContext = await context(browser, 'state-gd-member');
  const ownerPage = await ownerContext.newPage();
  const memberPage = await memberContext.newPage();
  const organization = await organizationId(ownerPage, owner, 'gd-tenant-a');
  const project = await projectId(ownerPage, owner, organization, 'gd-a');
  // the member's write form is open while the member is still a developer
  await open(memberPage, member, `/projects/${project}/api-keys`, 'member-api-keys');
  await openKeyForm(memberPage);
  await phase('member-key-form', () => memberPage.getByLabel('Key name').fill('gd-sa4-write-check'));
  await open(ownerPage, owner, `/organizations/${organization}/members`, 'open-members');
  await phase('lower-role', async () => {
    const row = memberRow(ownerPage, member.address);
    await expect(row).toHaveCount(1);
    await row.getByRole('combobox').selectOption({ label: 'Viewer' });
    await row.getByRole('button', { name: /^Save \(Role of / }).click();
    const dialog = ownerPage.getByRole('dialog', { name: /role to Viewer\?$/ });
    await dialog.getByRole('button', { name: 'Change role' }).click();
    await expect(ownerPage.getByRole('status').filter({ hasText: /is now Viewer\.$/ })).toBeVisible();
  });
  report(`S-A4: gd-member lowered to viewer at ${utc()}`);
  await phase('member-write', () =>
    memberPage.getByRole('region', { name: 'Create an API key' }).getByRole('button', { name: 'Create key' }).click(),
  );
  const refused = await phase('member-write', async () => {
    await expect(memberPage.getByText(PERMISSION_DENIED).or(oneTimeSecret(memberPage)).first()).toBeVisible();
    return (await oneTimeSecret(memberPage).count()) === 0;
  });
  if (!refused) {
    output('unexpected-key', (await oneTimeSecret(memberPage).textContent()) ?? '');
    throw new GdFail('member-write-not-refused');
  }
  report(`S-A4: gd-member's write after the lowering refused (permission) at ${utc()}`);
  await saveState(ownerContext, 'state-gd-owner');
  await saveState(memberContext, 'state-gd-member');
  await ownerContext.close();
  await memberContext.close();
}

async function sa4Remove(browser: Browser): Promise<void> {
  const owner = user('gd-owner');
  const member = user('gd-member');
  const ownerContext = await context(browser, 'state-gd-owner');
  const memberContext = await context(browser, 'state-gd-member');
  const ownerPage = await ownerContext.newPage();
  const memberPage = await memberContext.newPage();
  const organization = await organizationId(ownerPage, owner, 'gd-tenant-a');
  await open(ownerPage, owner, `/organizations/${organization}/members`, 'open-members');
  await phase('remove-member', async () => {
    const row = memberRow(ownerPage, member.address);
    await expect(row).toHaveCount(1);
    await row.getByRole('button', { name: /^Remove / }).click();
    const dialog = ownerPage.getByRole('dialog', { name: /^Remove .* from gd-tenant-a\?$/ });
    await dialog.getByRole('button', { name: 'Remove member' }).click();
    await expect(ownerPage.getByRole('status').filter({ hasText: /was removed\.$/ })).toBeVisible();
  });
  report(`S-A4: gd-member removed from gd-tenant-a at ${utc()}`);
  await open(memberPage, member, `/organizations/${organization}`, 'member-organization');
  const notFound = await appears(memberPage.getByRole('heading', { level: 1, name: 'Page not found' }));
  report(`S-A4: gd-member's next page of gd-tenant-a: ${notFound ? 'not found' : 'NOT the not-found page'}`);
  await open(ownerPage, owner, `/organizations/${organization}/audit`, 'open-audit');
  const changes = ownerPage.getByRole('table', { name: 'Changes, newest first' }).locator('tbody tr');
  const roleChanges = changes.filter({ hasText: "Changed a member's role" });
  const removals = changes.filter({ hasText: 'Removed a member' });
  const recorded = (await appears(roleChanges)) && (await appears(removals));
  const lowered = await phase('audit', () => roleChanges.count());
  const removed = await phase('audit', () => removals.count());
  report(`S-A4: audit log of gd-tenant-a: role changes ${lowered}, removals ${removed}`);
  await saveState(ownerContext, 'state-gd-owner');
  await ownerContext.close();
  await memberContext.close();
  if (!notFound || !recorded || lowered < 1 || removed < 1) {
    throw new GdFail('sa4-observation');
  }
}

async function deactivate(browser: Browser): Promise<void> {
  const owner = user('gd-owner');
  const browserContext = await context(browser, 'state-gd-owner');
  const page = await browserContext.newPage();
  for (const name of setting('GD_ORGANIZATIONS').split(',')) {
    if (!TENANT_ORGANIZATION.test(name)) {
      throw new GdFail('organization');
    }
    const organization = await organizationId(page, owner, name);
    await open(page, owner, `/organizations/${organization}/settings`, 'open-settings');
    const result = page.getByRole('status').filter({ hasText: `${name} is deactivated.` });
    await phase(`deactivate-${name}`, async () => {
      await page.getByLabel(`Type the organization name, ${name}, to confirm`).fill(name);
      await page.getByRole('button', { name: 'Deactivate organization' }).click();
      await expect(result).toBeVisible();
    });
    const at = utc();
    const counts = /(\d+) API keys? and (\d+) invitations? were revoked/.exec((await result.textContent()) ?? '');
    report(`${name}: deactivated at ${at}; ${counts ? `${counts[1]} API keys and ${counts[2]} invitations revoked` : 'counts not shown'}`);
  }
  await saveState(browserContext, 'state-gd-owner');
  await browserContext.close();
}

async function ga3Check(browser: Browser): Promise<void> {
  const browserContext = await context(browser, 'state-gd-owner');
  const page = await browserContext.newPage();
  const keycloakSession = async (): Promise<string | undefined> =>
    (await browserContext.cookies(`${AUTH}/realms/hookrelay/`)).find((cookie) => cookie.name === KEYCLOAK_SESSION_COOKIE)?.value;
  const before = await keycloakSession();
  let throughKeycloak = false;
  const watch = (response: Response): void => {
    if (response.url().startsWith(AUTHORIZATION)) {
      throughKeycloak = true;
    }
  };
  page.on('response', watch);
  // no user: a Keycloak password form on the way fails the step (P8: re-sign-in without a password prompt)
  await open(page, undefined, '/organizations', 'ga3-next-page');
  await phase('ga3-dashboard', () => expect(page.getByRole('heading', { level: 1, name: 'Your organizations' })).toBeVisible());
  await phase('ga3-account-console', async () => {
    await page.goto(`${AUTH}/realms/hookrelay/account`);
    await page.waitForLoadState('load');
  });
  const accountSignedIn = new URL(page.url()).pathname.startsWith('/realms/hookrelay/account') && !(await onKeycloakForm(page));
  page.off('response', watch);
  const after = await keycloakSession();
  const same = before !== undefined && before === after;
  report(`G-A3: next page through Keycloak ${throughKeycloak ? 'yes' : 'no'}; no password prompt; dashboard page shown; `
    + `account console signed in ${accountSignedIn ? 'yes' : 'no'}; same Keycloak session ${same ? 'yes' : 'no'} at ${utc()}`);
  await saveState(browserContext, 'state-gd-owner');
  await browserContext.close();
  if (!throughKeycloak || !accountSignedIn || !same) {
    throw new GdFail('ga3-observation');
  }
}

async function ga2AdminConsole(browser: Browser): Promise<void> {
  const consoleUrl = setting('GD_ADMIN_CONSOLE_URL');
  const browserContext = await context(browser);
  const page = await browserContext.newPage();
  await phase('admin-console', () => page.goto(consoleUrl));
  await phase('admin-sign-in-form', () => expect(page.locator('#kc-login')).toBeVisible({ timeout: 60_000 }));
  await phase('admin-sign-in', async () => {
    await page.locator('#username').fill('tmp-admin');
    await page.locator('#password').fill(input('kc-admin-password'));
    await page.locator('#kc-login').click();
  });
  await phase('admin-console-loaded', async () => {
    await page.waitForURL((url) => url.href.startsWith(consoleUrl), { timeout: 60_000 });
    await expect(page.locator('#kc-login')).toHaveCount(0);
    await expect(page.getByRole('navigation').first()).toBeVisible({ timeout: 60_000 });
  });
  report(`G-A2: admin console signed in as tmp-admin at ${utc()}`);
  await browserContext.close();
}

async function deleteAccount(browser: Browser, label: 'gd-owner' | 'gd-member'): Promise<void> {
  const who = user(label);
  const browserContext = await context(browser, `state-${label}`);
  const page = await browserContext.newPage();
  await open(page, who, '/account', 'open-account');
  await phase('delete-account', async () => {
    await page.getByLabel('Type delete my account to confirm').fill('delete my account');
    await page.getByRole('button', { name: 'Delete my account' }).click();
    await page.waitForURL(`${APP}/signed-out`, { timeout: 45_000 });
    await expect(page.getByRole('heading', { level: 1, name: 'You are signed out' })).toBeVisible();
  });
  report(`${label}: account deleted at ${utc()}`);
  await browserContext.close();
}

const STEPS: Record<string, (browser: Browser) => Promise<void>> = {
  'sign-in-owner': (browser) => signInStep(browser, 'gd-owner', true),
  'sign-in-member': (browser) => signInStep(browser, 'gd-member', true),
  'sa1-new-sign-in': (browser) => signInStep(browser, 'gd-owner', false),
  rekey,
  'sa4-invite': sa4Invite,
  'sa4-accept': sa4Accept,
  'sa4-lower': sa4Lower,
  'sa4-remove': sa4Remove,
  deactivate,
  'ga3-check': ga3Check,
  'ga2-admin-console': ga2AdminConsole,
  'delete-account-owner': (browser) => deleteAccount(browser, 'gd-owner'),
  'delete-account-member': (browser) => deleteAccount(browser, 'gd-member'),
};

test(STEP, async ({ browser }) => {
  const step = STEPS[STEP];
  if (step === undefined) {
    throw new GdFail('unknown-step');
  }
  await step(browser);
});
