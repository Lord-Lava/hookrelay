import 'server-only';

import type { z } from 'zod';

import { isEventType } from '#lib/event-types.ts';
import {
  BackendError,
  isBackendError,
  isSessionEndedError,
  SessionEndedError,
  toBackendProblem,
} from '#server/backend/problems.ts';
import type { BackendProblem } from '#server/backend/problems.ts';

/** Responses larger than this are refused (F.2 H.7). */
export const MAX_RESPONSE_BYTES = 1024 * 1024;

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

declare const backendPathBrand: unique symbol;

/** A console path made of fixed segments and validated UUIDs only ({@link consolePath}). */
export type BackendPath = string & { readonly [backendPathBrand]: true };

/**
 * Builds a console path from a template of fixed segments, refusing any interpolated value that is
 * not a UUID: `consolePath`/v1/console/projects/${projectId}/api-keys``. No user input is ever
 * concatenated into a backend URL.
 */
export function consolePath(segments: TemplateStringsArray, ...ids: readonly string[]): BackendPath {
  let path = segments[0] ?? '';
  ids.forEach((id, index) => {
    if (!UUID.test(id)) {
      throw new TypeError('consolePath: an interpolated value is not a UUID');
    }
    path += id.toLowerCase() + (segments[index + 1] ?? '');
  });
  if (!path.startsWith('/v1/console/')) {
    throw new TypeError('consolePath: not a console path');
  }
  return path as BackendPath;
}

/** An opaque keyset cursor as the console writes it (docs/openapi.yaml `consoleCursor`). */
export const CURSOR_PATTERN = /^[A-Za-z0-9_-]{1,128}$/;

/** A keyset page request: `limit` 1..100, always sent (FRONTEND_PLAN F.4 F), and the cursor unchanged. */
export interface KeysetPage {
  readonly limit: number;
  readonly cursor?: string | undefined;
}

const FLAG_NAME = /^[a-z][A-Za-z]{0,31}$/;

/**
 * Appends a keyset page's query to a console path. Every value is validated here, so no unchecked
 * input reaches a backend URL: `limit` must be an integer from 1 to 100, the cursor must match
 * {@link CURSOR_PATTERN}, and a boolean filter (such as `includeRevoked`) is sent as `true` or
 * `false` under a fixed name. A cursor is bound to its filters, so they are sent on every page.
 */
export function withKeysetPage(path: BackendPath, page: KeysetPage, flags: Readonly<Record<string, boolean>> = {}): BackendPath {
  if (!Number.isInteger(page.limit) || page.limit < 1 || page.limit > 100) {
    throw new TypeError('withKeysetPage: limit outside 1..100');
  }
  if (page.cursor !== undefined && !CURSOR_PATTERN.test(page.cursor)) {
    throw new TypeError('withKeysetPage: malformed cursor');
  }
  const query = new URLSearchParams({ limit: String(page.limit) });
  if (page.cursor !== undefined) {
    query.set('cursor', page.cursor);
  }
  for (const [name, value] of Object.entries(flags)) {
    if (!FLAG_NAME.test(name) || typeof value !== 'boolean') {
      throw new TypeError('withKeysetPage: malformed filter');
    }
    query.set(name, String(value));
  }
  return `${path}?${query.toString()}` as BackendPath;
}

const QUERY_NAME = /^[a-z][A-Za-z]{0,31}$/;

/**
 * Appends a query to a console path. The values were validated by the caller (`#lib/paging.ts`,
 * `#lib/delivery-filters.ts`) and are encoded here by `URLSearchParams`; a parameter name outside
 * the console's camel-case form, or a path that already has a query, is refused.
 */
export function withQuery(path: BackendPath, query: URLSearchParams): BackendPath {
  if (path.includes('?')) {
    throw new TypeError('withQuery: the path already has a query');
  }
  for (const name of query.keys()) {
    if (!QUERY_NAME.test(name)) {
      throw new TypeError('withQuery: malformed parameter name');
    }
  }
  const text = query.toString();
  return (text === '' ? path : `${path}?${text}`) as BackendPath;
}

