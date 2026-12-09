import 'server-only';

import { z } from 'zod';

import { DELIVERY_STATUSES } from '#lib/delivery-filters.ts';
import { isCursor } from '#lib/paging.ts';
import type { components } from '#server/backend/types.gen.ts';

/**
 * zod schemas of the console's project resource routes (docs/AUTH_PLAN.md A.6, the machine DTOs
 * mirrored one to one; docs/FRONTEND_PLAN.md F.6): endpoints, subscriptions, deliveries, attempts,
 * cycles, events and replay. Every backend value is validated before use (section 5.4); each schema
 * is pinned to the type openapi-typescript generated from docs/openapi.yaml, so `npm run typecheck`
 * fails when they drift apart. Fields the contract marks optional are `exactOptional` (absent, never
 * `undefined`), as the generated types under `exactOptionalPropertyTypes` require.
 */

const instant = z.iso.datetime({ offset: true });
const count = z.int().min(0);
const keysetCursor = z.string().refine(isCursor);

/**
 * A text of at most `max` characters as the backend counts them (Unicode code points, JSON Schema
 * `maxLength`), not UTF-16 units.
 */
function text(max: number) {
  return z
    .string()
    .max(max * 2)
    .refine((value) => Array.from(value).length <= max);
}

/** An endpoint URL as stored (at most 2,048 UTF-8 bytes in canonical form); shown as text only. */
const endpointUrl = z.string().min(1).max(2048);

/** `whsec_` and the 44-character padded standard base64 of a 32-byte key (docs/openapi.yaml). */
export const SIGNING_SECRET_PATTERN = /^whsec_[A-Za-z0-9+/]{43}=$/;
const signingSecret = z.string().regex(SIGNING_SECRET_PATTERN);

export const webhookEndpointSchema = z.object({
  id: z.uuid(),
  projectId: z.uuid(),
  url: endpointUrl,
  description: text(160).nullable().exactOptional(),
  enabled: z.boolean(),
  createdAt: instant,
  updatedAt: instant.nullable(),
});

/** `GET …/endpoints?page&size`: an offset page with the total. */
export const endpointListSchema = z.object({
  endpoints: z.array(webhookEndpointSchema).max(100),
  page: count,
  size: z.int().min(1).max(100),
  total: count,
});

/** The 201 of endpoint creation: the only answer that holds the new signing secret. */
export const createdEndpointSchema = z.object({
  id: z.uuid(),
  projectId: z.uuid(),
  url: endpointUrl,
  description: text(160).nullable().exactOptional(),
  signingSecret,
  enabled: z.boolean(),
  createdAt: instant,
  updatedAt: instant,
});

/** The 200 of a rotation: the only answer that holds the rotated secret. */
export const rotatedSecretSchema = z.object({
  id: z.uuid(),
  projectId: z.uuid(),
  url: endpointUrl,
  signingSecret,
  enabled: z.boolean(),
  updatedAt: instant,
});

export const subscriptionSchema = z.object({
  id: z.uuid(),
  endpointId: z.uuid(),
  eventType: z.string().min(1).max(128),
  createdAt: instant,
});

/** `GET …/subscriptions?page&size`: an offset page of the active subscriptions with the total. */
export const subscriptionListSchema = z.object({
  subscriptions: z.array(subscriptionSchema).max(100),
  page: count,
  size: z.int().min(1).max(100),
  total: count,
});

export const deliveryStatusSchema = z.enum(DELIVERY_STATUSES);

export const deliverySchema = z.object({
  id: z.uuid(),
  projectId: z.uuid(),
  eventId: z.uuid(),
  endpointId: z.uuid(),
  destinationUrl: endpointUrl,
  status: deliveryStatusSchema,
  attemptCount: count,
  cycleNumber: count,
  cycleAttemptCount: count,
  maxAttempts: z.int().min(1).max(100),
  policyVersion: z.string().max(32),
  cycleStartedAt: instant,
  cycleDeadline: instant,
  nextAttemptAt: instant.exactOptional(),
  lastErrorCode: z.string().max(80).exactOptional(),
  terminalAt: instant.exactOptional(),
  createdAt: instant,
  updatedAt: instant,
});

/** `GET …/deliveries` and `GET …/events/{id}/deliveries`: a keyset page, newest first. */
export const deliveryListSchema = z.object({
  deliveries: z.array(deliverySchema).max(100),
  limit: z.int().min(1).max(100),
  nextCursor: keysetCursor.exactOptional(),
});

