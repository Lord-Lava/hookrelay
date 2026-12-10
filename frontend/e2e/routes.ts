import { randomBytes } from 'node:crypto';

import { expect } from '@playwright/test';
import type { Page } from '@playwright/test';

import { deadLetteredDelivery, machineApi, projectWithKey, receiver } from './operations.ts';
import { EVERY_ROUTE_TEMPLATES } from './route-templates.ts';
import type { EveryRouteLabel } from './route-templates.ts';
import { invite } from './support.ts';
import type { TestUser } from './support.ts';

/**
 * Every page route of docs/FRONTEND_PLAN.md section 6 that exists before F.8 (the usage and billing
 * routes come with F.8), with seeded data, for the accessibility and header checks of F.9: an
 * organization with a project, an API key, an endpoint at the receiver's 410 path with its
 * dead-lettered delivery and event, and an open invitation. The routes that need another user or
 * state (the signed-in invitation page, a forbidden page, /verify-email, /signed-out, the route
 * handlers' pages) are visited by the tests themselves.
 */

export interface SeededRoutes {
  readonly organizationId: string;
  readonly organizationName: string;
  readonly projectId: string;
  readonly projectName: string;
  readonly endpointId: string;
  readonly endpointUrl: string;
  readonly deliveryId: string;
  readonly eventId: string;
  /** The open invitation's accept link (for `invitee`'s address when one was given). */
  readonly acceptUrl: string;
}

export interface SeededRoute {
  readonly label: string;
  readonly path: string;
  readonly heading: string | RegExp;
}

/** Signs in as `owner` and seeds the routes' data through the UI and the machine API. */
export async function seedEveryRoute(page: Page, owner: TestUser, label: string, invitee?: TestUser): Promise<SeededRoutes> {
  const setup = await projectWithKey(page, owner, label);
  await page.goto(`/organizations/${setup.organizationId}`);
  const organizationName = ((await page.getByRole('heading', { level: 1 }).textContent()) ?? '').trim();
  const api = await machineApi(setup.apiKey);
  const { endpointId, deliveryId, eventId } = await deadLetteredDelivery(api);
  await api.dispose();
  await page.goto(`/projects/${setup.projectId}`);
  const projectName = ((await page.getByRole('heading', { level: 1 }).textContent()) ?? '').trim();
  const acceptUrl = await invite(page, setup.organizationId, invitee?.email ?? `routes-${randomBytes(4).toString('hex')}@example.test`, 'Developer');
  expect(organizationName !== '' && projectName !== '', 'the organization and project names from their headings').toBe(true);
  return {
    organizationId: setup.organizationId,
    organizationName,
    projectId: setup.projectId,
    projectName,
    endpointId,
    endpointUrl: `${receiver()}/hook/gone`,
    deliveryId,
    eventId,
    acceptUrl,
  };
}

/** The heading each page shows for the seeded data. */
function headingOf(label: EveryRouteLabel, seed: SeededRoutes): string {
  const headings: Readonly<Record<EveryRouteLabel, string>> = {
    organizations: 'Your organizations',
    onboarding: 'Create an organization',
    'organization overview': seed.organizationName,
    'organization settings': 'Organization settings',
    members: 'Members',
    invitations: 'Invitations',
    'audit log': 'Audit log',
    'new project': 'Create a project',
    'project overview': seed.projectName,
    'project settings': 'Project settings',
    'API keys': 'API keys',
    endpoints: 'Endpoints',
    endpoint: seed.endpointUrl,
    deliveries: 'Deliveries',
    delivery: `Delivery ${seed.deliveryId.slice(0, 8)}…`,
    event: 'Event order.created',
    account: 'Account',
    'not found': 'Page not found',
    'invitation accept, incomplete link': 'This invitation link is incomplete',
  };
  return headings[label];
}

/**
 * The page routes of section 6 for one signed-in owner, each with the `h1` it shows: the templates
 * of e2e/route-templates.ts (which a unit test compares with the app tree) filled with the seed.
 */
export function everyRoute(seed: SeededRoutes): readonly SeededRoute[] {
  const values: Readonly<Record<string, string>> = {
    organizationId: seed.organizationId,
    projectId: seed.projectId,
    endpointId: seed.endpointId,
    deliveryId: seed.deliveryId,
    eventId: seed.eventId,
    unknownOrganizationId: crypto.randomUUID(),
  };
  return EVERY_ROUTE_TEMPLATES.map(({ label, template }) => {
    const path = template.replace(/\[([A-Za-z]+)\]/g, (_match, name: string) => values[name] ?? '');
    return {
      label,
      path: label === 'invitation accept, incomplete link' ? `${path}#token=hri_incomplete` : path,
      heading: headingOf(label, seed),
    };
  });
}
