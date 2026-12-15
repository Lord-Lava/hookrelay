import 'server-only';

import type { Logger } from '#server/log.ts';
import { isOidcGrantError } from '#server/oidc/client.ts';
import type { GrantedTokens, OidcClient } from '#server/oidc/client.ts';
import { hashId, isIssuedId } from '#server/session/store.ts';
import type { Clock, Session, SessionStore, SessionTokens } from '#server/session/store.ts';

/** The access token is refreshed when it expires within this window (F.2 H.5). */
export const REFRESH_AHEAD_MS = 30_000;
/** A session younger than this that ends at once marks the loop breaker's `fresh=1` (F.2 H.9). */
export const FRESH_SESSION_MS = 60_000;
/**
 * After a refresh found Keycloak unreachable, no refresh is attempted for this long, for any
 * session: a request that needs one answers at once instead of waiting for the refresh deadline
 * again (game day S-A1: every console request waited about 5 s). It is also the `Retry-After` of
 * the answers that say so.
 */
export const REFRESH_RETRY_AFTER_MS = 10_000;

/**
 * `unavailable`: the access token has expired and Keycloak could not refresh it (unreachable, too
 * slow or answering 5xx). The session is kept, so it refreshes once Keycloak answers again; the
 * caller must answer without the session's access token, which the console API would refuse.
 */
export type VerifyResult =
  | { readonly kind: 'live'; readonly session: Session }
  | { readonly kind: 'none' }
  | { readonly kind: 'ended'; readonly fresh: boolean }
  | { readonly kind: 'unavailable' };

type RefreshOutcome = 'refreshed' | 'ended' | 'unavailable';

/** The request a verification serves, for its log lines. */
export interface RequestContext {
  readonly requestId: string;
  readonly method: string;
}

export interface SessionVerifierOptions {
  readonly store: SessionStore;
  readonly oidc: OidcClient;
  readonly clock: Clock;
  readonly log: Logger;
  readonly onRefreshFailure: () => void;
}

/** The tokens to keep after a grant; the old refresh and ID tokens stay when none is returned. */
export function sessionTokens(granted: GrantedTokens, now: number, previous?: SessionTokens): SessionTokens {
  const refreshToken = granted.refreshToken ?? previous?.refreshToken;
  const idToken = granted.idToken ?? previous?.idToken;
  if (refreshToken === undefined || idToken === undefined) {
    throw new TypeError('the grant returned no refresh token or no ID token');
  }
  const refreshExpiresAt =
    granted.refreshExpiresInSeconds === undefined
      ? (previous?.refreshTokenExpiresAt ?? Number.POSITIVE_INFINITY)
      : now + granted.refreshExpiresInSeconds * 1000;
  return {
    accessToken: granted.accessToken,
    accessTokenExpiresAt: now + granted.expiresInSeconds * 1000,
    refreshToken,
    refreshTokenExpiresAt: refreshExpiresAt,
    idToken,
  };
}

/**
 * `verifySession`'s core (docs/FRONTEND_PLAN.md F.2 H.5, section 5.3 step 3): load the session
 * named by the cookie and refresh its access token when it expires within 30 seconds. The refresh
 * grant runs once per session at a time (concurrent requests await the same promise), because
 * Keycloak rotates refresh tokens and refuses a second use. `invalid_grant`, any other refusal or
 * invalid answer, or an expired refresh token ends the session; an unreachable Keycloak keeps it,
 * with the current access token while that is still valid and as `unavailable` once it has
 * expired. After an unreachable Keycloak, refreshes pause for {@link REFRESH_RETRY_AFTER_MS}.
 */
export class SessionVerifier {
  readonly #store: SessionStore;
  readonly #oidc: OidcClient;
  readonly #clock: Clock;
  readonly #log: Logger;
  readonly #onRefreshFailure: () => void;
  readonly #inFlight = new Map<string, Promise<RefreshOutcome>>();
  /** When refreshes may run again after Keycloak was found unreachable (the store's clock). */
  #refreshPausedUntil = Number.NEGATIVE_INFINITY;

  constructor(options: SessionVerifierOptions) {
    this.#store = options.store;
    this.#oidc = options.oidc;
    this.#clock = options.clock;
    this.#log = options.log;
    this.#onRefreshFailure = options.onRefreshFailure;
  }