/**
 * Appends an event type as the last path segment (the subscription routes). Only a value of the
 * console's `eventType` pattern passes (lower-case letters, digits and single `.`, `_` or `-`
 * separators, at most 128 characters), so no other character reaches the URL's path.
 */
export function withEventType(path: BackendPath, eventType: string): BackendPath {
  if (path.includes('?') || !isEventType(eventType)) {
    throw new TypeError('withEventType: not an event type');
  }
  return `${path}/${eventType}` as BackendPath;
}

/**
 * The one value of `X-Confirm-Delete` that `DELETE /v1/console/me` accepts (docs/AUTH_PLAN.md A.7):
 * the BFF sends it only after the user typed the confirmation (FRONTEND_PLAN F.7 H).
 */
export const ACCOUNT_DELETION_CONFIRMATION = 'delete-my-account';

/** The console's `Idempotency-Key` (docs/openapi.yaml, replay): 1 to 128 of `[A-Za-z0-9._:-]`. */
export const IDEMPOTENCY_KEY_PATTERN = /^[A-Za-z0-9._:-]{1,128}$/;

export type BackendResult<T> = { readonly ok: true; readonly value: T } | { readonly ok: false; readonly problem: BackendProblem };

export interface BackendCall<T> {
  readonly method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  readonly path: BackendPath;
  readonly accessToken: string;
  readonly requestId: string;
  readonly body?: unknown;
  /** Validates a successful JSON answer; `null` for an answer without a body (204). */
  readonly schema: z.ZodType<T> | null;
  /** Sent as `Idempotency-Key` (replay); refused unless it matches {@link IDEMPOTENCY_KEY_PATTERN}. */
  readonly idempotencyKey?: string;
  /** Sent as `X-Confirm-Delete` (account deletion only); the type admits the one accepted value. */
  readonly confirmDeletion?: typeof ACCOUNT_DELETION_CONFIRMATION;
  /**
   * The value of a `204 No Content` for a call whose success is either a document (validated by
   * `schema`) or no body at all (account deletion: 202 with a body, or 204).
   */
  readonly noContentValue?: T;
  /**
   * Parses a successful answer's text instead of `JSON.parse` (the event's data keeps every number's
   * digits, `#lib/json-source.ts`); a parse error is an answer outside the contract.
   */
  readonly parse?: (text: string) => unknown;
  /**
   * This call's deadline in milliseconds, instead of the client's (`HOOKRELAY_BACKEND_TIMEOUT_MS`):
   * the account deletion, whose backend waits on Keycloak's admin API (dal/account.ts). 1 to
   * {@link MAX_CALL_TIMEOUT_MS}.
   */
  readonly timeoutMs?: number;
}

/** The longest deadline a single call may ask for. */
export const MAX_CALL_TIMEOUT_MS = 60_000;

export interface BackendClient {
  call<T>(request: BackendCall<T>): Promise<BackendResult<T>>;
}

export interface BackendClientOptions {
  readonly baseUrl: string;
  readonly timeoutMs: number;
  readonly fetch?: typeof fetch;
}

function mediaType(headers: Headers): string {
  return (headers.get('content-type') ?? '').split(';')[0]?.trim().toLowerCase() ?? '';
}

/** Reads at most {@link MAX_RESPONSE_BYTES}; `Content-Length` alone is not trusted. */
async function readLimited(response: Response): Promise<string> {
  const declared = Number(response.headers.get('content-length') ?? '0');
  if (declared > MAX_RESPONSE_BYTES) {
    await response.body?.cancel();
    throw new BackendError('too_large');
  }
  if (response.body === null) {
    return '';
  }
  const reader = response.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) {
      break;
    }
    total += value.byteLength;
    if (total > MAX_RESPONSE_BYTES) {
      await reader.cancel();
      throw new BackendError('too_large');
    }
    chunks.push(value);
  }
  try {
    return new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(chunks));
  } catch (error) {
    throw new BackendError('invalid_response', { cause: error });
  }
}

