import { randomBytes } from 'node:crypto';

import { expect } from '@playwright/test';
import type { Page } from '@playwright/test';

import { deadLetteredDelivery, machineApi, projectWithKey, receiver } from './operations.ts';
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

/** The page routes of section 6 for one signed-in owner, each with the `h1` it shows. */
export function everyRoute(seed: SeededRoutes): readonly SeededRoute[] {
  const organization = `/organizations/${seed.organizationId}`;
  const project = `/projects/${seed.projectId}`;
  return [
    { label: 'organizations', path: '/organizations', heading: 'Your organizations' },
    { label: 'onboarding', path: '/onboarding', heading: 'Create an organization' },
    { label: 'organization overview', path: organization, heading: seed.organizationName },
    { label: 'organization settings', path: `${organization}/settings`, heading: 'Organization settings' },
    { label: 'members', path: `${organization}/members`, heading: 'Members' },
    { label: 'invitations', path: `${organization}/invitations`, heading: 'Invitations' },
    { label: 'audit log', path: `${organization}/audit`, heading: 'Audit log' },
    { label: 'new project', path: `${organization}/projects/new`, heading: 'Create a project' },
    { label: 'project overview', path: project, heading: seed.projectName },
    { label: 'project settings', path: `${project}/settings`, heading: 'Project settings' },
    { label: 'API keys', path: `${project}/api-keys`, heading: 'API keys' },
    { label: 'endpoints', path: `${project}/endpoints`, heading: 'Endpoints' },
    { label: 'endpoint', path: `${project}/endpoints/${seed.endpointId}`, heading: seed.endpointUrl },
    { label: 'deliveries', path: `${project}/deliveries`, heading: 'Deliveries' },
    { label: 'delivery', path: `${project}/deliveries/${seed.deliveryId}`, heading: `Delivery ${seed.deliveryId.slice(0, 8)}…` },
    { label: 'event', path: `${project}/events/${seed.eventId}`, heading: 'Event order.created' },
    { label: 'account', path: '/account', heading: 'Account' },
    { label: 'not found', path: `/organizations/${crypto.randomUUID()}`, heading: 'Page not found' },
    { label: 'invitation accept, incomplete link', path: '/invitations/accept#token=hri_incomplete', heading: 'This invitation link is incomplete' },
  ];
}
