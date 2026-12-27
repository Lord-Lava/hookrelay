import { randomBytes } from 'node:crypto';
import { appendFileSync, readdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';

import AxeBuilder from '@axe-core/playwright';
import { expect } from '@playwright/test';
import type { APIRequestContext, APIResponse, Browser, BrowserContext, Locator, Page, Response, TestInfo } from '@playwright/test';

import { newestInvitationLink } from './mailbox.ts';
import type { DeliveredEmail, InvitationEmailQuery } from './mailbox.ts';
import { serveOnce, snapshotDocument, snapshotUrl } from './snapshot.ts';

/** The hosts of the end-to-end stack (deploy/compose.smoke.yml, Caddyfile.smoke). */
export const DASHBOARD = 'https://app.localhost';
export const SIGN_IN_HOST = 'https://auth.localhost';
export const API_HOST = 'https://api.localhost';
/**
 * Attacker pages for the Origin check (Playwright serves them; nothing listens there). Production's
 * app.<domain> and api.<domain> are one site, so a page of the API host's origin may send the session
 * cookie with a forged POST. *.localhost hosts are not one site (localhost is a public suffix), but
 * SameSite ignores the port: the dashboard's own host on another port is cross-origin and same-site.
 */
export const SAME_SITE_ORIGIN = 'https://app.localhost:8443';
/** Another site: SameSite=Lax withholds the session cookie from its cross-site POST. */
export const CROSS_SITE_ORIGIN = 'https://evil.localhost';
export const AUTHORIZATION_ENDPOINT = `${SIGN_IN_HOST}/realms/hookrelay/protocol/openid-connect/auth`;
export const SESSION_COOKIE = '__Host-hr_session';
/** The theme preference (decision #71): a host-only, HttpOnly cookie that only the server reads. */
export const THEME_COOKIE = '__Host-hr_theme';
/**
 * A protected page every signed-in user can open whatever their memberships: `/onboarding` (step
 * F.4; it replaced F.3's `/auth-check` placeholder). The `primary` users never create an
 * organization, so `/organizations` sends them here and the heading is the first-use one.
 */
export const PROTECTED_PAGE = '/onboarding';
export const PROTECTED_HEADING = 'Create your organization';
/** A compact JWS (header.payload.signature): an access, refresh or ID token. */
export const JWT_PATTERN = /eyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]+/;
export const ORGANIZATION_URL = /\/organizations\/([0-9a-f-]{36})(?:\?joined=1)?$/;
export const PROJECT_URL = /\/projects\/([0-9a-f-]{36})$/;

/** The browser projects of playwright.config.ts; each has its own set of users. */
export const PROJECTS = ['chromium', 'firefox'] as const;

/**
 * The users of one browser project (e2e/global-setup.ts). `primary` signs in for the F.3 journeys
 * and never joins an organization; `newcomer` has no membership until its onboarding test; the
 * others are the roles of the F.4 journeys, each test with its own owner, because one user may
 * create at most five organizations a day (docs/AUTH_PLAN.md A.8). The F.5 journeys add the owners
 * and members of the project and API-key tests, the F.6 journeys those of the endpoint, delivery and
 * event tests (each owner creates at most four organizations). The F.7 journeys add their own users:
 * a destructive test deletes only a user created for it (`deleter`, `deletionPending`,
 * `deletionDelayed`), so no other test's user is affected. `deletionPending`'s address is the one
 * the stack's Keycloak admin fault proxy fails once for (scripts/verify-dashboard-e2e.py
 * FAULT_EMAILS), so its deletion is pending; `deletionDelayed`'s address has a delayed lookup and a
 * delayed first DELETE 503 (DELAY_DELETE_EMAILS) so the combined sequence exceeds the BFF's 5 s
 * default timeout and completes within the deletion deadline.
 * `auditPaging` joins the harness's audit paging organization as an admin through its seeded
 * invitation (FRONTEND_PLAN F.7 J, review T2).
 */
export const USER_LABELS = [
  'primary',
  'newcomer',
  'inviter',
  'invitee',
  'stranger',
  'viewerOwner',
  'viewer',
  'adminOwner',
  'admin',
  'paging',
  'auditor',
  'originOwner',
  'clockOwner',
  'unverified',
  'narrowOwner',
  'keysOwner',
  'developer',
  'revoker',
  'keysViewerOwner',
  'keysViewer',
  'projectOwner',
  'keysAuditor',
  'keysNarrowOwner',
  'endpointsOwner',
  'endpointsDeveloper',
  'endpointsPagingOwner',
  'payloadOwner',
  'replayOwner',
  'deliveriesViewerOwner',
  'deliveriesViewer',
  'deliveriesPagingOwner',
  'operationsAuditor',
  'operationsNarrowOwner',
  'deletionOwner',
  'deleter',
  'deletionPending',
  'deletionDelayed',
  'soleOwner',
  'accountKeeper',
  'accountUnverified',
  'deactivationOwner',
  'deactivationAdmin',
  'auditOwner',
  'auditAdmin',
  'auditDeveloper',
  'auditPaging',
  // F.9: the accessibility, keyboard, header and idle-warning journeys, each test with its own user
  'a11yOwner',
  'a11yInvitee',
  'a11yUnverified',
  'a11yStatesOwner',
  'a11yOperationsOwner',
  'a11yMotionOwner',
  'keyboardNewcomer',
  'keyboardInviter',
  'keyboardInvitee',
  'keyboardSettingsOwner',
  'keyboardProjectOwner',
  'keyboardEndpointsOwner',
  'keyboardDeliveriesOwner',
  'keyboardAuditOwner',
  'keyboardDeactivationOwner',
  'keyboardDeleter',
  'headersOwner',
  'thirdPartyOwner',
  'idleExtender',
  'idleAbsolute',
  'idleNavigator',
  'idleBeyondAbsolute',
  'idleClockAhead',
  'idleClockBehind',
  'idleRearm',
  'idleSleeper',
  'idleBfcache',
  'idleWatchdog',
  'idleAxe',
  // F.9 review fixes: the overlay scans and the further keyboard journeys
  'a11yOverlayOwner',
  'a11yOverlayMember',
  'keyboardRevoker',
  'keyboardLeaver',
  'keyboardEndpointEditor',
  'keyboardPagerOwner',
  // F.9 PR review fixes: the truncated values of a real list and Escape on the idle warning
  'a11yTruncationOwner',
  'idleEscape',
  'idleUnconfirmedEscape',
  // 2026-12-11: the skip link followed at once by Tab on freshly loaded pages
  'keyboardSkipper',
  'keyboardSkeleton',
  // 2026-12-14: the dark-first themes (decisions #70 and #71), e2e/theme.spec.ts
  'themeKeyboard',
  'themeNoScript',
  'themeSystem',
  'themeAxeOwner',
  'themeGlyphOwner',
] as const;

