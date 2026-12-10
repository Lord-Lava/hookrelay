import 'server-only';

import { createHash, randomBytes } from 'node:crypto';

/** Milliseconds since the epoch; injected so that tests control time (testability rule). */
export type Clock = () => number;

/** A source of cryptographically random bytes; injected for the same reason. */
export type RandomBytes = (size: number) => Uint8Array;

export const systemClock: Clock = () => Date.now();
export const systemRandom: RandomBytes = (size) => randomBytes(size);

export function base64Url(bytes: Uint8Array): string {
  return Buffer.from(bytes).toString('base64url');
}

/** SHA-256 of a cookie value, base64url: the store key, so the cookie value itself is never kept. */
export function hashId(id: string): string {
  return createHash('sha256').update(id, 'utf8').digest('base64url');
}

/** A cookie value the BFF issued: 32 random bytes, base64url (43 characters). */
const ID_FORMAT = /^[A-Za-z0-9_-]{43}$/;

export function isIssuedId(value: string | undefined): value is string {
  return value !== undefined && ID_FORMAT.test(value);
}

export interface SessionTokens {
  readonly accessToken: string;
  readonly accessTokenExpiresAt: number;
  readonly refreshToken: string;
  readonly refreshTokenExpiresAt: number;
  readonly idToken: string;
}

/**
 * One signed-in browser (docs/FRONTEND_PLAN.md F.2 H.3). A class, not a plain object: React refuses
 * to serialize a class instance into a Client Component's props, and the tokens are private fields,
 * which `JSON.stringify`, object spread and `util.inspect` do not reveal (`toJSON` names the
 * subject only). The raw session ID is never stored; the store is keyed by its SHA-256.
 */
export class Session {
  readonly idHash: string;
  readonly subject: string;
  readonly createdAt: number;
  #lastSeenAt: number;
  #tokens: SessionTokens;

  constructor(idHash: string, subject: string, createdAt: number, tokens: SessionTokens) {
    this.idHash = idHash;
    this.subject = subject;
    this.createdAt = createdAt;
    this.#lastSeenAt = createdAt;
    this.#tokens = tokens;
  }

  get lastSeenAt(): number {
    return this.#lastSeenAt;
  }

  get accessToken(): string {
    return this.#tokens.accessToken;
  }

  get accessTokenExpiresAt(): number {
    return this.#tokens.accessTokenExpiresAt;
  }

  get refreshToken(): string {
    return this.#tokens.refreshToken;
  }

  get refreshTokenExpiresAt(): number {
    return this.#tokens.refreshTokenExpiresAt;
  }

  get idToken(): string {
    return this.#tokens.idToken;
  }

  /** Called by the store only. */
  markSeen(now: number): void {
    this.#lastSeenAt = now;
  }

  /** Called by the store only, after a refresh grant. */
  replaceTokens(tokens: SessionTokens): void {
    this.#tokens = tokens;
  }

  toJSON(): { subject: string } {
    return { subject: this.subject };
  }
}

export interface SessionStoreOptions {
  readonly clock: Clock;
  readonly random?: RandomBytes;
  readonly maxEntries: number;
  readonly idleSeconds: number;
  readonly absoluteSeconds: number;
}

export interface NewSession extends SessionTokens {
  readonly subject: string;
}

/**
 * Sessions one Keycloak subject may hold at once. At the cap, a new sign-in evicts that subject's
 * own least recently used session, so one account that scripts sign-ins (self-registration is on,
 * and an SSO cookie needs no password) cannot push other users out of the store.
 */
export const MAX_SESSIONS_PER_SUBJECT = 10;

/** The earlier of a live session's two deadlines, as {@link SessionStore.peekDeadline} reads it. */
export interface SessionDeadline {
  /** Milliseconds from the store's clock now until the session ends; always positive. */
  readonly remainingMs: number;
  /** The timeout that ends the session first. */
  readonly limit: 'idle' | 'absolute';
}

/** `lastSeenAt` is rewritten on a read at most once per this interval (F.2 H.4). */
export const LAST_SEEN_THROTTLE_MS = 60_000;

/**
 * The bounded in-memory session store of docs/FRONTEND_PLAN.md F.2 H.4 (D-F06). A `Map` in least
 * recently used order (every read moves the entry to the end), at most
 * {@link MAX_SESSIONS_PER_SUBJECT} sessions per subject (the subject's least recently used one is
 * evicted) and at most `maxEntries` in all (the least recently used one is evicted), idle and
 * absolute timeouts checked on every read and by {@link sweep}. No persistence: a restart signs
 * everyone out of the BFF, and the next request signs in again through Keycloak's SSO session.
 */
export class SessionStore {
  readonly #sessions = new Map<string, Session>();
  /** The ID hashes of each subject's sessions, in the same least recently used order. */
  readonly #bySubject = new Map<string, Set<string>>();
  readonly #clock: Clock;
  readonly #random: RandomBytes;
  readonly #maxEntries: number;
  readonly #idleMs: number;
  readonly #absoluteMs: number;

