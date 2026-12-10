import 'server-only';

import { filterParams, isDeliveryStatus, isInstant, isUuid } from '#lib/delivery-filters.ts';
import type { DeliveryFilters, DeliveryStatus } from '#lib/delivery-filters.ts';
import { keysetSearch, PAGE_SIZES } from '#lib/paging.ts';
import { consolePath, withQuery } from '#server/backend/client.ts';
import type { BackendPath, BackendResult } from '#server/backend/client.ts';
import { BackendError } from '#server/backend/problems.ts';
import { attemptListSchema, cycleListSchema, deliveryListSchema, deliverySchema, replayResponseSchema } from '#server/backend/project-resource-schemas.ts';
import { mapResult } from '#server/dal/organizations.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';

/**
 * Deliveries, their attempts and cycles, and replay through the console (docs/AUTH_PLAN.md A.6;
 * docs/FRONTEND_PLAN.md F.6 H.1 and H.4). Every list is a keyset page whose `limit` is always sent
 * (deliveries and event deliveries 20, attempts and cycles 50) and whose cursor is passed back
 * unchanged with the same filters. Replay sends the page's `Idempotency-Key`: the same key and
 * reason twice is one replay (the backend answers 200 with the first cycle).
 */

export interface DeliveryView {
  readonly id: string;
  readonly eventId: string;
  readonly endpointId: string;
  /** The URL of the current cycle; shown as text, never as a link. */
  readonly destinationUrl: string;
  readonly status: DeliveryStatus;
  /** Attempts over all cycles. */
  readonly attemptCount: number;
  /** The current cycle; 0 is the original delivery, each replay adds one. */
  readonly cycleNumber: number;
  readonly cycleAttemptCount: number;
  readonly maxAttempts: number;
  readonly policyVersion: string;
  readonly cycleStartedAt: string;
  readonly cycleDeadline: string;
  readonly nextAttemptAt: string | null;
  readonly lastErrorCode: string | null;
  readonly terminalAt: string | null;
  readonly createdAt: string;
}

export interface DeliveryPage {
  readonly deliveries: readonly DeliveryView[];
  readonly nextCursor: string | null;
}

export type AttemptOutcome = 'STARTED' | 'SUCCEEDED' | 'RETRYABLE_FAILURE' | 'PERMANENT_FAILURE' | 'UNKNOWN' | 'ABORTED';

export interface AttemptView {
  readonly id: string;
  readonly attemptNumber: number;
  readonly cycleNumber: number;
  readonly outcome: AttemptOutcome;
  readonly httpStatus: number | null;
  readonly errorCode: string | null;
  readonly durationMs: number | null;
  readonly startedAt: string;
  readonly completedAt: string | null;
}

export interface AttemptPage {
  readonly attempts: readonly AttemptView[];
  readonly nextCursor: string | null;
}

export interface CycleView {
  readonly cycleNumber: number;
  readonly startedAt: string;
  readonly deadline: string;
  readonly policyVersion: string;
  readonly maxAttempts: number;
  /** Absent while the cycle is open. */
  readonly terminalStatus: 'DELIVERED' | 'DEAD_LETTERED' | 'CANCELLED' | null;
  readonly terminalAt: string | null;
}

export interface CyclePage {
  readonly cycles: readonly CycleView[];
  readonly nextCursor: string | null;
}

export interface ReplayView {
  /** The cycle the replay opened (or, for a repeat, the one the first request opened). */
  readonly cycleNumber: number;
  /** True for a new cycle (202), false for an idempotent repeat (200). */
  readonly replayed: boolean;
}

interface DeliveryRecord {
  readonly id: string;
  readonly projectId: string;
  readonly eventId: string;
  readonly endpointId: string;
  readonly destinationUrl: string;
  readonly status: DeliveryStatus;
  readonly attemptCount: number;
  readonly cycleNumber: number;
  readonly cycleAttemptCount: number;
  readonly maxAttempts: number;
  readonly policyVersion: string;
  readonly cycleStartedAt: string;
  readonly cycleDeadline: string;
  readonly nextAttemptAt?: string;
  readonly lastErrorCode?: string;
  readonly terminalAt?: string;
  readonly createdAt: string;
}

