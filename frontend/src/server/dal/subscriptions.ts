import 'server-only';

import { offsetSearch, PAGE_SIZES } from '#lib/paging.ts';
import { consolePath, withEventType, withQuery } from '#server/backend/client.ts';
import type { BackendResult } from '#server/backend/client.ts';
import { BackendError } from '#server/backend/problems.ts';
import { subscriptionListSchema, subscriptionSchema } from '#server/backend/project-resource-schemas.ts';
import { mapResult } from '#server/dal/organizations.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';

/**
 * An endpoint's subscriptions through the console (docs/AUTH_PLAN.md A.6; docs/FRONTEND_PLAN.md
 * F.6): offset pages of the active ones with the total, subscribing (idempotent PUT) and
 * unsubscribing (DELETE) per event type. The event type is the last path segment and must match the
 * console's pattern (`withEventType`); nothing else reaches the URL.
 */

export interface SubscriptionView {
  readonly id: string;
  readonly eventType: string;
  readonly createdAt: string;
}

export interface SubscriptionPage {
  readonly subscriptions: readonly SubscriptionView[];
  readonly page: number;
  readonly size: number;
  readonly total: number;
}

function toView(subscription: SubscriptionView): SubscriptionView {
  return { id: subscription.id, eventType: subscription.eventType, createdAt: subscription.createdAt };
}

/** `GET …/endpoints/{id}/subscriptions?page&size`: `page` and `size` always sent (the page sends size 50). */
export async function listSubscriptions(
  call: ConsoleCaller,
  projectId: string,
  endpointId: string,
  page: { readonly page?: number; readonly size?: number } = {},
): Promise<BackendResult<SubscriptionPage>> {
  const result = await call({
    method: 'GET',
    path: withQuery(consolePath`/v1/console/projects/${projectId}/endpoints/${endpointId}/subscriptions`, offsetSearch(page, PAGE_SIZES.subscriptions)),
    schema: subscriptionListSchema,
  });
  if (result.ok && result.value.subscriptions.some((subscription) => subscription.endpointId !== endpointId.toLowerCase())) {
    throw new BackendError('invalid_response');
  }
  return mapResult(result, (list) => ({ subscriptions: list.subscriptions.map(toView), page: list.page, size: list.size, total: list.total }));
}

/** `PUT …/subscriptions/{eventType}` (ENDPOINT_WRITE): 201 when new, 200 when it already existed; 409 at the limit. */
export async function subscribe(call: ConsoleCaller, projectId: string, endpointId: string, eventType: string): Promise<BackendResult<SubscriptionView>> {
  const result = await call({
    method: 'PUT',
    path: withEventType(consolePath`/v1/console/projects/${projectId}/endpoints/${endpointId}/subscriptions`, eventType),
    schema: subscriptionSchema,
  });
  if (result.ok && (result.value.endpointId !== endpointId.toLowerCase() || result.value.eventType !== eventType)) {
    throw new BackendError('invalid_response');
  }
  return mapResult(result, toView);
}

/** `DELETE …/subscriptions/{eventType}` (ENDPOINT_WRITE): 204; 404 when there is no such subscription. */
export async function unsubscribe(call: ConsoleCaller, projectId: string, endpointId: string, eventType: string): Promise<BackendResult<undefined>> {
  return call<undefined>({
    method: 'DELETE',
    path: withEventType(consolePath`/v1/console/projects/${projectId}/endpoints/${endpointId}/subscriptions`, eventType),
    schema: null,
  });
}
