import { readFileSync } from 'node:fs';

import { expect } from '@playwright/test';
import type { Page, TestInfo } from '@playwright/test';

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
/** The protected, non-mutating placeholder of the (dashboard) layout (F.2; F.4 deletes it). */
export const AUTH_CHECK = '/auth-check';
export const SIGNED_IN_HEADING = 'You are signed in';
/** A compact JWS (header.payload.signature): an access, refresh or ID token. */
export const JWT_PATTERN = /eyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]+/;

export interface TestUser {
  readonly email: string;
  readonly password: string;
}

export interface TestUsers {
  readonly first: TestUser;
  readonly second: TestUser;
}

/** The file that global-setup.ts writes, outside the repository (HOOKRELAY_E2E_USERS_FILE). */
export function usersFile(): string {
  const path = process.env['HOOKRELAY_E2E_USERS_FILE'];
  if (path === undefined || path === '') {
    throw new Error('HOOKRELAY_E2E_USERS_FILE is not set (scripts/verify-dashboard-e2e.py sets it)');
  }
  return path;
}

function isUser(value: unknown): value is TestUser {
  if (typeof value !== 'object' || value === null) {
    return false;
  }
  const record = value as Record<string, unknown>;
  return typeof record['email'] === 'string' && typeof record['password'] === 'string';
}

export function readUsers(): TestUsers {
  const parsed: unknown = JSON.parse(readFileSync(usersFile(), 'utf8'));
  const record = typeof parsed === 'object' && parsed !== null ? (parsed as Record<string, unknown>) : {};
  const first = record['first'];
  const second = record['second'];
  if (!isUser(first) || !isUser(second)) {
    throw new Error(`${usersFile()} does not hold the two test users`);
  }
  return { first, second };
}

/** Each browser project signs in as its own user, so their Keycloak sessions never meet. */
export function userFor(testInfo: TestInfo): TestUser {
  const users = readUsers();
  return testInfo.project.name === 'firefox' ? users.second : users.first;
}

/** Starts at /auth/login, fills Keycloak's own sign-in form and waits for the callback's redirect. */
export async function signIn(page: Page, user: TestUser, returnTo: string = AUTH_CHECK): Promise<void> {
  await submitSignIn(page, user, returnTo);
  await page.waitForURL(`${DASHBOARD}${returnTo}`);
}

/** The sign-in up to the submission of Keycloak's form, for journeys that do not end at returnTo. */
export async function submitSignIn(page: Page, user: TestUser, returnTo: string = AUTH_CHECK): Promise<void> {
  await page.goto(`/auth/login?returnTo=${encodeURIComponent(returnTo)}`);
  await page.waitForURL((url) => url.href.startsWith(AUTHORIZATION_ENDPOINT));
  await page.locator('#username').fill(user.email);
  await page.locator('#password').fill(user.password);
  await page.locator('#kc-login').click();
}

export async function signOut(page: Page): Promise<void> {
  await page.getByRole('button', { name: 'Sign out' }).click();
  await page.waitForURL(`${DASHBOARD}/signed-out`);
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

/** Fails the test when the page shows Keycloak's error page. */
export async function expectNoKeycloakError(page: Page): Promise<void> {
  await expect(page.getByText('We are sorry')).toHaveCount(0);
  await expect(page.getByText(/Invalid (parameter|redirect)/i)).toHaveCount(0);
}