export type UserLabel = (typeof USER_LABELS)[number];

export interface TestUser {
  readonly email: string;
  readonly password: string;
  /** Keycloak's `name` claim, which the backend stores as the display name. */
  readonly name: string;
}

export type TestUsers = Readonly<Record<string, Readonly<Record<UserLabel, TestUser>>>>;

/** A setting that scripts/verify-dashboard-e2e.py passes to the Playwright run; never printed. */
export function requiredEnvironment(name: string): string {
  const value = process.env[name];
  if (value === undefined || value === '') {
    throw new Error(`${name} is not set (scripts/verify-dashboard-e2e.py sets it)`);
  }
  return value;
}

/** The file that global-setup.ts writes, outside the repository (HOOKRELAY_E2E_USERS_FILE). */
export function usersFile(): string {
  return requiredEnvironment('HOOKRELAY_E2E_USERS_FILE');
}

/** The harness's paging seed (HOOKRELAY_E2E_PAGING_FILE): address, token and member names per project. */
export function pagingFile(): string {
  return requiredEnvironment('HOOKRELAY_E2E_PAGING_FILE');
}

/**
 * An access token of the temporary master-realm administrator that verify-dashboard-e2e.py
 * creates (its password is read from a file, never from the environment or an argument), for the
 * Keycloak Admin REST API on the internal edge network (HOOKRELAY_E2E_KEYCLOAK_URL).
 */
