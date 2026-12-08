import 'server-only';

import type { Clock } from '#server/session/store.ts';

export interface TokenBucketOptions {
  readonly clock: Clock;
  /** Requests a key may make at once; also the number refilled per minute. */
  readonly perMinute: number;
  /** At most this many keys are tracked; the least recently used one is dropped first. */
  readonly maxKeys: number;
}

interface Bucket {
  tokens: number;
  updatedAt: number;
}

const MINUTE_MS = 60_000;

/**
 * A per-key token bucket in process memory (docs/FRONTEND_PLAN.md section 7: 30 sign-in starts
 * per minute per client address, behind the edge's own limit). It bounds how fast one address can
 * fill the login-transaction store; the store itself stays bounded whatever the limiter allows.
 */
export class TokenBucketLimiter {
  readonly #clock: Clock;
  readonly #perMinute: number;
  readonly #maxKeys: number;
  readonly #buckets = new Map<string, Bucket>();

  constructor(options: TokenBucketOptions) {
    this.#clock = options.clock;
    this.#perMinute = options.perMinute;
    this.#maxKeys = options.maxKeys;
  }

  /** Takes one token for `key`; returns 0 when allowed, else the seconds until one is free. */
  take(key: string): number {
    const now = this.#clock();
    const previous = this.#buckets.get(key);
    const bucket: Bucket = previous ?? { tokens: this.#perMinute, updatedAt: now };
    const refilled = ((now - bucket.updatedAt) / MINUTE_MS) * this.#perMinute;
    bucket.tokens = Math.min(this.#perMinute, bucket.tokens + Math.max(0, refilled));
    bucket.updatedAt = now;
    this.#buckets.delete(key);
    if (this.#buckets.size >= this.#maxKeys) {
      const oldest = this.#buckets.keys().next();
      if (!oldest.done) {
        this.#buckets.delete(oldest.value);
      }
    }
    this.#buckets.set(key, bucket);
    if (bucket.tokens >= 1) {
      bucket.tokens -= 1;
      return 0;
    }
    return Math.max(1, Math.ceil(((1 - bucket.tokens) / this.#perMinute) * 60));
  }
}

const ADDRESS = /^[0-9A-Fa-f:.]{2,45}$/;

/**
 * The client address that Caddy, the only ingress, writes as the last `X-Forwarded-For` entry;
 * `unknown` when absent or malformed (local runs without Caddy share one bucket).
 */
export function clientAddress(headers: Pick<Headers, 'get'>): string {
  const forwarded = headers.get('x-forwarded-for');
  const last = forwarded?.split(',').at(-1)?.trim();
  return last !== undefined && ADDRESS.test(last) ? last : 'unknown';
}