function toView(delivery: DeliveryRecord): DeliveryView {
  return {
    id: delivery.id,
    eventId: delivery.eventId,
    endpointId: delivery.endpointId,
    destinationUrl: delivery.destinationUrl,
    status: delivery.status,
    attemptCount: delivery.attemptCount,
    cycleNumber: delivery.cycleNumber,
    cycleAttemptCount: delivery.cycleAttemptCount,
    maxAttempts: delivery.maxAttempts,
    policyVersion: delivery.policyVersion,
    cycleStartedAt: delivery.cycleStartedAt,
    cycleDeadline: delivery.cycleDeadline,
    nextAttemptAt: delivery.nextAttemptAt ?? null,
    lastErrorCode: delivery.lastErrorCode ?? null,
    terminalAt: delivery.terminalAt ?? null,
    createdAt: delivery.createdAt,
  };
}

/** Every delivery of an answer belongs to the requested project; anything else is a broken contract. */
function requireProject(deliveries: readonly DeliveryRecord[], projectId: string): void {
  if (deliveries.some((delivery) => delivery.projectId !== projectId.toLowerCase())) {
    throw new BackendError('invalid_response');
  }
}

/** The filters of a request, checked again here (defence in depth); an invalid one throws. */
function checkedFilters(filters: DeliveryFilters): Record<string, string> {
  const valid =
    (filters.status === undefined || isDeliveryStatus(filters.status)) &&
    (filters.endpointId === undefined || isUuid(filters.endpointId)) &&
    (filters.createdAfter === undefined || isInstant(filters.createdAfter)) &&
    (filters.createdBefore === undefined || isInstant(filters.createdBefore));
  if (!valid) {
    throw new TypeError('deliveries: invalid filter');
  }
  return filterParams(filters);
}

export interface KeysetRequest {
  /** The page's limit; the list's default (sent explicitly) when absent. */
  readonly limit?: number;
  readonly cursor?: string | undefined;
}

async function deliveryPage(call: ConsoleCaller, projectId: string, path: BackendPath): Promise<BackendResult<DeliveryPage>> {
  const result = await call({ method: 'GET', path, schema: deliveryListSchema });
  if (result.ok) {
    requireProject(result.value.deliveries, projectId);
  }
  return mapResult(result, (list) => ({ deliveries: list.deliveries.map(toView), nextCursor: list.nextCursor ?? null }));
}

/**
 * `GET …/deliveries?limit&cursor&status&endpointId&createdAfter&createdBefore`: newest first; the
 * cursor is bound to the filters, so they are sent on every page. `status=DEAD_LETTERED` is the
 * dead-letter view.
 */
export async function listDeliveries(call: ConsoleCaller, projectId: string, filters: DeliveryFilters, page: KeysetRequest = {}): Promise<BackendResult<DeliveryPage>> {
  const path = withQuery(consolePath`/v1/console/projects/${projectId}/deliveries`, keysetSearch(page, PAGE_SIZES.deliveries, checkedFilters(filters)));
  return deliveryPage(call, projectId, path);
}

/** `GET …/events/{id}/deliveries?limit&cursor`: the event's deliveries, newest first. */
export async function listEventDeliveries(call: ConsoleCaller, projectId: string, eventId: string, page: KeysetRequest = {}): Promise<BackendResult<DeliveryPage>> {
  const path = withQuery(consolePath`/v1/console/projects/${projectId}/events/${eventId}/deliveries`, keysetSearch(page, PAGE_SIZES.eventDeliveries));
  const result = await deliveryPage(call, projectId, path);
  if (result.ok && result.value.deliveries.some((delivery) => delivery.eventId !== eventId.toLowerCase())) {
    throw new BackendError('invalid_response');
  }
  return result;
}