  constructor(options: SessionStoreOptions) {
    this.#clock = options.clock;
    this.#random = options.random ?? systemRandom;
    this.#maxEntries = options.maxEntries;
    this.#idleMs = options.idleSeconds * 1000;
    this.#absoluteMs = options.absoluteSeconds * 1000;
  }

  get size(): number {
    return this.#sessions.size;
  }

  /** Creates a session under a new random ID; the ID goes into the cookie and nowhere else. */
  create(input: NewSession): { readonly id: string; readonly session: Session } {
    const id = base64Url(this.#random(32));
    const idHash = hashId(id);
    const { subject, ...tokens } = input;
    const session = new Session(idHash, subject, this.#clock(), tokens);
    const own = this.#bySubject.get(subject) ?? new Set<string>();
    for (const oldestOwn of own) {
      if (own.size < MAX_SESSIONS_PER_SUBJECT) {
        break;
      }
      this.#delete(oldestOwn);
    }
    while (this.#sessions.size >= this.#maxEntries) {
      const [oldest] = this.#sessions.keys();
      if (oldest === undefined) {
        break;
      }
      this.#delete(oldest);
    }
    this.#sessions.set(idHash, session);
    own.add(idHash);
    this.#bySubject.set(subject, own);
    return { id, session };
  }

  /** The live session, with `lastSeenAt` rewritten at most once a minute; null when gone or expired. */
  get(idHash: string): Session | null {
    const session = this.#live(idHash);
    if (session === null) {
      return null;
    }
    const now = this.#clock();
    if (now - session.lastSeenAt >= LAST_SEEN_THROTTLE_MS) {
      session.markSeen(now);
    }
    this.#sessions.delete(idHash);
    this.#sessions.set(idHash, session);
    const own = this.#bySubject.get(session.subject);
    own?.delete(idHash);
    own?.add(idHash);
    return session;
  }

  /** Rewrites `lastSeenAt` without the throttle (F.9's "extend"); false when the session is gone. */
  touch(idHash: string): boolean {
    const session = this.#live(idHash);
    if (session === null) {
      return false;
    }
    session.markSeen(this.#clock());
    return true;
  }

  /**
   * Milliseconds until the earlier of the idle and absolute deadlines, without updating
   * `lastSeenAt`; null at or after either deadline.
   */
  peek(idHash: string): number | null {
    return this.peekDeadline(idHash)?.remainingMs ?? null;
  }

  /**
   * {@link peek} with the limit that ends the session first (F.9's `getIdleDeadline()`): `idle`
   * when `lastSeenAt + idle` comes first, `absolute` when `createdAt + absolute` does (or both fall
   * on the same instant, because no activity can move it). Reads only: no `lastSeenAt` update, no
   * change of the least recently used order. Null at or after either deadline.
   */
  peekDeadline(idHash: string): SessionDeadline | null {
    const session = this.#sessions.get(idHash);
    if (session === undefined) {
      return null;
    }
    const idleAt = session.lastSeenAt + this.#idleMs;
    const absoluteAt = session.createdAt + this.#absoluteMs;
    const remainingMs = Math.min(idleAt, absoluteAt) - this.#clock();
    if (remainingMs <= 0) {
      return null;
    }
    return { remainingMs, limit: absoluteAt <= idleAt ? 'absolute' : 'idle' };
  }

  /** Replaces the tokens after a refresh grant; false when the session ended meanwhile. */
  replaceTokens(idHash: string, tokens: SessionTokens): boolean {
    const session = this.#sessions.get(idHash);
    if (session === undefined) {
      return false;
    }
    session.replaceTokens(tokens);
    return true;
  }

  /** Removes the entry and returns it, live or expired (sign-out still needs its ID token). */
  remove(idHash: string): Session | null {
    const session = this.#sessions.get(idHash);
    this.#delete(idHash);
    return session ?? null;
  }

  /** Removes every expired entry; returns how many (run every 60 seconds by bff.ts). */
  sweep(): number {
    const now = this.#clock();
    let removed = 0;
    for (const [idHash, session] of this.#sessions) {
      if (this.#deadline(session) <= now) {
        this.#delete(idHash);
        removed += 1;
      }
    }
    return removed;
  }

  #deadline(session: Session): number {
    return Math.min(session.lastSeenAt + this.#idleMs, session.createdAt + this.#absoluteMs);
  }

  #live(idHash: string): Session | null {
    const session = this.#sessions.get(idHash);
    if (session === undefined) {
      return null;
    }
    if (this.#deadline(session) <= this.#clock()) {
      this.#delete(idHash);
      return null;
    }
    return session;
  }

  /** Deletes an entry from the store and from its subject's index. */
  #delete(idHash: string): void {
    const session = this.#sessions.get(idHash);
    if (session === undefined) {
      return;
    }
    this.#sessions.delete(idHash);
    const own = this.#bySubject.get(session.subject);
    own?.delete(idHash);
    if (own?.size === 0) {
      this.#bySubject.delete(session.subject);
    }
  }
}
