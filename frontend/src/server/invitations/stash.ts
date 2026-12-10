import 'server-only';

import { z } from 'zod';

import { INVITATION_TOKEN } from '#lib/invitation-token.ts';
import { plainTextResponse } from '#lib/plain-text.ts';
import type { Bff } from '#server/bff.ts';
import { normaliseRequestId } from '#server/log.ts';
import type { Outcome } from '#server/log.ts';
import { assertSameOrigin } from '#server/security/origin.ts';
import { clientAddress } from '#server/security/rate-limit.ts';
import { INVITE_COOKIE, readCookie, serializeCookie } from '#server/session/cookies.ts';
import { base64Url, hashId, isIssuedId, systemRandom } from '#server/session/store.ts';
import type { Clock, RandomBytes } from '#server/session/store.ts';

/**
 * The invitation stash of docs/FRONTEND_PLAN.md F.4 H.2: it keeps an invitation token on the
 * server across the sign-in redirect, so the token never sits in browser storage or a URL. The
 * accept page posts the token from its URL fragment to `POST /invitations/stash`; the browser gets
 * only the `__Host-hr_invite` cookie, whose value names the entry. An entry is used once: it is
 * deleted when acceptance is attempted (whatever the outcome), on sign-out, on expiry, and when the
 * same browser stashes another token.
 */

export const STASH_MAX_ENTRIES = 10_000;
export const STASH_TTL_MS = 15 * 60_000;
export const INVITE_COOKIE_MAX_AGE_SECONDS = STASH_TTL_MS / 1000;
/**
 * The largest request body the stash reads; `Content-Length` and the stream are both bounded. This
 * is the second layer: Next.js reads a request body for proxy.ts before this handler runs, so the
 * edge (`deploy/caddy/dashboard-site.caddy`, 413 above 1 KiB) is what keeps a larger body out.
 */
export const STASH_MAX_BODY_BYTES = 1024;

interface Entry {
  readonly token: string;
  readonly createdAt: number;
}

export interface InvitationStashOptions {
  readonly clock: Clock;
  readonly random?: RandomBytes;
  readonly maxEntries?: number;
  readonly ttlMs?: number;
}

/**
 * A `Map` bounded at {@link STASH_MAX_ENTRIES} (the oldest entry is evicted first), keyed by the
 * SHA-256 of the cookie value, so the cookie value itself is never kept. Entries expire after 15
 * minutes; insertion order is creation order, so the sweep stops at the first live entry.
 */
export class InvitationStash {
  readonly #entries = new Map<string, Entry>();
  readonly #clock: Clock;
  readonly #random: RandomBytes;
  readonly #maxEntries: number;
  readonly #ttlMs: number;

  constructor(options: InvitationStashOptions) {
    this.#clock = options.clock;
    this.#random = options.random ?? systemRandom;
    this.#maxEntries = options.maxEntries ?? STASH_MAX_ENTRIES;
    this.#ttlMs = options.ttlMs ?? STASH_TTL_MS;
  }

  get size(): number {
    return this.#entries.size;
  }

  /**
   * Stores a well-formed token under a new 256-bit ID and returns the ID for the cookie; the entry
   * named by `previousId` (the browser's earlier stash) is deleted first.
   */
  put(token: string, previousId?: string): string {
    if (!INVITATION_TOKEN.test(token)) {
      throw new TypeError('InvitationStash.put: not an invitation token');
    }
    if (isIssuedId(previousId)) {
      this.#entries.delete(hashId(previousId));
    }
    this.sweep();
    while (this.#entries.size >= this.#maxEntries) {
      const [oldest] = this.#entries.keys();
      if (oldest === undefined) {
        break;
      }
      this.#entries.delete(oldest);
    }
    const id = base64Url(this.#random(32));
    this.#entries.set(hashId(id), { token, createdAt: this.#clock() });
    return id;
  }

  /** Whether `id` names a live entry, without using it (the accept page's state). */
  has(id: string | undefined): boolean {
    return isIssuedId(id) && this.#live(hashId(id)) !== null;
  }

  /** Reads and deletes the token: the entry is gone whatever the acceptance then answers. */
  take(id: string | undefined): string | null {
    if (!isIssuedId(id)) {
      return null;
    }
    const key = hashId(id);
    const entry = this.#live(key);
    this.#entries.delete(key);
    return entry?.token ?? null;
  }

  /** Deletes the entry named by `id`, if any (sign-out). */
  remove(id: string | undefined): void {
    if (isIssuedId(id)) {
      this.#entries.delete(hashId(id));
    }
  }

  /** Removes expired entries; returns how many (also run every 60 seconds by bff.ts). */
  sweep(): number {
    const now = this.#clock();
    let removed = 0;
    for (const [key, entry] of this.#entries) {
      if (now - entry.createdAt < this.#ttlMs) {
        break;
      }
      this.#entries.delete(key);
      removed += 1;
    }
    return removed;
  }

  #live(key: string): Entry | null {
    const entry = this.#entries.get(key);
    if (entry === undefined) {
      return null;
    }
    if (this.#clock() - entry.createdAt >= this.#ttlMs) {
      this.#entries.delete(key);
      return null;
    }
    return entry;
  }
}

