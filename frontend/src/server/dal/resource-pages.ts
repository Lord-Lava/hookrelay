import 'server-only';

import { notFound } from 'next/navigation';
import { cache } from 'react';

import { getDelivery } from '#server/dal/deliveries.ts';
import type { DeliveryView } from '#server/dal/deliveries.ts';
import { getEndpoint } from '#server/dal/endpoints.ts';
import type { EndpointView } from '#server/dal/endpoints.ts';
import { getEvent } from '#server/dal/events.ts';
import type { EventView } from '#server/dal/events.ts';
import { load } from '#server/dal/pages.ts';
import type { Loaded } from '#server/dal/pages.ts';
import { currentPath } from '#server/dal/session.ts';

/**
 * The IDs of the endpoint, delivery and event pages (docs/FRONTEND_PLAN.md F.6 I, IDOR): validated
 * UUID path segments only, never a form field, a cookie or browser storage. A page's segment that is
 * not a UUID is "not found" without a backend call; another project's ID reaches the backend, which
 * answers 404 (the page then shows "Page not found"). Next.js adapters (`notFound`, the request path).
 */

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** A UUID path segment of a page, lower-cased; anything else is "not found". */
export function uuidSegment(value: string): string {
  if (!UUID.test(value)) {
    notFound();
  }
  return value.toLowerCase();
}

/** The endpoint of the path, once per render for the page and its metadata. */
export const loadEndpoint = cache(
  (projectId: string, endpointId: string): Promise<Loaded<EndpointView>> => load((call) => getEndpoint(call, projectId, endpointId)),
);

/** The delivery of the path, once per render for the page and its metadata. */
export const loadDelivery = cache(
  (projectId: string, deliveryId: string): Promise<Loaded<DeliveryView>> => load((call) => getDelivery(call, projectId, deliveryId)),
);

/** The event of the path, once per render for the page and its metadata. */
export const loadEvent = cache((projectId: string, eventId: string): Promise<Loaded<EventView>> => load((call) => getEvent(call, projectId, eventId)));

const ID = '([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})';
const ENDPOINT_PATH = new RegExp(`^/projects/${ID}/endpoints/${ID}(?:[/?]|$)`, 'i');
const DELIVERY_PATH = new RegExp(`^/projects/${ID}/deliveries/${ID}(?:[/?]|$)`, 'i');

export interface ResourceIds {
  readonly projectId: string;
  readonly resourceId: string;
}

async function idsFromPath(pattern: RegExp): Promise<ResourceIds | null> {
  const match = pattern.exec(await currentPath());
  const projectId = match?.[1];
  const resourceId = match?.[2];
  return projectId === undefined || resourceId === undefined ? null : { projectId: projectId.toLowerCase(), resourceId: resourceId.toLowerCase() };
}

/** The project and endpoint of the page an endpoint action was posted to; null from any other page. */
export function endpointIdsFromPath(): Promise<ResourceIds | null> {
  return idsFromPath(ENDPOINT_PATH);
}

/** The project and delivery of the page a replay was posted to; null from any other page. */
export function deliveryIdsFromPath(): Promise<ResourceIds | null> {
  return idsFromPath(DELIVERY_PATH);
}
