import { randomBytes } from 'node:crypto';
import { closeSync, openSync, readFileSync, unlinkSync, writeFileSync } from 'node:fs';

import { usersFile } from './support.ts';
import type { TestUser, TestUsers } from './support.ts';

/**
 * Creates the two test users of the end-to-end stack (FRONTEND_PLAN F.3, D) through the Keycloak
 * Admin REST API of that stack, with random passwords, and writes them to HOOKRELAY_E2E_USERS_FILE,
 * a file outside the repository that scripts/verify-dashboard-e2e.py removes with the stack. A second
 * run against the same stack (the backend-401 phase) reuses the file.
 *
 * The administrator is the temporary bootstrap administrator that verify-dashboard-e2e.py creates in
 * the master realm; its password is read from a file, never from the environment or an argument.
 * Keycloak's HTTP listener is reached on the internal edge network (HOOKRELAY_E2E_KEYCLOAK_URL): its
 * Admin REST API and the master realm are never routed by Caddy.
 */
function required(name: string): string {
  const value = process.env[name];
  if (value === undefined || value === '') {
    throw new Error(`${name} is not set (scripts/verify-dashboard-e2e.py sets it)`);
  }
  return value;
}

async function adminToken(keycloak: string): Promise<string> {
  const password = readFileSync(required('HOOKRELAY_E2E_ADMIN_PASSWORD_FILE'), 'utf8').trim();
  const response = await fetch(`${keycloak}/realms/master/protocol/openid-connect/token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'password',
      client_id: 'admin-cli',
      username: required('HOOKRELAY_E2E_ADMIN_USER'),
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

async function createUser(keycloak: string, token: string, label: string): Promise<TestUser> {
  const email = `e2e-${label}-${randomBytes(6).toString('hex')}@example.test`;
  // 24 characters from 18 random bytes: within the realm's password policy (12 to 128, not the e-mail).
  const password = randomBytes(18).toString('base64url');
  const response = await fetch(`${keycloak}/admin/realms/hookrelay/users`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
    body: JSON.stringify({
      username: email,
      email,
      emailVerified: true,
      enabled: true,
      firstName: 'End-to-end',
      lastName: `User ${label}`,
      credentials: [{ type: 'password', value: password, temporary: false }],
    }),
    signal: AbortSignal.timeout(15_000),
  });
  if (response.status !== 201) {
    throw new Error(`creating the test user ${label} failed (HTTP ${response.status})`);
  }
  return { email, password };
}

function alreadyExists(error: unknown): boolean {
  return error instanceof Error && 'code' in error && error.code === 'EEXIST';
}

export default async function globalSetup(): Promise<void> {
  const path = usersFile();
  // Claim the file with an exclusive create instead of checking for it first, so no other process can
  // create or swap it between a check and the write. It exists when an earlier phase of this run
  // created the users; that phase's users are reused.
  let descriptor: number;
  try {
    descriptor = openSync(path, 'wx', 0o600);
  } catch (error) {
    if (alreadyExists(error)) {
      return;
    }
    throw error;
  }
  let written = false;
  try {
    const keycloak = required('HOOKRELAY_E2E_KEYCLOAK_URL');
    const token = await adminToken(keycloak);
    const users: TestUsers = {
      first: await createUser(keycloak, token, 'first'),
      second: await createUser(keycloak, token, 'second'),
    };
    writeFileSync(descriptor, JSON.stringify(users));
    written = true;
  } finally {
    closeSync(descriptor);
    if (!written) {
      // Never leave an empty claim behind: the next run would skip creating the users.
      unlinkSync(path);
    }
  }
}
