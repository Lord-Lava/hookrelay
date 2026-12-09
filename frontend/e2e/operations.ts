import { randomBytes } from 'node:crypto';

import { expect, request as playwrightRequest } from '@playwright/test';
import type { APIRequestContext, Locator, Page } from '@playwright/test';

import { API_HOST, createApiKey, createOrganization, createProject, recordCreatedSecret, requiredEnvironment, signIn, uniqueName } from './support.ts';
import type { TestUser } from './support.ts';

/**
 * Helpers of the endpoint, delivery and event journeys (FRONTEND_PLAN F.6 J). The e2e stack runs
 * fan-out and the dispatcher with the R7.3 receiver (scripts/verify-dashboard-e2e.py): endpoints
 * point at `https://receiver.smoke.test`, whose `/hook/ok` answers 200 and `/hook/gone` 410 (a
 * permanent failure, so the delivery is dead-lettered at once). Events and the bulk of a list's rows
 * are made through the machine API with an API key the test created in the dashboard, the way a
 * customer's service would; every behaviour a test names is then checked in the dashboard.
 */

/** The receiver's origin (HOOKRELAY_E2E_RECEIVER_URL, set by the harness). */
export function receiver(): string {
  return requiredEnvironment('HOOKRELAY_E2E_RECEIVER_URL');
}

/** `whsec_` and the 44-character padded base64 of a 32-byte key (docs/openapi.yaml). */
export const SIGNING_SECRET = /^whsec_[A-Za-z0-9+/]{43}=$/;
export const STORE_SIGNING_SECRET = 'Store this signing secret now; it cannot be shown again.';

/** The value of a signing secret's one-time panel. */
export function oneTimeSigningSecret(page: Page): Locator {
  return page.locator('code', { hasText: SIGNING_SECRET });
}

export interface ProjectSetup {
  readonly organizationId: string;
  readonly projectId: string;
  /** A key of the project for the machine API (recorded for the harness's log scan). */
  readonly apiKey: string;
}

/** Signs in, creates an organization and a project, and creates an API key on its page. */
export async function projectWithKey(page: Page, owner: TestUser, label: string): Promise<ProjectSetup> {
  await signIn(page, owner);
  const organizationId = await createOrganization(page, uniqueName(label));
  const projectId = await createProject(page, organizationId, `${label.toLowerCase().replaceAll(' ', '-')}-${randomBytes(2).toString('hex')}`, 'Production');
  await page.goto(`/projects/${projectId}/api-keys`);
  const apiKey = await createApiKey(page, 'journey service');
  await page.getByRole('button', { name: 'Done' }).click();
  return { organizationId, projectId, apiKey };
}

/** A machine API client of the end-to-end stack with the project's key. */
export function machineApi(apiKey: string): Promise<APIRequestContext> {
  return playwrightRequest.newContext({
    baseURL: API_HOST,
    ignoreHTTPSErrors: true,
    extraHTTPHeaders: { 'X-Api-Key': apiKey },
  });
}

async function json(response: { status: () => number; json: () => Promise<unknown>; url: () => string }, expected: number): Promise<Record<string, unknown>> {
  expect(response.status(), `${response.url()} answered ${response.status()}`).toBe(expected);
  return (await response.json()) as Record<string, unknown>;
}

/** Creates an endpoint through the machine API and subscribes it; its signing secret is recorded. */
export async function endpointViaApi(api: APIRequestContext, url: string, eventTypes: readonly string[], description: string | null = null): Promise<string> {
  const created = await json(await api.post('/v1/endpoints', { data: { url, description } }), 201);
  const id = String(created['id']);
  recordCreatedSecret(String(created['signingSecret']));
  for (const eventType of eventTypes) {
    expect((await api.put(`/v1/endpoints/${id}/subscriptions/${eventType}`)).status()).toBe(201);
  }
  return id;
}

/**
 * Sends an event through the machine API. `data` is the JSON text of the event's data, sent as
 * written, so numbers keep the digits the test spells out.
 */
export async function eventViaApi(api: APIRequestContext, eventType: string, data: string): Promise<string> {
  const accepted = await json(
    await api.post('/v1/events', {
      headers: { 'Content-Type': 'application/json', 'Idempotency-Key': `e2e-${randomBytes(8).toString('hex')}` },
      data: `{"eventType":"${eventType}","data":${data}}`,
    }),
    202,
  );
  return String(accepted['eventId']);
}

/** The deliveries of an event once each has the status, through the machine API (fan-out and dispatch are asynchronous). */
export async function deliveriesOf(api: APIRequestContext, eventId: string, status: string, count = 1): Promise<readonly string[]> {
  let ids: string[] = [];
  await expect
    .poll(
      async () => {
        const page = await json(await api.get(`/v1/events/${eventId}/deliveries?limit=100`), 200);
        const deliveries = (page['deliveries'] as { id: string; status: string }[] | undefined) ?? [];
        ids = deliveries.filter((delivery) => delivery.status === status).map((delivery) => delivery.id);
        return ids.length;
      },
      { message: `deliveries of ${eventId} in ${status}`, timeout: 90_000, intervals: [500, 1_000, 2_000] },
    )
    .toBe(count);
  return ids;
}

/** A delivery's cycles through the machine API (the number the dashboard must show). */
export async function cycleCount(api: APIRequestContext, deliveryId: string): Promise<number> {
  const page = await json(await api.get(`/v1/deliveries/${deliveryId}/cycles?limit=100`), 200);
  return ((page['cycles'] as unknown[] | undefined) ?? []).length;
}

/** Waits until a delivery has the status (through the machine API). */
export async function deliveryReaches(api: APIRequestContext, deliveryId: string, status: string): Promise<void> {
  await expect
    .poll(async () => String((await json(await api.get(`/v1/deliveries/${deliveryId}`), 200))['status']), {
      message: `delivery ${deliveryId} reaches ${status}`,
      timeout: 90_000,
      intervals: [500, 1_000, 2_000],
    })
    .toBe(status);
}

/** A dead-lettered delivery: an endpoint at the receiver's `/hook/gone` (410), one event, then its delivery. */
export async function deadLetteredDelivery(api: APIRequestContext, eventType = 'order.created'): Promise<{ endpointId: string; deliveryId: string; eventId: string }> {
  const endpointId = await endpointViaApi(api, `${receiver()}/hook/gone`, [eventType]);
  const eventId = await eventViaApi(api, eventType, `{"orderId":"${randomBytes(3).toString('hex')}","amount":1499.10}`);
  const [deliveryId] = await deliveriesOf(api, eventId, 'DEAD_LETTERED');
  return { endpointId, deliveryId: deliveryId ?? '', eventId };
}

/** Opens a delivery's page and waits for its heading. */
export async function openDelivery(page: Page, projectId: string, deliveryId: string): Promise<void> {
  await page.goto(`/projects/${projectId}/deliveries/${deliveryId}`);
  await expect(page.getByRole('heading', { level: 1, name: `Delivery ${deliveryId.slice(0, 8)}…` })).toBeVisible();
}

/** The cycles table of a delivery's page. */
export function cyclesTable(page: Page): Locator {
  return page.getByRole('table', { name: 'Cycles' });
}