function parseJson(text: string, parse: (text: string) => unknown = JSON.parse): unknown {
  try {
    return parse(text);
  } catch (error) {
    throw new BackendError('invalid_response', { cause: error });
  }
}

/**
 * The server-only console client of docs/FRONTEND_PLAN.md F.2 H.7: bearer token, JSON,
 * `X-Request-Id`, no caching, no redirects, a deadline, a 1 MiB body limit, zod validation of
 * every success, problem documents as {@link BackendProblem}, and 401 as {@link SessionEndedError}.
 * It never sends a cookie. The hop to `http://backend:8080` is the beta's accepted internal
 * cleartext exception D-A18 (docs/AUTH_PLAN.md).
 */
export function createBackendClient(options: BackendClientOptions): BackendClient {
  const send = options.fetch ?? fetch;
  return {
    async call<T>(request: BackendCall<T>): Promise<BackendResult<T>> {
      if (request.idempotencyKey !== undefined && !IDEMPOTENCY_KEY_PATTERN.test(request.idempotencyKey)) {
        throw new TypeError('BackendClient: malformed Idempotency-Key');
      }
      if (request.confirmDeletion !== undefined && request.confirmDeletion !== ACCOUNT_DELETION_CONFIRMATION) {
        throw new TypeError('BackendClient: malformed X-Confirm-Delete');
      }
      if (request.timeoutMs !== undefined && !(Number.isInteger(request.timeoutMs) && request.timeoutMs >= 1 && request.timeoutMs <= MAX_CALL_TIMEOUT_MS)) {
        throw new TypeError('BackendClient: deadline outside 1..60000 ms');
      }
      let response: Response;
      let text: string;
      try {
        response = await send(`${options.baseUrl}${request.path}`, {
          method: request.method,
          headers: {
            Authorization: `Bearer ${request.accessToken}`,
            'Content-Type': 'application/json',
            Accept: 'application/json',
            'X-Request-Id': request.requestId,
            ...(request.idempotencyKey === undefined ? {} : { 'Idempotency-Key': request.idempotencyKey }),
            ...(request.confirmDeletion === undefined ? {} : { 'X-Confirm-Delete': request.confirmDeletion }),
          },
          ...(request.body === undefined ? {} : { body: JSON.stringify(request.body) }),
          cache: 'no-store',
          redirect: 'error',
          signal: AbortSignal.timeout(request.timeoutMs ?? options.timeoutMs),
        });
        if (response.status === 401) {
          await response.body?.cancel();
          throw new SessionEndedError();
        }
        text = await readLimited(response);
      } catch (error) {
        if (isSessionEndedError(error) || isBackendError(error)) {
          throw error;
        }
        const timedOut = error instanceof DOMException && error.name === 'TimeoutError';
        throw new BackendError(timedOut ? 'timeout' : 'unavailable', { cause: error });
      }
      const type = mediaType(response.headers);
      if (response.ok) {
        if (request.schema === null) {
          return { ok: true, value: undefined as T };
        }
        if (response.status === 204 && request.noContentValue !== undefined) {
          return { ok: true, value: request.noContentValue };
        }
        if (type !== 'application/json') {
          throw new BackendError('invalid_response');
        }
        const parsed = request.schema.safeParse(parseJson(text, request.parse));
        if (!parsed.success) {
          throw new BackendError('invalid_response');
        }
        return { ok: true, value: parsed.data };
      }
      const body = type === 'application/problem+json' ? parseJson(text) : undefined;
      return { ok: false, problem: toBackendProblem(response.status, body, response.headers.get('retry-after')) };
    },
  };
}
