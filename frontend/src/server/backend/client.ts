import 'server-only';

import type { z } from 'zod';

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

export type BackendResult<T> = { readonly ok: true; readonly value: T } | { readonly ok: false; readonly problem: BackendProblem };

export interface BackendCall<T> {
  readonly method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  readonly path: BackendPath;
  readonly accessToken: string;
  readonly requestId: string;
  readonly body?: unknown;
  /** Validates a successful JSON answer; `null` for an answer without a body (204). */
  readonly schema: z.ZodType<T> | null;
}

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

function parseJson(text: string): unknown {
  try {
    return JSON.parse(text) as unknown;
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
          },
          ...(request.body === undefined ? {} : { body: JSON.stringify(request.body) }),
          cache: 'no-store',
          redirect: 'error',
          signal: AbortSignal.timeout(options.timeoutMs),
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
        if (type !== 'application/json') {
          throw new BackendError('invalid_response');
        }
        const parsed = request.schema.safeParse(parseJson(text));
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