export const attemptSchema = z.object({
  id: z.uuid(),
  deliveryId: z.uuid(),
  attemptNumber: z.int().min(1),
  cycleNumber: count,
  outcome: z.enum(['STARTED', 'SUCCEEDED', 'RETRYABLE_FAILURE', 'PERMANENT_FAILURE', 'UNKNOWN', 'ABORTED']),
  httpStatus: z.int().min(100).max(599).exactOptional(),
  errorCode: z.string().max(80).exactOptional(),
  durationMs: count.exactOptional(),
  startedAt: instant,
  completedAt: instant.exactOptional(),
});

export const attemptListSchema = z.object({
  attempts: z.array(attemptSchema).max(100),
  limit: z.int().min(1).max(100),
  nextCursor: keysetCursor.exactOptional(),
});

export const cycleSchema = z.object({
  deliveryId: z.uuid(),
  cycleNumber: count,
  startedAt: instant,
  deadline: instant,
  policyVersion: z.string().max(32),
  maxAttempts: z.int().min(1).max(100),
  terminalStatus: z.enum(['DELIVERED', 'DEAD_LETTERED', 'CANCELLED']).exactOptional(),
  terminalAt: instant.exactOptional(),
});

export const cycleListSchema = z.object({
  cycles: z.array(cycleSchema).max(100),
  limit: z.int().min(1).max(100),
  nextCursor: keysetCursor.exactOptional(),
});

/**
 * A JSON object as `JSON.parse` makes it (prototype `Object.prototype`), the shape of `Event.data`.
 * A null prototype is refused: `JSON.rawJSON` values, which `#lib/json-source.ts` makes of numbers,
 * are frozen null-prototype objects, so `"data": 5` would otherwise pass as an object.
 */
function isJsonObject(value: unknown): value is Readonly<Record<string, unknown>> {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) {
    return false;
  }
  return Object.getPrototypeOf(value) === Object.prototype;
}

/**
 * An event (docs/openapi.yaml `Event`). `data` must be a JSON object, the check of
 * `z.record(z.string(), z.unknown())` (F.6 H.3); it is checked with `z.custom` because a record
 * schema copies the object and drops a `"__proto__"` member, and the page must show the stored data
 * exactly. Its numbers are raw JSON values of their original digits (the event DAL parses the answer
 * with `#lib/json-source.ts`).
 */
export const eventSchema = z.object({
  id: z.uuid(),
  projectId: z.uuid(),
  eventType: z.string().min(1).max(128),
  idempotencyKey: z.string().max(128).exactOptional(),
  data: z.custom<Readonly<Record<string, unknown>>>(isJsonObject),
  createdAt: instant,
});

/** `POST …/replay`: 202 for a new cycle (`replayed` true), 200 for an idempotent repeat. */
export const replayResponseSchema = z.object({
  deliveryId: z.uuid(),
  cycleNumber: z.int().min(1),
  replayed: z.boolean(),
  replayedAt: instant,
});

type Exact<A, B> = [A] extends [B] ? ([B] extends [A] ? true : false) : false;

type Schemas = components['schemas'];

/** Compile-time checks against the generated contract types (`Event.data` is generated as an empty record). */
export const projectResourceContractChecks: readonly [
  Exact<z.infer<typeof webhookEndpointSchema>, Schemas['WebhookEndpoint']>,
  Exact<z.infer<typeof createdEndpointSchema>, Schemas['CreatedEndpointResult']>,
  Exact<z.infer<typeof rotatedSecretSchema>, Schemas['RotateSecretResult']>,
  Exact<z.infer<typeof subscriptionSchema>, Schemas['EndpointSubscription']>,
  Exact<z.infer<typeof subscriptionListSchema>, Schemas['SubscriptionListResponse']>,
  Exact<z.infer<typeof deliverySchema>, Schemas['Delivery']>,
  Exact<z.infer<typeof deliveryListSchema>, Schemas['DeliveryListResponse']>,
  Exact<z.infer<typeof attemptSchema>, Schemas['DeliveryAttempt']>,
  Exact<z.infer<typeof attemptListSchema>, Schemas['DeliveryAttemptListResponse']>,
  Exact<z.infer<typeof cycleSchema>, Schemas['DeliveryCycle']>,
  Exact<z.infer<typeof cycleListSchema>, Schemas['DeliveryCycleListResponse']>,
  Exact<Omit<z.infer<typeof eventSchema>, 'data'>, Omit<Schemas['Event'], 'data'>>,
  Exact<z.infer<typeof replayResponseSchema>, Schemas['ReplayResponse']>,
] = [true, true, true, true, true, true, true, true, true, true, true, true, true];