  async verify(cookieValue: string | undefined, context: RequestContext): Promise<VerifyResult> {
    if (cookieValue === undefined) {
      return { kind: 'none' };
    }
    if (!isIssuedId(cookieValue)) {
      return { kind: 'ended', fresh: false };
    }
    const idHash = hashId(cookieValue);
    const session = this.#store.get(idHash);
    if (session === null) {
      return { kind: 'ended', fresh: false };
    }
    if (session.accessTokenExpiresAt - this.#clock() > REFRESH_AHEAD_MS) {
      return { kind: 'live', session };
    }
    const outcome = await this.#refreshOnce(session, context);
    if (outcome === 'ended') {
      // Freshness from the session itself, so concurrent requests that awaited the same refresh agree.
      this.#store.remove(idHash);
      return { kind: 'ended', fresh: this.#clock() - session.createdAt < FRESH_SESSION_MS };
    }
    if (outcome === 'unavailable' && session.accessTokenExpiresAt <= this.#clock()) {
      return { kind: 'unavailable' };
    }
    return { kind: 'live', session };
  }

  /** Deletes the store entry (the cookie is the route handler's business) and reports freshness. */
  end(idHash: string): { readonly kind: 'ended'; readonly fresh: boolean } {
    const session = this.#store.remove(idHash);
    const fresh = session !== null && this.#clock() - session.createdAt < FRESH_SESSION_MS;
    return { kind: 'ended', fresh };
  }

  /** The session's running refresh, `unavailable` while refreshes are paused, or a new refresh. */
  #refreshOnce(session: Session, context: RequestContext): Promise<RefreshOutcome> {
    const running = this.#inFlight.get(session.idHash);
    if (running !== undefined) {
      return running;
    }
    if (this.#clock() < this.#refreshPausedUntil) {
      return Promise.resolve('unavailable');
    }
    const refresh = this.#refresh(session, context).finally(() => {
      this.#inFlight.delete(session.idHash);
    });
    this.#inFlight.set(session.idHash, refresh);
    return refresh;
  }

  async #refresh(session: Session, context: RequestContext): Promise<RefreshOutcome> {
    const started = this.#clock();
    const record = (outcome: 'refresh_ok' | 'refresh_failed' | 'session_ended', status: number): void => {
      this.#log.request({
        level: outcome === 'refresh_ok' ? 'info' : 'warn',
        requestId: context.requestId,
        route: 'render',
        method: context.method,
        outcome,
        status,
        durationMs: this.#clock() - started,
        userSubject: session.subject,
      });
    };
    if (session.refreshTokenExpiresAt <= started) {
      this.#onRefreshFailure();
      record('session_ended', 401);
      return 'ended';
    }
    try {
      const granted = await this.#oidc.refresh(session.refreshToken, session.subject);
      const now = this.#clock();
      if (!this.#store.replaceTokens(session.idHash, sessionTokens(granted, now, session))) {
        // The session was deleted while the grant ran (a sign-out in another tab): it stays ended.
        record('session_ended', 401);
        return 'ended';
      }
      record('refresh_ok', 200);
      return 'refreshed';
    } catch (error) {
      this.#onRefreshFailure();
      // A refused or invalid answer ends the session; only an unreachable Keycloak keeps it.
      const ended = !isOidcGrantError(error) || error.failure !== 'unavailable';
      if (!ended) {
        this.#refreshPausedUntil = this.#clock() + REFRESH_RETRY_AFTER_MS;
      }
      record(ended ? 'session_ended' : 'refresh_failed', ended ? 401 : 502);
      return ended ? 'ended' : 'unavailable';
    }
  }
}

/**
 * Where a render path sends a browser whose session ended (F.2 H.9): the route handler that clears
 * the cookie and breaks redirect loops. `returnTo` must already be validated.
 */
export function sessionEndedPath(returnTo: string, fresh: boolean): string {
  const query = new URLSearchParams({ returnTo });
  if (fresh) {
    query.set('fresh', '1');
  }
  return `/auth/session-ended?${query.toString()}`;
}

/**
 * Where a render path sends a browser whose access token expired while Keycloak cannot refresh it:
 * the page that asks to try again (`/auth/sign-in-unavailable`). `returnTo` must already be validated.
 */
export function signInUnavailablePath(returnTo: string): string {
  return `/auth/sign-in-unavailable?${new URLSearchParams({ returnTo }).toString()}`;
}

/** Where a render path sends a browser without any session cookie. */
export function loginPath(returnTo: string): string {
  return `/auth/login?${new URLSearchParams({ returnTo }).toString()}`;
}
