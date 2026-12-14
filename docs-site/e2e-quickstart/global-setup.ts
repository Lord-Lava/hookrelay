import { randomBytes } from 'node:crypto';
import { createUser, usersExist, writeState, type TestUser } from './support.ts';

/**
 * Creates the run's test users in the stack's Keycloak (scripts/verify-docs-quickstart.py starts the
 * stack): the developer who follows the quickstart on a fresh account, and the user of the
 * dashboard tour's seeded organization. Addresses are synthetic (example.test); passwords are random
 * and recorded for the harness's log scan. A later phase of the same run reuses them.
 */
export default async function globalSetup(): Promise<void> {
  if (usersExist()) {
    return;
  }
  const suffix = randomBytes(4).toString('hex');
  const created: Record<string, TestUser> = {
    quickstart: await createUser('quickstart', `docs-quickstart-${suffix}@example.test`, 'Quickstart Developer'),
    // A fixed, synthetic address: the tour's screenshots show it, and each run has a fresh stack.
    tour: await createUser('tour', 'dana.fischer@example.test', 'Dana Fischer'),
  };
  writeState('users.json', created);
}
