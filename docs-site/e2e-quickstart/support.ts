// Helpers of the scripted quickstart and of the dashboard-tour screenshots (docs/DEVELOPER_DOCS_PLAN.md
// Sections 5.3 and 5.5). Both run against the end-to-end stack that scripts/verify-docs-quickstart.py
// starts, in the digest-pinned Playwright image inside Caddy's network namespace, so *.localhost
// reaches Caddy and Keycloak's Admin REST API is reached on the internal edge network. Secrets never
// travel through the environment or an argument: the harness writes the administrator's password into
// the state directory, and the tests write each secret they see (the test user's password, the API
// key, the signing secret) into files of mode 0600 there, which the harness scans every container log
// for and then removes with the run's temporary directory.
import { randomBytes } from 'node:crypto';
import { appendFileSync, existsSync, readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { expect, type Page } from '@playwright/test';

export const DASHBOARD = 'https://app.localhost';
export const API = 'https://api.localhost';
const AUTHORIZATION_ENDPOINT = 'https://auth.localhost/realms/hookrelay/protocol/openid-connect/auth';
const ORGANIZATION_URL = /\/organizations\/([0-9a-f-]{36})(?:\?joined=1)?$/;
const PROJECT_URL = /\/projects\/([0-9a-f-]{36})$/;
/** `whsec_` and the 44-character padded base64 of a 32-byte key (docs/openapi.yaml). */
const SIGNING_SECRET = /^whsec_[A-Za-z0-9+/]{43}=$/;
const API_KEY = /^hr_live_[A-Za-z0-9]{12}_[A-Za-z0-9_-]{43}$/;

export interface TestUser {
  email: string;
  password: string;
  name: string;
}

/** A variable the harness sets; the message names it, never a value. */
export function required(name: string): string {
  const value = process.env[name];
  if (value === undefined || value === '') {
    throw new Error(`${name} is not set (scripts/verify-docs-quickstart.py sets it)`);
  }
  return value;
}

/** A file of the run's state directory. */
export function stateFile(name: string): string {
  return path.join(required('HOOKRELAY_DOCS_E2E_STATE'), name);
}

/** Appends a secret the test saw to the list the harness scans every container log for. */
export function recordSecret(value: string): void {
  appendFileSync(stateFile('created-secrets.txt'), `${value}\n`, { mode: 0o600 });
}

/** Writes a JSON state file of mode 0600 (it may hold a secret). */
export function writeState(name: string, data: unknown): void {
  writeFileSync(stateFile(name), `${JSON.stringify(data)}\n`, { mode: 0o600 });
}

/** An access token of the stack's temporary master-realm administrator (password read from a file). */
async function adminToken(keycloak: string): Promise<string> {
  const password = readFileSync(stateFile('admin-password'), 'utf8').trim();
  const response = await fetch(`${keycloak}/realms/master/protocol/openid-connect/token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({ grant_type: 'password', client_id: 'admin-cli', username: required('HOOKRELAY_DOCS_E2E_ADMIN_USER'), password }),
    signal: AbortSignal.timeout(15_000),
  });
  const body: unknown = await response.json();
  const token = typeof body === 'object' && body !== null ? (body as Record<string, unknown>)['access_token'] : undefined;
  if (response.status !== 200 || typeof token !== 'string') {
    throw new Error(`the master-realm administrator could not sign in (HTTP ${response.status})`);
  }
  return token;
}

/**
 * Creates a verified test user in the hookrelay realm through Keycloak's Admin REST API (as the
 * dashboard's own end-to-end setup does), with a random password, and records the password.
 */
export async function createUser(label: string, email: string, name: string): Promise<TestUser> {
  const keycloak = required('HOOKRELAY_DOCS_E2E_KEYCLOAK_URL');
  const token = await adminToken(keycloak);
  // 24 characters from 18 random bytes: within the realm's password policy (12 to 128, not the e-mail).
  const password = randomBytes(18).toString('base64url');
  const [firstName, ...rest] = name.split(' ');
  const response = await fetch(`${keycloak}/admin/realms/hookrelay/users`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
    body: JSON.stringify({
      username: email, email, emailVerified: true, enabled: true, firstName, lastName: rest.join(' ') || label,
      credentials: [{ type: 'password', value: password, temporary: false }],
    }),
    signal: AbortSignal.timeout(15_000),
  });
  if (response.status !== 201) {
    throw new Error(`creating the test user ${label} failed (HTTP ${response.status})`);
  }
  recordSecret(password);
  return { email, password, name };
}

/** The users that global-setup.ts created (state file users.json). */
export function users(): Record<string, TestUser> {
  return JSON.parse(readFileSync(stateFile('users.json'), 'utf8')) as Record<string, TestUser>;
}

/** Whether global-setup.ts already ran for this stack (a second phase reuses its users). */
export function usersExist(): boolean {
  return existsSync(stateFile('users.json'));
}

/** Signs in through Keycloak's own form and waits for a dashboard page. */
export async function signIn(page: Page, user: TestUser, returnTo = '/organizations'): Promise<void> {
  await page.goto(`/auth/login?returnTo=${encodeURIComponent(returnTo)}`);
  await page.waitForURL((url) => url.href.startsWith(AUTHORIZATION_ENDPOINT));
  await page.locator('#username').fill(user.email);
  await page.locator('#password').fill(user.password);
  await page.locator('#kc-login').click();
  await page.waitForURL((url) => url.origin === DASHBOARD && !url.pathname.startsWith('/auth/'));
}

/** Creates an organization through /onboarding and returns its ID. */
export async function createOrganization(page: Page, name: string): Promise<string> {
  await page.goto('/onboarding');
  await page.getByLabel('Organization name').fill(name);
  await page.getByRole('button', { name: 'Create organization' }).click();
  await page.waitForURL(ORGANIZATION_URL);
  return ORGANIZATION_URL.exec(new URL(page.url()).pathname)?.[1] ?? '';
}

/** Creates a project from the organization's page ("New project") and returns its ID. */
export async function createProject(page: Page, name: string, environment: 'Development' | 'Staging' | 'Production'): Promise<string> {
  await page.getByRole('link', { name: 'New project' }).click();
  await page.getByLabel('Project name').fill(name);
  await page.getByLabel('Environment').selectOption({ label: environment });
  await page.getByRole('button', { name: 'Create project' }).click();
  await page.waitForURL(PROJECT_URL);
  await expect(page.getByRole('heading', { level: 1, name })).toBeVisible();
  return PROJECT_URL.exec(new URL(page.url()).pathname)?.[1] ?? '';
}

/** Follows a link of the project's navigation, by its visible name, and waits for its page. */
export async function openProjectPage(page: Page, name: 'API keys' | 'Endpoints' | 'Deliveries'): Promise<void> {
  const suffix = { 'API keys': 'api-keys', Endpoints: 'endpoints', Deliveries: 'deliveries' }[name];
  await page.getByRole('navigation', { name: 'Main' }).getByRole('link', { name, exact: true }).click();
  await page.waitForURL((url) => url.pathname.endsWith(`/${suffix}`));
  await expect(page.getByRole('heading', { level: 1, name })).toBeVisible();
}

/** Creates an API key on the project's API keys page (which must be open) and returns the key it shows once. */
export async function createApiKey(page: Page, name: string): Promise<string> {
  const toggle = page.locator('button[aria-controls="create-api-key"]');
  if ((await toggle.getAttribute('aria-expanded')) !== 'true') await toggle.click();
  await page.getByLabel('Key name').fill(name);
  await page.getByRole('region', { name: 'Create an API key' }).getByRole('button', { name: 'Create key' }).click();
  const shown = page.locator('code', { hasText: API_KEY });
  await expect(shown).toBeVisible();
  const key = (await shown.textContent()) ?? '';
  recordSecret(key);
  // (checked as a boolean: a failed text assertion would print the key)
  expect(API_KEY.test(key), 'the API key has the documented format').toBe(true);
  return key;
}

/**
 * Creates an endpoint on the project's endpoints page (which must be open), returns the signing
 * secret it shows once, and subscribes the endpoint to `eventType` from its own page.
 */
export async function createSubscribedEndpoint(page: Page, url: string, description: string, eventType: string): Promise<string> {
  await page.getByRole('button', { name: 'New endpoint' }).click();
  await page.getByLabel('Endpoint URL').fill(url);
  await page.getByLabel('Description (optional)').fill(description);
  await page.getByRole('region', { name: 'New endpoint' }).getByRole('button', { name: 'Create endpoint' }).click();
  const shown = page.locator('code', { hasText: SIGNING_SECRET });
  await expect(shown).toBeVisible();
  const secret = (await shown.textContent()) ?? '';
  recordSecret(secret);
  expect(SIGNING_SECRET.test(secret), 'the signing secret has the documented format').toBe(true);
  await page.getByRole('link', { name: 'Add subscriptions' }).click();
  await page.getByLabel('Event type').fill(eventType);
  await page.getByRole('button', { name: 'Subscribe', exact: true }).click();
  await expect(page.getByRole('status').filter({ hasText: `Subscribed to ${eventType}.` })).toBeVisible();
  return secret;
}