export async function adminToken(keycloak: string): Promise<string> {
  const password = readFileSync(requiredEnvironment('HOOKRELAY_E2E_ADMIN_PASSWORD_FILE'), 'utf8').trim();
  const response = await fetch(`${keycloak}/realms/master/protocol/openid-connect/token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'password',
      client_id: 'admin-cli',
      username: requiredEnvironment('HOOKRELAY_E2E_ADMIN_USER'),
      password,
    }),
    signal: AbortSignal.timeout(15_000),
  });
  const body: unknown = await response.json();
  const token = typeof body === 'object' && body !== null ? (body as Record<string, unknown>)['access_token'] : undefined;
  if (response.status !== 200 || typeof token !== 'string') {
    throw new Error(`the master-realm administrator could not sign in (HTTP ${response.status})`);
  }
  return token;
}

/** A call of the hookrelay realm's Admin REST API; fails the test on any status other than `expected`. */
async function adminCall(path: string, init: RequestInit, expected: number): Promise<unknown> {
  const keycloak = requiredEnvironment('HOOKRELAY_E2E_KEYCLOAK_URL');
  const token = await adminToken(keycloak);
  const response = await fetch(`${keycloak}/admin/realms/hookrelay${path}`, {
    ...init,
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
    signal: AbortSignal.timeout(15_000),
  });
  if (response.status !== expected) {
    throw new Error(`Keycloak Admin REST API ${init.method ?? 'GET'} ${path.split('?')[0]} answered HTTP ${response.status}`);
  }
  return expected === 200 ? ((await response.json()) as unknown) : undefined;
}

function idOf(list: unknown, what: string): string {
  const first: unknown = Array.isArray(list) ? list[0] : undefined;
  const id = typeof first === 'object' && first !== null ? (first as Record<string, unknown>)['id'] : undefined;
  if (typeof id !== 'string') {
    throw new Error(`Keycloak has no ${what}`);
  }
  return id;
}

/** Sets a test user's `emailVerified` in Keycloak; the next token issued for the user carries it. */
export async function setEmailVerified(user: TestUser, verified: boolean): Promise<void> {
  const users = await adminCall(`/users?exact=true&email=${encodeURIComponent(user.email)}`, { method: 'GET' }, 200);
  const id = idOf(users, 'user with the test address');
  // The whole representation goes back: the realm's user profile validates every attribute of an update.
  const representation = (await adminCall(`/users/${id}`, { method: 'GET' }, 200)) as Record<string, unknown>;
  await adminCall(`/users/${id}`, { method: 'PUT', body: JSON.stringify({ ...representation, emailVerified: verified }) }, 204);
}

const KEYCLOAK_ID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

/** A test user's Keycloak user ID, or null when Keycloak has no such user (deleted, F.7). */
export async function keycloakUserId(user: TestUser): Promise<string | null> {
  const users = await adminCall(`/users?exact=true&email=${encodeURIComponent(user.email)}`, { method: 'GET' }, 200);
  const first: unknown = Array.isArray(users) ? users[0] : undefined;
  if (first === undefined) {
    return null;
  }
  const id = typeof first === 'object' && first !== null ? (first as Record<string, unknown>)['id'] : undefined;
  if (typeof id !== 'string' || !KEYCLOAK_ID.test(id)) {
    throw new Error('Keycloak answered a user without a usable ID');
  }
  return id;
}

/**
 * Ends every Keycloak SSO session of the user (Admin REST API `POST /users/{id}/logout`), so the next
 * sign-in shows Keycloak's form instead of signing in silently (F.9 idle tests).
 */
export async function endKeycloakSessions(user: TestUser): Promise<void> {
  const id = await keycloakUserId(user);
  if (id === null) {
    throw new Error('Keycloak has no user with the test address');
  }
  await adminCall(`/users/${id}/logout`, { method: 'POST' }, 204);
}

/** How many SSO sessions Keycloak holds for the user (Admin REST API `GET /users/{id}/sessions`). */
export async function keycloakSessionCount(id: string): Promise<number> {
  if (!KEYCLOAK_ID.test(id)) {
    throw new Error('not a Keycloak user ID');
  }
  const sessions = await adminCall(`/users/${id}/sessions`, { method: 'GET' }, 200);
  if (!Array.isArray(sessions)) {
    throw new Error('Keycloak answered sessions that are not a list');
  }
  return sessions.length;
}

const DASHBOARD_CLIENT = 'hookrelay-dashboard';
const ACCESS_TOKEN_LIFESPAN = 'access.token.lifespan';

/**
 * Sets the dashboard client's access-token lifespan (seconds) and returns the function that puts
 * the previous value back. Below the dashboard's 30-second refresh window, every render refreshes
 * the session's access token, so a change of the user in Keycloak reaches the backend at once
 * instead of after the realm's 5 minutes. Tests run one at a time (playwright.config.ts), so no
 * other test sees the change while it lasts.
 */
export async function setDashboardAccessTokenLifespan(seconds: number): Promise<() => Promise<void>> {
  const clients = await adminCall(`/clients?clientId=${DASHBOARD_CLIENT}`, { method: 'GET' }, 200);
  const id = idOf(clients, `client ${DASHBOARD_CLIENT}`);
  const client = (await adminCall(`/clients/${id}`, { method: 'GET' }, 200)) as { attributes?: Record<string, string> };
  const attributes = client.attributes ?? {};
  const previous = attributes[ACCESS_TOKEN_LIFESPAN];
  const put = (value: string | undefined): Promise<unknown> => {
    const next = { ...attributes };
    if (value === undefined) {
      delete next[ACCESS_TOKEN_LIFESPAN];
    } else {
      next[ACCESS_TOKEN_LIFESPAN] = value;
    }
    return adminCall(`/clients/${id}`, { method: 'PUT', body: JSON.stringify({ ...client, attributes: next }) }, 204);
  };
  await put(String(seconds));
  const current = async (): Promise<string | undefined> =>
    ((await adminCall(`/clients/${id}`, { method: 'GET' }, 200)) as { attributes?: Record<string, string> }).attributes?.[ACCESS_TOKEN_LIFESPAN];
  return async () => {
    // An empty lifespan is Keycloak's "not set": the realm's default applies again. Should Keycloak
    // keep the shortened value instead, the realm's own lifespan is set explicitly (the same
    // behaviour); a lifespan that is still short fails the test rather than the tests after it.
    await put(previous ?? '');
    if ((await current()) === String(seconds)) {
      const realm = (await adminCall('', { method: 'GET' }, 200)) as { accessTokenLifespan?: number };
      await put(String(realm.accessTokenLifespan ?? 300));
    }
    expect(await current(), 'the dashboard client\'s access-token lifespan was not restored').not.toBe(String(seconds));
  };
}

function isUser(value: unknown): value is TestUser {
  if (typeof value !== 'object' || value === null) {
    return false;
  }
  const record = value as Record<string, unknown>;
  return typeof record['email'] === 'string' && typeof record['password'] === 'string' && typeof record['name'] === 'string';
}

/** The user `label` of the test's browser project, so the two projects' Keycloak sessions never meet. */
export function userFor(testInfo: TestInfo, label: UserLabel = 'primary'): TestUser {
  const parsed: unknown = JSON.parse(readFileSync(usersFile(), 'utf8'));
  const set = typeof parsed === 'object' && parsed !== null ? (parsed as Record<string, unknown>)[testInfo.project.name] : undefined;
  const user = typeof set === 'object' && set !== null ? (set as Record<string, unknown>)[label] : undefined;
  if (!isUser(user)) {
    throw new Error(`${usersFile()} has no ${label} user for ${testInfo.project.name}`);
  }
  return user;
}

export interface PagingSeed {
  readonly email: string;
  readonly token: string;
  readonly organizationName: string;
  /** The seeded members' display names in join order. */
  readonly members: readonly string[];
}

/** The harness's audit paging organization of a browser project (scripts/verify-dashboard-e2e.py audit_seed). */
export interface AuditPagingSeed {
  readonly email: string;
  readonly token: string;
  readonly organizationId: string;
  readonly organizationName: string;
  /** The project of the 55 seeded events, and the other project of two. */
  readonly projectId: string;
  readonly projectName: string;
  readonly otherProjectName: string;
  /** The widest row's actor: an email of 320 characters (the contract's maximum). */
  readonly wideActorEmail: string;
}

export function auditPagingSeedFor(testInfo: TestInfo): AuditPagingSeed {
  const seed = pagingSeedFor(testInfo) as PagingSeed & { readonly audit?: AuditPagingSeed };
  if (seed.audit === undefined) {
    throw new Error(`${pagingFile()} has no audit seed for ${testInfo.project.name}`);
  }
  return seed.audit;
}

export function pagingSeedFor(testInfo: TestInfo): PagingSeed {
  const parsed = JSON.parse(readFileSync(pagingFile(), 'utf8')) as Record<string, PagingSeed | undefined>;
  const seed = parsed[testInfo.project.name];
  if (seed === undefined) {
    throw new Error(`${pagingFile()} has no seed for ${testInfo.project.name}`);
  }
  return seed;
}

/**
 * Records a secret a test created, an API key or an endpoint's signing secret (HOOKRELAY_E2E_SECRETS_FILE,
 * a file of the harness's state directory), so that scripts/verify-dashboard-e2e.py checks that no
 * container log holds it.
 */
export function recordCreatedSecret(secret: string): void {
  appendFileSync(requiredEnvironment('HOOKRELAY_E2E_SECRETS_FILE'), `${secret}\n`, { mode: 0o600 });
}

/** A unique, recognisable name for an organization a test creates. */
export function uniqueName(prefix: string): string {
  return `${prefix} ${randomBytes(3).toString('hex')}`;
}

/** A second browser context (another person) with the options of the project's own context. */
export function newPersonContext(browser: Browser): Promise<BrowserContext> {
  return browser.newContext({ baseURL: DASHBOARD, ignoreHTTPSErrors: true });
}

/**
 * At most this many refusals by the sign-in limit per sign-in: a refused attempt waits for the
 * bucket's next token, and a flow takes at most two (the stash, then `/auth/login`).
 */
const SIGN_IN_ATTEMPTS = 6;
/** The longest Retry-After the dashboard's sign-in bucket can answer (one token at 30 per minute is 2 s). */
const RETRY_AFTER_MAX_SECONDS = 60;
/** The dashboard's answers when the sign-in limit is reached: `/auth/login`'s 429 page, the accept page's stash 429. */
const SIGN_IN_LIMITED = /^Too many (requests|attempts)$/;
const LIMITED_PATHS: ReadonlySet<string> = new Set(['/auth/login', '/invitations/stash']);

type SignInState = 'sign-in' | 'limited' | 'pending';

async function signInState(page: Page): Promise<SignInState> {
  if (page.url().startsWith(AUTHORIZATION_ENDPOINT)) {
    return 'sign-in';
  }
  try {
    return (await page.getByText(SIGN_IN_LIMITED).count()) > 0 ? 'limited' : 'pending';
  } catch {
    // The page navigated while it was read.
    return 'pending';
  }
}

/**
 * Runs `open` until the browser shows Keycloak's sign-in form, waiting out the dashboard's sign-in
 * limit (30 starts per minute per client address, FRONTEND_PLAN section 7, shared by `/auth/login`
 * and `/invitations/stash`; every test of both browsers comes from one address). When the page
 * shows the limit's answer, the test waits exactly the `Retry-After` of that 429 (the time until the
 * bucket's next token; bounded, never a guessed pause) and `retry` (by default a reload of that
 * page) tries again, as a user would.
 */
export async function reachSignIn(page: Page, open: () => Promise<unknown>, retry: () => Promise<unknown> = () => page.reload()): Promise<void> {
  let retryAfterSeconds: number | undefined;
  const onResponse = (response: Response): void => {
    if (response.status() === 429 && LIMITED_PATHS.has(new URL(response.url()).pathname)) {
      retryAfterSeconds = Number(response.headers()['retry-after']);
    }
  };
  page.on('response', onResponse);
  try {
    await open();
    for (let attempt = 1; ; attempt += 1) {
      await expect.poll(() => signInState(page), { timeout: 15_000 }).not.toBe('pending');
      // Neither state changes by itself: Keycloak's form waits for the user, the limit's page for a retry.
      if ((await signInState(page)) === 'sign-in') {
        return;
      }
      expect(attempt, 'the sign-in limit did not let the test through').toBeLessThan(SIGN_IN_ATTEMPTS);
      const seconds = retryAfterSeconds;
      expect(Number.isInteger(seconds) && (seconds ?? 0) >= 1 && (seconds ?? 0) <= RETRY_AFTER_MAX_SECONDS, 'the 429 carried a Retry-After in seconds').toBe(true);
      retryAfterSeconds = undefined;
      await page.waitForTimeout((seconds ?? RETRY_AFTER_MAX_SECONDS) * 1000);
      await retry();
    }
  } finally {
    page.off('response', onResponse);
  }
}

/** Opens `/auth/login` with `returnTo` and waits for Keycloak's own sign-in form. */
async function openSignIn(page: Page, returnTo: string): Promise<void> {
  await reachSignIn(page, () => page.goto(`/auth/login?returnTo=${encodeURIComponent(returnTo)}`));
}

/** Fills Keycloak's own sign-in form, which the browser shows now. */
export async function submitKeycloakForm(page: Page, user: TestUser): Promise<void> {
  await page.locator('#username').fill(user.email);
  await page.locator('#password').fill(user.password);
  await page.locator('#kc-login').click();
}

/** The sign-in up to the submission of Keycloak's form, for journeys that do not end at a page. */
export async function submitSignIn(page: Page, user: TestUser, returnTo = '/organizations'): Promise<void> {
  await openSignIn(page, returnTo);
  await submitKeycloakForm(page, user);
}

/** Signs in and waits until a dashboard page (not a sign-in route) is shown. */
export async function signIn(page: Page, user: TestUser, returnTo = '/organizations'): Promise<void> {
  await submitSignIn(page, user, returnTo);
  await page.waitForURL((url) => url.origin === DASHBOARD && !url.pathname.startsWith('/auth/'));
}

/** A theme of the dashboard (src/lib/theme.ts) and how a test sets the device's preference. */
export type DashboardTheme = 'dark' | 'light' | 'system';

/** The page colour of each theme as the browser computes it (tokens.css `--hr-color-page`). */
export const PAGE_COLOUR = { dark: 'rgb(21, 20, 18)', light: 'rgb(251, 250, 246)' } as const;

/**
 * The browser's theme cookie as the dashboard sets it (`POST /account/theme`), for tests that are not
 * about choosing it: host-only on the dashboard, Secure, HttpOnly, SameSite=Lax, Path=/.
 */
export async function setThemeCookie(context: BrowserContext, theme: DashboardTheme): Promise<void> {
  await context.addCookies([{ name: THEME_COOKIE, value: theme, url: `${DASHBOARD}/`, secure: true, httpOnly: true, sameSite: 'Lax' }]);
}

/**
 * The document shows `theme` (its `data-theme`) painted in the colours of `colours` (dark or light:
 * the system theme is either), and the root's `color-scheme` matches, so a scan or a check runs in
 * the theme it names.
 */
export async function expectTheme(page: Page, theme: DashboardTheme, colours: 'dark' | 'light'): Promise<void> {
  await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
  await expect(page.locator('body')).toHaveCSS('background-color', PAGE_COLOUR[colours]);
  await expect(page.locator('html')).toHaveCSS('color-scheme', colours);
}

/** The visible account menu (the sidebar's on wide screens, the public pages' header otherwise). */
export function accountMenu(page: Page): Locator {
  return page.locator('[data-account-menu]:visible');
}

/** Opens the account menu (a native disclosure, so this works without JavaScript) and signs out. */
export async function signOut(page: Page): Promise<void> {
  await accountMenu(page).locator('summary').click();
  await accountMenu(page).getByRole('button', { name: 'Sign out' }).click();
  await page.waitForURL(`${DASHBOARD}/signed-out`);
}

/**
 * Waits until the idle warning's first read has answered. A dashboard page's idle warning (F.9)
 * reads the session's deadline right after hydration, as a Server Action POST to the page's own
 * URL; a test that then listens for, captures or counts the page's own Server Action, or starts a
 * network log whose bodies must all be readable, waits for that read first. The dialog element
 * says so itself (`data-deadline-read="done"`, set once the answer is handled, its body read), so
 * the wait is deterministic. The warning makes no other request until two minutes before the
 * session ends, a wake or a failed check.
 */
export async function waitForIdleRead(page: Page): Promise<void> {
  await expect(page.locator('dialog[data-idle-warning][data-deadline-read="done"]')).toBeAttached();
}

/** Creates an organization through /onboarding and returns its ID. */
export async function createOrganization(page: Page, name: string): Promise<string> {
  await page.goto('/onboarding');
  await page.getByLabel('Organization name').fill(name);
  await page.getByRole('button', { name: 'Create organization' }).click();
  await page.waitForURL(ORGANIZATION_URL);
  await expect(page.getByRole('heading', { level: 1, name })).toBeVisible();
  return ORGANIZATION_URL.exec(new URL(page.url()).pathname)?.[1] ?? '';
}

/** Creates a project through `/organizations/[id]/projects/new` and returns its ID. */
export async function createProject(page: Page, organizationId: string, name: string, environment: 'Development' | 'Staging' | 'Production'): Promise<string> {
  await page.goto(`/organizations/${organizationId}/projects/new`);
  await page.getByLabel('Project name').fill(name);
  await page.getByLabel('Environment').selectOption({ label: environment });
  await page.getByRole('button', { name: 'Create project' }).click();
  await page.waitForURL(PROJECT_URL);
  await expect(page.getByRole('heading', { level: 1, name })).toBeVisible();
  return PROJECT_URL.exec(new URL(page.url()).pathname)?.[1] ?? '';
}

/** The header's "Create key", which reveals the key form (a disclosure button with aria-expanded). */
export function keyFormToggle(page: Page): Locator {
  return page.locator('button[aria-controls="create-api-key"]');
}

/** The "Create an API key" section of the API keys page. */
export function keyForm(page: Page): Locator {
  return page.getByRole('region', { name: 'Create an API key' });
}

/** Opens the key form unless it is open; opening it moves focus to its name field. */
export async function openKeyForm(page: Page): Promise<void> {
  if ((await keyFormToggle(page).getAttribute('aria-expanded')) !== 'true') {
    await keyFormToggle(page).click();
    await expect(page.getByLabel('Key name')).toBeFocused();
  }
}

/** The value of the one-time secret panel of the API keys page (design D.12): a whole key, never the list's prefix. */
export function oneTimeSecret(page: Page): Locator {
  return page.locator('code', { hasText: /^hr_live_[A-Za-z0-9]{12}_[A-Za-z0-9_-]{43}$/ });
}

/**
 * Creates an API key on the project's API keys page (the page must be open) and returns the secret
 * it shows once; the secret is recorded for the harness's log scan.
 */
export async function createApiKey(page: Page, name: string): Promise<string> {
  await openKeyForm(page);
  const shown = (await oneTimeSecret(page).count()) > 0 ? await oneTimeSecret(page).textContent() : null;
  await page.getByLabel('Key name').fill(name);
  await keyForm(page).getByRole('button', { name: 'Create key' }).click();
  await expect(oneTimeSecret(page)).toBeVisible();
  if (shown !== null) {
    // The panel still shows the previous key until the new one replaces it.
    // (polled as a boolean: a failed `not.toHaveText(shown)` would print the secret)
    await expect.poll(async () => (await oneTimeSecret(page).textContent()) !== shown, { message: 'the previous key\'s secret is still shown' }).toBe(true);
  }
  await expect(page.getByText(`API key "${name}"`, { exact: true })).toBeVisible();
  const secret = (await oneTimeSecret(page).textContent()) ?? '';
  recordCreatedSecret(secret);
  return secret;
}

/** Sends one event to the machine API of the end-to-end stack with an API key. */
export async function postEvent(request: APIRequestContext, apiKey: string): Promise<APIResponse> {
  return request.post(`${API_HOST}/v1/events`, {
    headers: { 'X-Api-Key': apiKey, 'Idempotency-Key': `e2e-${randomBytes(8).toString('hex')}` },
    data: { eventType: 'e2e.key.check', data: { check: randomBytes(4).toString('hex') } },
    maxRedirects: 0,
  });
}

/** The messages of the fake email provider's mailbox (scripts/fake-resend.py), one JSON file each. */
function mailboxMessages(): DeliveredEmail[] {
  const directory = requiredEnvironment('HOOKRELAY_E2E_MAILBOX_DIR');
  const messages: DeliveredEmail[] = [];
  for (const name of readdirSync(directory)) {
    if (!name.endsWith('.json') || name.startsWith('.')) {
      continue;
    }
    try {
      messages.push(JSON.parse(readFileSync(join(directory, name), 'utf8')) as DeliveredEmail);
    } catch {
      // a file being replaced; the next poll reads it
    }
  }
  return messages;
}

/**
 * The accept link HookRelay emailed to `email` (docs/EMAIL_PLAN.md E3): the backend's dispatch loop
 * sends it to the fake email provider of scripts/verify-dashboard-e2e.py, whose mailbox this reads.
 * The newest invitation email received at or after `since` (epoch ms) counts; after a resend, pass
 * the earlier link as `excluding`, so the poll waits for the new email. Recorded as a created
 * secret, so the run's log check looks for it.
 */
export async function emailedInvitationLink(email: string, since: number, options: { readonly excluding?: string } = {}): Promise<string> {
  const query: InvitationEmailQuery = { to: email, since, ...options };
  const awaited = options.excluding === undefined ? 'an invitation email' : 'a new invitation email';
  let link = '';
  await expect
    .poll(() => (link = newestInvitationLink(mailboxMessages(), query)) !== '', { message: `no ${awaited} to ${email}`, timeout: 60_000 })
    .toBe(true);
  recordCreatedSecret(new URL(link).hash.slice('#token='.length));
  return link;
}

/**
 * Creates an invitation on the organization's invitations page, waits for "Invitation sent to …"
 * and returns the accept link from the invitee's email.
 */
export async function invite(page: Page, organizationId: string, email: string, role: 'Owner' | 'Admin' | 'Developer' | 'Viewer'): Promise<string> {
  await page.goto(`/organizations/${organizationId}/invitations`);
  await page.getByLabel('Email address').fill(email);
  await page.getByLabel('Role', { exact: true }).selectOption({ label: role });
  // A second of slack: the fake provider's clock is the Docker host's, like this container's.
  const since = Date.now() - 1_000;
  await page.getByRole('button', { name: 'Create invitation' }).click();
  await expect(page.getByRole('status').filter({ hasText: `Invitation sent to ${email}` })).toBeVisible();
  return emailedInvitationLink(email, since);
}

/**
 * Opens an accept link signed out (the page stashes the token and sends the browser to sign-in) and
 * signs in as `user`, up to "Join this organization?". When the sign-in limit refuses the stash or
 * the sign-in, the link is opened again in a new document (a fragment change alone would not
 * reload the page).
 */
export async function openAcceptLinkAndSignIn(page: Page, acceptUrl: string, user: TestUser): Promise<void> {
  const open = async (): Promise<void> => {
    await page.goto('about:blank');
    await page.goto(acceptUrl);
  };
  // A refused sign-in start is retried by itself (the token is stashed by then); a refused stash by
  // opening the link again.
  const retry = async (): Promise<unknown> => (new URL(page.url()).pathname === '/auth/login' ? page.reload() : open());
  await reachSignIn(page, open, retry);
  await submitKeycloakForm(page, user);
  await page.waitForURL(`${DASHBOARD}/invitations/accept`);
  await expect(page.getByRole('heading', { level: 1, name: 'Join this organization?' })).toBeVisible();
}

/** Opens an accept link signed out, signs in as `user`, accepts and waits for the organization's page. */
export async function acceptInvitation(page: Page, acceptUrl: string, user: TestUser): Promise<void> {
  await openAcceptLinkAndSignIn(page, acceptUrl, user);
  await page.getByRole('button', { name: 'Accept invitation' }).click();
  await page.waitForURL(ORGANIZATION_URL);
}

/**
 * Records every Content-Security-Policy violation of the page: a `securitypolicyviolation` listener
 * installed before any page script reports each one on the console, where Playwright collects it
 * across navigations (there is no report-to endpoint). The browsers' own console messages about the
 * policy are not counted: they repeat the same violations, and some are only warnings.
 */
export async function recordCspViolations(page: Page): Promise<string[]> {
  const violations: string[] = [];
  page.on('console', (message) => {
    const text = message.text();
    if (text.startsWith('csp-violation ')) {
      violations.push(text.slice('csp-violation '.length));
    }
  });
  await page.addInitScript(() => {
    document.addEventListener('securitypolicyviolation', (event) => {
      console.error(
        'csp-violation ' +
          JSON.stringify({ directive: event.effectiveDirective, blocked: event.blockedURI, line: event.lineNumber }),
      );
    });
  });
  return violations;
}

/** The WCAG 2.2 A and AA rules of axe-core (plan section 1.2 targets WCAG 2.2 AA). */
const AXE_TAGS = ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'];

export interface AxeScanOptions {
  /**
   * CSS selectors axe leaves out of this scan. Use it only for a documented browser defect, never to
   * hide a violation: the F.6 event page's data region above 64 KiB in Firefox (see its caller).
   */
  readonly exclude?: readonly string[];
  /** A request is held on purpose: scan without waiting for the network to be idle. */
  readonly inFlight?: boolean;
}

/**
 * The browser projects whose scans run on a copy of the document: Playwright 1.65.2's Firefox
 * crashes its content process, intermittently, during axe's analyze() of a live document (after
 * typing or a Server Action's re-render, F.4 to F.7; on freshly loaded pages in CI runs 48387584654,
 * 48558675283 and, on main, 48557313244). Chromium scans every document live.
 */
const COPY_SCAN_PROJECTS: ReadonlySet<string> = new Set(['firefox']);

/** Whether `project`'s axe scans run on a copy of the document rather than on the live one. */
function scansACopy(project: string): boolean {
  return COPY_SCAN_PROJECTS.has(project);
}

/**
 * Exactly one visible h1 and no heading level skipped (h2 to h4 without an h3), over the rendered
 * headings outside dialogs, whose titles are h3 wherever they open (design G). axe's
 * `page-has-heading-one` and `heading-order` are best-practice rules outside the WCAG tags, so
 * every scan checks the headings itself (F.9 accessibility review A2).
 */
async function expectHeadingStructure(page: Page, label: string): Promise<void> {
  const levels = await page.evaluate(() =>
    Array.from(document.querySelectorAll('h1, h2, h3, h4, h5, h6'))
      .filter((heading) => heading.checkVisibility() && heading.closest('dialog') === null)
      .map((heading) => Number(heading.tagName.slice(1))),
  );
  expect(levels.filter((level) => level === 1), `one h1 on ${label}`).toHaveLength(1);
  expect(
    levels.filter((level, index) => index > 0 && level > (levels[index - 1] ?? 0) + 1),
    `no skipped heading level on ${label} (${levels.join(' ')})`,
  ).toEqual([]);
}

/** The media features the copy of a page must share with it: what the page's own stylesheets query. */
async function mediaOf(page: Page): Promise<NonNullable<Parameters<Page['emulateMedia']>[0]>> {
  const media = await page.evaluate(() => ({
    reduce: matchMedia('(prefers-reduced-motion: reduce)').matches,
    forced: matchMedia('(forced-colors: active)').matches,
    dark: matchMedia('(prefers-color-scheme: dark)').matches,
  }));
  return {
    reducedMotion: media.reduce ? 'reduce' : 'no-preference',
    forcedColors: media.forced ? 'active' : 'none',
    colorScheme: media.dark ? 'dark' : 'light',
  };
}

/**
 * Runs `inspect` on a static copy of `page` (e2e/snapshot.ts: the live DOM with every field's
 * value, its scripts removed) in a fresh page of the same browser context, at the page's own URL and
 * viewport, so the dashboard's stylesheets and font apply as they do live; the live page is left as
 * it is. `media` is the copy's media emulation; the live page's by default.
 */
async function inCopy<T>(
  page: Page,
  inspect: (copy: Page) => Promise<T>,
  options: { readonly dialogOnly?: boolean; readonly media?: Parameters<Page['emulateMedia']>[0] } = {},
): Promise<T> {
  // The head can lose its <title> for a moment again after the caller's wait (a Server Action's answer,
  // seen in CI in Firefox after creating an endpoint), so the copy itself must hold one: it is taken again
  // until it does. A page that never gets a title fails here. A boolean, so no page text is printed.
  // A copy of the dialogs alone needs none: its scan reads the contrast only, and a <title> that Next.js
  // streamed into the body is gone with the rest of the body.
  let html = '';
  await expect
    .poll(
      async () => {
        html = await snapshotDocument(page, { dialogOnly: options.dialogOnly === true });
        return options.dialogOnly === true || /<title[^>]*>[^<]*\S[^<]*<\/title>/.test(html);
      },
      { message: 'the copy of the page has a title' },
    )
    .toBe(true);
  const url = snapshotUrl(page);
  const media = options.media ?? (await mediaOf(page));
  const copy = await page.context().newPage();
  try {
    await copy.setViewportSize(page.viewportSize() ?? { width: 1280, height: 720 });
    await copy.emulateMedia(media);
    await serveOnce(copy, url, html);
    await copy.goto(url);
    await copy.waitForLoadState('networkidle');
    await copy.evaluate(() => new Promise<void>((resolve) => requestAnimationFrame(() => requestAnimationFrame(() => resolve()))));
    return await inspect(copy);
  } finally {
    await copy.close();
  }
}

/**
 * The colour contrast inside an open dialog, measured (F.9 accessibility review A3): in the live
 * page axe reports a modal dialog's text as `incomplete` (the top layer overlaps everything), so
 * the dialog is copied alone into a fresh page of the same browser context (e2e/snapshot.ts) and
 * axe's `color-contrast` must pass there with nothing incomplete. Nothing happens without a dialog.
 */
export async function expectDialogContrastMeasured(page: Page, testInfo: TestInfo, label: string): Promise<void> {
  if ((await page.locator('dialog[open]').count()) === 0) {
    return;
  }
  // The copy shares the page's colour scheme, so a dialog of the system theme is measured in the
  // theme the page shows (2026-12-14, decision #71); motion is reduced so no colour is mid-way.
  const results = await inCopy(page, (view) => new AxeBuilder({ page: view }).withRules(['color-contrast']).include('dialog').analyze(), {
    dialogOnly: true,
    media: { ...(await mediaOf(page)), reducedMotion: 'reduce' },
  });
  const nodes = (list: typeof results.passes): number => list.reduce((sum, rule) => sum + rule.nodes.length, 0);
  const summary = { page: `${label} (dialog contrast)`, passes: nodes(results.passes), violations: nodes(results.violations), incomplete: nodes(results.incomplete) };
  console.log(`axe ${testInfo.project.name} ${JSON.stringify(summary)}`);
  expect(summary.violations, `colour-contrast violations in the dialog of ${label}`).toBe(0);
  expect(summary.incomplete, `colour contrast left unmeasured in the dialog of ${label}`).toBe(0);
  expect(summary.passes, `colour contrast measured in the dialog of ${label}`).toBeGreaterThan(0);
}

/** The axe scan of `target` as it is now, its summary printed and attached, and its headings checked. */
async function scanWithAxe(target: Page, testInfo: TestInfo, label: string, exclude: readonly string[]): Promise<void> {
  const builder = new AxeBuilder({ page: target }).withTags(AXE_TAGS);
  for (const selector of exclude) {
    builder.exclude(selector);
  }
  const results = await builder.analyze();
  const serious = results.violations.filter((violation) => violation.impact === 'serious' || violation.impact === 'critical');
  const summary = {
    page: label,
    url: new URL(target.url()).pathname,
    excluded: exclude,
    passes: results.passes.length,
    violations: results.violations.map((violation) => ({ id: violation.id, impact: violation.impact, nodes: violation.nodes.length })),
    incomplete: results.incomplete.length,
  };
  console.log(`axe ${testInfo.project.name} ${JSON.stringify(summary)}`);
  await testInfo.attach(`axe-${label}`, { body: JSON.stringify(summary, null, 2), contentType: 'application/json' });
  expect(
    serious.map((violation) => ({ id: violation.id, impact: violation.impact, help: violation.help, targets: violation.nodes.map((node) => node.target) })),
    `serious or critical axe violations on ${label}`,
  ).toEqual([]);
  await expectHeadingStructure(target, label);
}

/**
 * Scans the page as it is now with axe-core and fails on any serious or critical violation (plan F.4
 * M.2), checks its headings and measures an open dialog's contrast. Every scan's counts are attached
 * to the test and printed, the axe summary of the evidence; excluded selectors are named in it. The
 * one entry point of every spec's scans: in the projects of {@link scansACopy} (Firefox) the dialog's
 * contrast is measured first, while the live page shows it, and the scan then runs on a copy of the
 * document in a fresh page (its label ends in "(snapshot)"; what a copy cannot show is listed in
 * e2e/snapshot.ts), so no spec scans a live document in Firefox and the live page is unchanged.
 */
export async function expectNoSeriousAxeViolations(page: Page, testInfo: TestInfo, label: string, options: AxeScanOptions = {}): Promise<void> {
  // Settle first, in both browsers: the load state reached and two frames painted. `networkidle`
  // returns at once when the document already reached it, so after an in-page Server Action it
  // does not wait for the action's answer; the title wait below covers the one symptom seen so far.
  if (options.inFlight !== true) {
    await page.waitForLoadState('networkidle');
  }
  await page.evaluate(() => new Promise<void>((resolve) => requestAnimationFrame(() => requestAnimationFrame(() => resolve()))));
  // A Server Action's answer can re-render the document head after the page has settled, leaving it
  // briefly without its <title> (axe's serious `document-title`, seen once in CI in Chromium after
  // creating an endpoint). Wait for a title, as a boolean so no page text is printed; a page that
  // never gets one still fails here, by name.
  await expect
    .poll(() => page.evaluate(() => document.title.trim() !== ''), { message: `the document has a title before the axe scan of ${label}` })
    .toBe(true);
  const exclude = options.exclude ?? [];
  if (scansACopy(testInfo.project.name)) {
    await expectDialogContrastMeasured(page, testInfo, label);
    await inCopy(page, (copy) => scanWithAxe(copy, testInfo, `${label} (snapshot)`, exclude));
    return;
  }
  await scanWithAxe(page, testInfo, label, exclude);
  await expectDialogContrastMeasured(page, testInfo, label);
}

/** How far a list's table may scroll beyond its designed width ({@link expectTableWithinItsWidth}). */
const TABLE_WIDTH_SLACK_PX = 214;

/**
 * A list's table stays near its designed width with values at the contract's maximum (F.7 UI
 * review): a cut value caps its column, so the table's region scrolls by at most a little more than
 * the designed width, the wider of the region and the table's own minimum width. Before the fix a
 * 128-character event type made its column 979 px wide and the region scrolled to 2185 px. Moved here
 * from operations-accessibility.spec.ts in F.7, unchanged, so the audit log uses the same check.
 *
 * "A little more" is {@link TABLE_WIDTH_SLACK_PX}: F.7's 160 px, measured while every list time read
 * "just now" (54 px at 14 px Inter in Chromium, the face before MW-Q24), plus the 54 px by which a
 * list's time is now wider in every state, since it has one width whatever its text (12ch, 108 px:
 * RelativeTime.module.css, after main's Verify run 48651153833). With 160 px the audit log's widest contract row at 320 px
 * (designed 832 px) measured 972 px of its 992 px limit with "just now", so a relative time such as
 * "28 Sept 2025" (96 px) already exceeded it, and the stable time makes that row 1020 px.
 */
export async function expectTableWithinItsWidth(page: Page, caption: string, label: string): Promise<void> {
  const region = page.getByRole('region', { name: caption, exact: true });
  const { scroll, designed } = await region.evaluate((element) => {
    const table = element.querySelector('table');
    const minimum = table === null ? 0 : Number.parseFloat(getComputedStyle(table).minWidth) || 0;
    return { scroll: element.scrollWidth, designed: Math.max(element.clientWidth, minimum) };
  });
  expect(scroll, `the ${caption} table's width on ${label} (designed ${designed} px)`).toBeLessThanOrEqual(designed + TABLE_WIDTH_SLACK_PX);
}

/**
 * A list region's scroll width, its header cells' widths (to the tenth of a pixel) and its number of
 * timestamps, and whether every one of them shows the server's exact UTC text, once the page's web
 * fonts have loaded (the faces use `display: swap`, and in a fallback font 12ch is narrower: 100.7
 * instead of 108 px when Inter was the face). " UTC" ends the exact-times text of "Show exact
 * times" too, which these checks never press.
 */
async function tableWidthAndTimes(page: Page, caption: string): Promise<{ scroll: number; columns: number[]; times: number; serverText: boolean }> {
  await page.evaluate(async () => {
    await document.fonts.ready;
  });
  return page.getByRole('region', { name: caption, exact: true }).evaluate((element) => {
    const times = [...element.querySelectorAll('time')];
    return {
      scroll: element.scrollWidth,
      columns: [...element.querySelectorAll('thead th')].map((cell) => Math.round(cell.getBoundingClientRect().width * 10) / 10),
      times: times.length,
      serverText: times.every((time) => (time.textContent ?? '').endsWith(' UTC')),
    };
  });
}

/**
 * A list's width does not depend on the text of its timestamps (main's Verify run 48651153833: a
 * check that ran before hydration measured the server's exact UTC text, "10 Dec 2026, 21:38:55 UTC",
 * and the deliveries table was 934 px wide; before the fix this check measured 937 px with the
 * server's text and 813 px hydrated at 1024 px, and the audit log 1103 px and 972 px at 320 px). The page is opened again in a second page of the same
 * context with its script files withheld, so React never hydrates it and its times keep the server's
 * text (the inline scripts that reveal the streamed content still run; without JavaScript the page
 * would keep its loading skeleton); its table must be as wide as the live page's, whose times show
 * relative text, within a pixel of rounding, and so must each column. Both pages must hold the same
 * number of timestamps, at least one.
 */
export async function expectTableWidthIndependentOfTimeText(page: Page, caption: string, label: string): Promise<void> {
  await expect
    .poll(async () => (await tableWidthAndTimes(page, caption)).serverText, { message: `the ${caption} table's times show relative text on ${label}` })
    .toBe(false);
  const live = await tableWidthAndTimes(page, caption);
  const served = await page.context().newPage();
  try {
    await served.setViewportSize(page.viewportSize() ?? { width: 1280, height: 720 });
    await served.route(/\/_next\/static\/.*\.js(\?|$)/, (route) => route.abort());
    await served.goto(page.url());
    await expect(served.getByRole('region', { name: caption, exact: true })).toBeVisible();
    const unhydrated = await tableWidthAndTimes(served, caption);
    expect(unhydrated.times, `the ${caption} table's timestamps before hydration on ${label}`).toBe(live.times);
    expect(unhydrated.serverText, `the ${caption} table shows the server's time text before hydration on ${label}`).toBe(true);
    // The widths are the evidence of the run (numbers only), printed as the axe summaries are.
    console.log(`table width ${JSON.stringify({ table: caption, page: label, live: live.scroll, liveColumns: live.columns, serverText: unhydrated.scroll, serverTextColumns: unhydrated.columns })}`);
    expect(Math.abs(unhydrated.scroll - live.scroll), `the ${caption} table's width on ${label}: ${unhydrated.scroll} px with the server's time text, ${live.scroll} px live`).toBeLessThanOrEqual(1);
    expect(unhydrated.columns.length, `the ${caption} table's columns before hydration on ${label}`).toBe(live.columns.length);
    unhydrated.columns.forEach((width, column) => {
      const liveWidth = live.columns[column] ?? 0;
      expect(Math.abs(width - liveWidth), `column ${column + 1} of the ${caption} table on ${label}: ${width} px with the server's time text, ${liveWidth} px live`).toBeLessThanOrEqual(1);
    });
  } finally {
    await served.close();
  }
}

/**
 * The reflow check of docs/design/dashboard.md section G (WCAG 1.4.10): at the page's current
 * viewport the document does not scroll sideways; only a data table's own region may.
 */
export async function expectNoPageScroll(page: Page, label: string): Promise<void> {
  const widths = await page.evaluate(() => ({ scroll: document.documentElement.scrollWidth, viewport: window.innerWidth }));
  expect(widths.scroll, `the page scrolls sideways on ${label}`).toBeLessThanOrEqual(widths.viewport);
}

/**
 * Below 48em the shell's content starts right under the top bar, also on a page shorter than the
 * screen (AppShell.module.css): the bar once shared the free height and left an empty band.
 */
export async function expectContentRightBelowTopBar(page: Page, label: string): Promise<void> {
  const banner = await page.getByRole('banner').boundingBox();
  const bar = await page.getByRole('banner').getByRole('button', { name: 'Open navigation' }).locator('..').boundingBox();
  const main = await page.getByRole('main').boundingBox();
  if (banner === null || bar === null || main === null) {
    throw new Error(`the top bar or the content is not shown on ${label}`);
  }
  expect(Math.abs(main.y - (bar.y + bar.height)), `the space between the top bar and the content on ${label}`).toBeLessThanOrEqual(1);
  expect(Math.abs(main.y - (banner.y + banner.height)), `the space between the banner and the content on ${label}`).toBeLessThanOrEqual(1);
}

/** The words of `element`'s text that are broken across lines (each word's boxes on more than one line). */
export function wordsBrokenAcrossLines(element: Element): string[] {
  const broken: string[] = [];
  const walker = document.createTreeWalker(element, NodeFilter.SHOW_TEXT);
  for (let node = walker.nextNode(); node !== null; node = walker.nextNode()) {
    for (const word of (node.textContent ?? '').matchAll(/\S+/g)) {
      const range = document.createRange();
      range.setStart(node, word.index);
      range.setEnd(node, word.index + word[0].length);
      if (new Set([...range.getClientRects()].map((box) => Math.round(box.top))).size > 1) broken.push(word[0]);
    }
  }
  return broken;
}

/** Fails the test when the page shows Keycloak's error page. */
export async function expectNoKeycloakError(page: Page): Promise<void> {
  await expect(page.getByText('We are sorry')).toHaveCount(0);
  await expect(page.getByText(/Invalid (parameter|redirect)/i)).toHaveCount(0);
}