/** `GET …/deliveries/{id}`: 404 for an unknown delivery and for another project's alike. */
export async function getDelivery(call: ConsoleCaller, projectId: string, deliveryId: string): Promise<BackendResult<DeliveryView>> {
  const result = await call({
    method: 'GET',
    path: consolePath`/v1/console/projects/${projectId}/deliveries/${deliveryId}`,
    schema: deliverySchema,
  });
  if (result.ok) {
    requireProject([result.value], projectId);
  }
  return mapResult(result, toView);
}

/** `GET …/deliveries/{id}/attempts?limit&cursor`: every cycle's attempts (the page sends limit 50). */
export async function listAttempts(call: ConsoleCaller, projectId: string, deliveryId: string, page: KeysetRequest = {}): Promise<BackendResult<AttemptPage>> {
  const result = await call({
    method: 'GET',
    path: withQuery(consolePath`/v1/console/projects/${projectId}/deliveries/${deliveryId}/attempts`, keysetSearch(page, PAGE_SIZES.attempts)),
    schema: attemptListSchema,
  });
  if (result.ok && result.value.attempts.some((attempt) => attempt.deliveryId !== deliveryId.toLowerCase())) {
    throw new BackendError('invalid_response');
  }
  return mapResult(result, (list) => ({
    attempts: list.attempts.map((attempt) => ({
      id: attempt.id,
      attemptNumber: attempt.attemptNumber,
      cycleNumber: attempt.cycleNumber,
      outcome: attempt.outcome,
      httpStatus: attempt.httpStatus ?? null,
      errorCode: attempt.errorCode ?? null,
      durationMs: attempt.durationMs ?? null,
      startedAt: attempt.startedAt,
      completedAt: attempt.completedAt ?? null,
    })),
    nextCursor: list.nextCursor ?? null,
  }));
}

/** `GET …/deliveries/{id}/cycles?limit&cursor`: the delivery's cycles (the page sends limit 50). */
export async function listCycles(call: ConsoleCaller, projectId: string, deliveryId: string, page: KeysetRequest = {}): Promise<BackendResult<CyclePage>> {
  const result = await call({
    method: 'GET',
    path: withQuery(consolePath`/v1/console/projects/${projectId}/deliveries/${deliveryId}/cycles`, keysetSearch(page, PAGE_SIZES.cycles)),
    schema: cycleListSchema,
  });
  if (result.ok && result.value.cycles.some((cycle) => cycle.deliveryId !== deliveryId.toLowerCase())) {
    throw new BackendError('invalid_response');
  }
  return mapResult(result, (list) => ({
    cycles: list.cycles.map((cycle) => ({
      cycleNumber: cycle.cycleNumber,
      startedAt: cycle.startedAt,
      deadline: cycle.deadline,
      policyVersion: cycle.policyVersion,
      maxAttempts: cycle.maxAttempts,
      terminalStatus: cycle.terminalStatus ?? null,
      terminalAt: cycle.terminalAt ?? null,
    })),
    nextCursor: list.nextCursor ?? null,
  }));
}

/**
 * `POST …/deliveries/{id}/replay` (DELIVERY_REPLAY) with the page's `Idempotency-Key` and, when
 * given, the reason (otherwise no body: the backend records `manual-replay`). 202 opens a new cycle,
 * 200 repeats an earlier request with the same key and reason; 409 for a delivery that is not
 * dead-lettered, a disabled endpoint, an event outside retention or the key with another reason;
 * 429 for the project's replay quota.
 */
export async function replayDelivery(
  call: ConsoleCaller,
  projectId: string,
  deliveryId: string,
  request: { readonly idempotencyKey: string; readonly reason: string | null },
): Promise<BackendResult<ReplayView>> {
  const result = await call({
    method: 'POST',
    path: consolePath`/v1/console/projects/${projectId}/deliveries/${deliveryId}/replay`,
    idempotencyKey: request.idempotencyKey,
    ...(request.reason === null ? {} : { body: { reason: request.reason } }),
    schema: replayResponseSchema,
  });
  if (result.ok && result.value.deliveryId !== deliveryId.toLowerCase()) {
    throw new BackendError('invalid_response');
  }
  return mapResult(result, (replay) => ({ cycleNumber: replay.cycleNumber, replayed: replay.replayed }));
}
