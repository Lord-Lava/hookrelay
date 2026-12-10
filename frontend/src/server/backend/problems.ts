import 'server-only';

import { z } from 'zod';

import { hasErrorKind, markErrorKind } from '#server/errors.ts';

/** An RFC 9457 problem from the console API, reduced to what a page may show (F.2 H.7). */
export interface BackendProblem {
  readonly status: number;
  readonly type: string;
  readonly title: string;
  readonly detail: string | null;
  /** From `Retry-After` (delta-seconds), for 429 and 503. */
  readonly retryAfterSeconds?: number;
  /** A 400's field errors (`Problem.errors`: field name to a fixed sentence of the API). */
  readonly errors?: Readonly<Record<string, string>>;
  /**
   * The organizations of `DELETE /v1/console/me`'s 409 `last-owner` (docs/openapi.yaml
   * `AccountDeletionLastOwnerProblem`): those the caller is the only owner of, at most 100 UUIDs.
   */
  readonly organizationIds?: readonly string[];
}

/** The console answered 401: the access token is no longer accepted, so the session ends (H.9). */
export class SessionEndedError extends Error {
  constructor() {
    super('The console API refused the session');
    this.name = 'SessionEndedError';
    markErrorKind(this, 'SessionEndedError');
  }
}

/** Whether `value` is a {@link SessionEndedError} of any bundle (never use `instanceof`: `#server/errors.ts`). */
export function isSessionEndedError(value: unknown): value is SessionEndedError {
  return hasErrorKind(value, 'SessionEndedError');
}

export type BackendFailure = 'timeout' | 'unavailable' | 'too_large' | 'invalid_response';

/**
 * The backend could not be used: a timeout, a transport error or redirect, a body over 1 MiB, or an
 * answer that is not what the contract promises. The message is a fixed sentence per kind, never
 * the response or the request.
 */
export class BackendError extends Error {
  readonly failure: BackendFailure;

  constructor(failure: BackendFailure, options?: { cause: unknown }) {
    super(`Backend call failed: ${failure}`, options);
    this.name = 'BackendError';
    this.failure = failure;
    markErrorKind(this, 'BackendError');
  }
}

/** Whether `value` is a {@link BackendError} of any bundle (never use `instanceof`: `#server/errors.ts`). */
export function isBackendError(value: unknown): value is BackendError {
  return hasErrorKind(value, 'BackendError');
}

/** The fields of the console's `Problem` schema that the dashboard reads; others are dropped. */
export const problemSchema = z.object({
  type: z.string().max(200),
  title: z.string().max(200),
  status: z.int().min(400).max(599),
  detail: z.string().max(1000).optional(),
});

/** `Problem.errors` of a 400: at most 20 fields; malformed maps are dropped, not the whole problem. */
const fieldErrorsSchema = z
  .record(z.string().regex(/^[A-Za-z][A-Za-z0-9_.]{0,63}$/), z.string().max(300))
  .refine((errors) => Object.keys(errors).length <= 20);

/** `organizationIds` of the last-owner problem: 1 to 100 UUIDs; a malformed list is dropped, not the problem. */
const organizationIdsSchema = z.array(z.uuid()).min(1).max(100);

const RETRY_AFTER = /^[0-9]{1,5}$/;

export function retryAfterSeconds(header: string | null): number | undefined {
  return header !== null && RETRY_AFTER.test(header.trim()) ? Number(header.trim()) : undefined;
}

export function toBackendProblem(status: number, body: unknown, retryAfter: string | null): BackendProblem {
  const parsed = problemSchema.safeParse(body);
  const seconds = retryAfterSeconds(retryAfter);
  const errors =
    typeof body === 'object' && body !== null && 'errors' in body ? fieldErrorsSchema.safeParse(body.errors) : null;
  const organizationIds =
    typeof body === 'object' && body !== null && 'organizationIds' in body ? organizationIdsSchema.safeParse(body.organizationIds) : null;
  return {
    status,
    type: parsed.success ? parsed.data.type : 'about:blank',
    title: parsed.success ? parsed.data.title : 'Backend error',
    detail: parsed.success ? (parsed.data.detail ?? null) : null,
    ...(seconds === undefined ? {} : { retryAfterSeconds: seconds }),
    ...(parsed.success && errors?.success === true ? { errors: errors.data } : {}),
    ...(parsed.success && organizationIds?.success === true
      ? { organizationIds: organizationIds.data.map((id) => id.toLowerCase()) }
      : {}),
  };
}
