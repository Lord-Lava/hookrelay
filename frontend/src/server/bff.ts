import 'server-only';

import { createBackendClient } from '#server/backend/client.ts';
import type { BackendClient } from '#server/backend/client.ts';
import { isConfigError, loadConfig } from '#server/config.ts';
import type { DashboardConfig } from '#server/config.ts';
import { createLogger, stdoutWriter } from '#server/log.ts';
import type { LineWriter, Logger } from '#server/log.ts';
import { InvitationStash } from '#server/invitations/stash.ts';
import { createOidcClient } from '#server/oidc/client.ts';
import type { OidcClient, OidcClientOptions } from '#server/oidc/client.ts';
import { LoginTransactions } from '#server/oidc/transactions.ts';
import { TokenBucketLimiter } from '#server/security/rate-limit.ts';
import { SessionStore, systemClock, systemRandom } from '#server/session/store.ts';
import type { Clock, RandomBytes } from '#server/session/store.ts';
import { SessionVerifier } from '#server/session/verify.ts';

/** Sign-in starts per client address and minute (docs/FRONTEND_PLAN.md section 7). */
export const LOGIN_STARTS_PER_MINUTE = 30;
const LIMITER_MAX_KEYS = 10_000;
const HOUSEKEEPING_INTERVAL_MS = 60_000;

/** The BFF of one Next.js process: configuration, stores and clients, wired once. */
export interface Bff {
  readonly config: DashboardConfig;
  readonly clock: Clock;
  readonly log: Logger;
  readonly sessions: SessionStore;
  readonly transactions: LoginTransactions;
  /** Invitation tokens across the sign-in redirect (F.4 H.2). */
  readonly invitations: InvitationStash;
  /** Sign-in starts and invitation stashes per client address (one bucket for both). */
  readonly loginLimiter: TokenBucketLimiter;
  readonly oidc: OidcClient;
  readonly verifier: SessionVerifier;
  readonly backend: BackendClient;
  /** Refresh failures since the last `bff_stats` line ({@link writeStats} resets it). */
  readonly counters: { refreshFailures: number };
}

export interface BffDependencies {
  readonly clock?: Clock;
  readonly random?: RandomBytes;
  /** Used for the console requests; the global `fetch` by default. */
  readonly fetch?: typeof fetch;
  readonly write?: LineWriter;
  /** The OIDC client's request deadlines; its defaults otherwise (tests shorten them). */
  readonly oidcTimeouts?: OidcClientOptions;
}

export function createBff(config: DashboardConfig, dependencies: BffDependencies = {}): Bff {
  const clock = dependencies.clock ?? systemClock;
  const random = dependencies.random ?? systemRandom;
  const log = createLogger(dependencies.write ?? stdoutWriter, clock);
  const sessions = new SessionStore({
    clock,
    random,
    maxEntries: config.sessionMaxEntries,
    idleSeconds: config.sessionIdleSeconds,
    absoluteSeconds: config.sessionAbsoluteSeconds,
  });
  const oidc = createOidcClient(config, dependencies.oidcTimeouts);
  const counters = { refreshFailures: 0 };
  return {
    config,
    clock,
    log,
    sessions,
    transactions: new LoginTransactions({ clock, random }),
    invitations: new InvitationStash({ clock, random }),
    loginLimiter: new TokenBucketLimiter({ clock, perMinute: LOGIN_STARTS_PER_MINUTE, maxKeys: LIMITER_MAX_KEYS }),
    oidc,
    verifier: new SessionVerifier({
      store: sessions,
      oidc,
      clock,
      log,
      onRefreshFailure: () => {
        counters.refreshFailures += 1;
      },
    }),
    backend: createBackendClient({
      baseUrl: config.backendInternalUrl,
      timeoutMs: config.backendTimeoutMs,
      ...(dependencies.fetch === undefined ? {} : { fetch: dependencies.fetch }),
    }),
    counters,
  };
}

/** Sweeps expired entries and writes the `bff_stats` line (F.2 H.10). */
export function writeStats(bff: Bff): void {
  bff.sessions.sweep();
  bff.transactions.sweep();
  bff.invitations.sweep();
  bff.log.stats({
    liveSessions: bff.sessions.size,
    loginTransactions: bff.transactions.size,
    invitationStashEntries: bff.invitations.size,
    refreshFailures: bff.counters.refreshFailures,
  });
  bff.counters.refreshFailures = 0;
}

// One instance per process, on globalThis: Next.js evaluates a module once per bundle, and every
// route handler and Server Component must see the same session store. Their own copies of the
// classes differ from the ones that built this instance, so errors from it are tested with the
// guards of #server/errors.ts, never with instanceof.
const GLOBAL_KEY = Symbol.for('hookrelay.dashboard.bff');
const HOUSEKEEPING_KEY = Symbol.for('hookrelay.dashboard.bff.housekeeping');
type BffGlobal = { [GLOBAL_KEY]?: Bff; [HOUSEKEEPING_KEY]?: ReturnType<typeof setInterval> };

export function getBff(): Bff {
  const holder = globalThis as BffGlobal;
  holder[GLOBAL_KEY] ??= createBff(loadConfig());
  return holder[GLOBAL_KEY];
}

/**
 * Called by `register()` at server start: validates the configuration (an invalid one logs the
 * variable names and stops the process with status 1) and starts the 60-second housekeeping.
 */
export function startBff(exit: (code: number) => never = process.exit): void {
  let bff: Bff;
  try {
    bff = getBff();
  } catch (error) {
    if (isConfigError(error)) {
      createLogger().configInvalid(error.variables);
      exit(1);
    }
    throw error;
  }
  const holder = globalThis as BffGlobal;
  if (holder[HOUSEKEEPING_KEY] === undefined) {
    holder[HOUSEKEEPING_KEY] = setInterval(() => writeStats(bff), HOUSEKEEPING_INTERVAL_MS);
    holder[HOUSEKEEPING_KEY].unref();
  }
}
