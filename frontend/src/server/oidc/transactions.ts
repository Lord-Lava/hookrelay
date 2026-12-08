import 'server-only';

import { base64Url, hashId, systemRandom } from '#server/session/store.ts';
import type { Clock, RandomBytes } from '#server/session/store.ts';

/** One sign-in attempt (docs/FRONTEND_PLAN.md F.2 H.2): single use, 10 minutes. */
export interface LoginTransaction {
  /** 32 random bytes, base64url. */
  readonly state: string;
  /** 32 random bytes, base64url. */
  readonly nonce: string;
  /** PKCE code verifier: 32 random bytes, base64url (43 characters of the unreserved set). */
  readonly codeVerifier: string;
  /** A path already validated by return-to.ts. */
  readonly returnTo: string;
  readonly createdAt: number;
}

export interface LoginTransactionsOptions {
  readonly clock: Clock;
  readonly random?: RandomBytes;
  readonly maxEntries?: number;
  readonly ttlMs?: number;
}

export const LOGIN_TRANSACTION_TTL_MS = 600_000;
export const LOGIN_TRANSACTION_MAX_ENTRIES = 10_000;

/**
 * Pending sign-ins, keyed by the SHA-256 of the ID in the `__Host-hr_login` cookie: at most
 * 10,000 (the oldest is evicted), each valid for 10 minutes and readable once ({@link take}
 * deletes it, whatever the callback then finds).
 */
export class LoginTransactions {
  readonly #entries = new Map<string, LoginTransaction>();
  readonly #clock: Clock;
  readonly #random: RandomBytes;
  readonly #maxEntries: number;
  readonly #ttlMs: number;

  constructor(options: LoginTransactionsOptions) {
    this.#clock = options.clock;
    this.#random = options.random ?? systemRandom;
    this.#maxEntries = options.maxEntries ?? LOGIN_TRANSACTION_MAX_ENTRIES;
    this.#ttlMs = options.ttlMs ?? LOGIN_TRANSACTION_TTL_MS;
  }

  get size(): number {
    return this.#entries.size;
  }

  create(returnTo: string): { readonly id: string; readonly transaction: LoginTransaction } {
    this.sweep();
    while (this.#entries.size >= this.#maxEntries) {
      const oldest = this.#entries.keys().next();
      if (oldest.done) {
        break;
      }
      this.#entries.delete(oldest.value);
    }
    const id = base64Url(this.#random(32));
    const transaction: LoginTransaction = Object.freeze({
      state: base64Url(this.#random(32)),
      nonce: base64Url(this.#random(32)),
      codeVerifier: base64Url(this.#random(32)),
      returnTo,
      createdAt: this.#clock(),
    });
    this.#entries.set(hashId(id), transaction);
    return { id, transaction };
  }

  /** Reads and deletes the transaction; null when unknown, already used or older than 10 minutes. */
  take(id: string): LoginTransaction | null {
    const key = hashId(id);
    const transaction = this.#entries.get(key);
    this.#entries.delete(key);
    if (transaction === undefined || this.#clock() - transaction.createdAt >= this.#ttlMs) {
      return null;
    }
    return transaction;
  }

  /** Removes expired entries; insertion order is creation order, so they are at the front. */
  sweep(): number {
    const now = this.#clock();
    let removed = 0;
    for (const [key, transaction] of this.#entries) {
      if (now - transaction.createdAt < this.#ttlMs) {
        break;
      }
      this.#entries.delete(key);
      removed += 1;
    }
    return removed;
  }
}