const stashRequestSchema = z.object({ token: z.string().regex(INVITATION_TOKEN) }).strict();

const CONTENT_LENGTH = /^[0-9]{1,10}$/;

/** The body as text when it is at most {@link STASH_MAX_BODY_BYTES}; null otherwise. */
async function readBoundedBody(request: Request): Promise<string | null> {
  const declared = request.headers.get('content-length');
  if (declared !== null && (!CONTENT_LENGTH.test(declared) || Number(declared) > STASH_MAX_BODY_BYTES)) {
    await request.body?.cancel();
    return null;
  }
  if (request.body === null) {
    return '';
  }
  const reader = request.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) {
      break;
    }
    total += value.byteLength;
    if (total > STASH_MAX_BODY_BYTES) {
      await reader.cancel();
      return null;
    }
    chunks.push(value);
  }
  try {
    return new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(chunks));
  } catch {
    return null;
  }
}

function parseToken(text: string): string | null {
  let body: unknown;
  try {
    body = JSON.parse(text) as unknown;
  } catch {
    return null;
  }
  const parsed = stashRequestSchema.safeParse(body);
  return parsed.success ? parsed.data.token : null;
}

function isJson(request: Request): boolean {
  const type = (request.headers.get('content-type') ?? '').split(';')[0]?.trim().toLowerCase();
  return type === 'application/json';
}

/**
 * `POST /invitations/stash` (behind the proxy's Origin check, repeated here): the per-address
 * token bucket of `/auth/login` (the same bucket, so the stash cannot be used to bypass it), then a
 * JSON body `{"token"}` of at most 1 KiB with a well-formed token, else 400 and nothing stored.
 * Success is 204 with the `__Host-hr_invite` cookie (HttpOnly, Secure, SameSite=Lax, Path=/,
 * Max-Age=900); the token itself is never logged.
 */
export async function handleInvitationStash(request: Request, bff: Bff): Promise<Response> {
  const started = bff.clock();
  const requestId = normaliseRequestId(request.headers.get('x-request-id'));
  const finish = (outcome: Outcome, response: Response): Response => {
    bff.log.request({
      level: response.status >= 400 ? 'warn' : 'info',
      requestId,
      route: '/invitations/stash',
      method: request.method,
      outcome,
      status: response.status,
      durationMs: bff.clock() - started,
    });
    return response;
  };
  const refused = assertSameOrigin(request, bff.config.dashboardOrigin);
  if (refused !== undefined) {
    return finish('origin_rejected', refused);
  }
  const retryAfter = bff.loginLimiter.take(clientAddress(request.headers));
  if (retryAfter > 0) {
    const limited = plainTextResponse('Too many requests', 429);
    limited.headers.set('Retry-After', String(retryAfter));
    return finish('rate_limited', limited);
  }
  const text = isJson(request) ? await readBoundedBody(request) : null;
  const token = text === null ? null : parseToken(text);
  if (token === null) {
    await request.body?.cancel().catch(() => undefined);
    return finish('invalid_request', plainTextResponse('Bad Request', 400));
  }
  const previous = readCookie(request.headers.get('cookie'), INVITE_COOKIE);
  const id = bff.invitations.put(token, previous);
  const response = new Response(null, {
    status: 204,
    headers: {
      'Cache-Control': 'no-store',
      'Set-Cookie': serializeCookie(INVITE_COOKIE, id, INVITE_COOKIE_MAX_AGE_SECONDS),
    },
  });
  return finish('stashed', response);
}
