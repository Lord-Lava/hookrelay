import 'server-only';

import type { Clock } from '#server/session/store.ts';

/**
 * What a request or an OIDC step ended in (docs/FRONTEND_PLAN.md F.2 H.10). A closed list, so a
 * log line can never carry free text from a request, a token response or an error message.
 */
export type Outcome =
  | 'ok'
  | 'origin_rejected'
  | 'rate_limited'
  | 'method_not_allowed'
  | 'login_started'
  | 'login_completed'
  | 'login_expired'
  | 'login_error'
  | 'state_mismatch'
  | 'token_exchange_failed'
  | 'refresh_ok'
  | 'refresh_failed'
  | 'session_ended'
  | 'session_live'
  | 'loop_breaker'
  | 'sign_in_unavailable'
  | 'signed_out'
  | 'backend_error'
  | 'stashed'
  | 'theme_saved'
  | 'invalid_request';

/** Route patterns and render steps, never raw URLs: paths of later pages carry IDs. */
export type RouteLabel =
  | '/auth/login'
  | '/auth/callback'
  | '/auth/logout'
  | '/auth/session-ended'
  | '/auth/sign-in-unavailable'
  | '/invitations/stash'
  | '/account/theme'
  | '/projects/[projectId]/events/[eventId]/data'
  | 'proxy'
  | 'render'
  | 'action';

export interface RequestLogEntry {
  readonly level?: 'info' | 'warn' | 'error';
  readonly requestId: string;
  readonly route: RouteLabel;
  readonly method: string;
  readonly outcome: Outcome;
  readonly status: number;
  readonly durationMs: number;
  /** The Keycloak subject; only after sign-in. */
  readonly userSubject?: string | undefined;
}

export interface StatsEntry {
  readonly liveSessions: number;
  readonly loginTransactions: number;
  /** Invitation tokens kept across a sign-in (docs/FRONTEND_PLAN.md F.4 H.2). */
  readonly invitationStashEntries: number;
  /** Refresh grants that failed since the previous line. */
  readonly refreshFailures: number;
}

/**
 * A server error that Next.js captured (instrumentation.ts `onRequestError`): the request's ID and
 * the error's digest, the identifier error.tsx shows, so either one finds the other. Never the
 * error's message or stack, the request's path or its headers.
 */
export interface RequestErrorEntry {
  readonly requestId: string | undefined;
  readonly digest: string | undefined;
  readonly routeType: string;
  /** The route's file path ("/(dashboard)/organizations/[organizationId]/members"), never a URL. */
  readonly routePath: string;
}

export interface Logger {
  request(entry: RequestLogEntry): void;
  stats(entry: StatsEntry): void;
  configInvalid(variables: readonly string[]): void;
  requestError(entry: RequestErrorEntry): void;
}

/** What a Server Action ended in; `session_ended` for the idle warning's actions on a session that is gone (F.9). */
export type ActionOutcome = Extract<Outcome, 'ok' | 'backend_error' | 'invalid_request' | 'session_ended'>;

/** The one log line of a Server Action (F.2 H.10): its outcome and status, never its form data or result. */
export function actionEntry(outcome: ActionOutcome, status: number, requestId: string, durationMs: number, userSubject?: string): RequestLogEntry {
  return { level: outcome === 'ok' ? 'info' : 'warn', requestId, route: 'action', method: 'POST', outcome, status, durationMs, userSubject };
}

export type LineWriter = (line: string) => void;

export const stdoutWriter: LineWriter = (line) => {
  process.stdout.write(`${line}\n`);
};

const METHODS: ReadonlySet<string> = new Set(['GET', 'HEAD', 'OPTIONS', 'POST', 'PUT', 'PATCH', 'DELETE']);
const REQUEST_ID = /^[A-Za-z0-9._:-]{1,64}$/;
const SUBJECT = /^[A-Za-z0-9-]{1,64}$/;
const VARIABLE = /^[A-Z0-9_]{1,64}$/;
const DIGEST = /^[A-Za-z0-9_-]{1,64}$/;
const ROUTE_TYPES: ReadonlySet<string> = new Set(['render', 'route', 'action', 'proxy']);
const ROUTE_PATH = /^\/[A-Za-z0-9_.()[\]/@-]{0,200}$/;

/** The request ID the backend accepts (docs/openapi.yaml `RequestId`), or a new UUID. */
export function normaliseRequestId(value: string | null | undefined): string {
  return value !== null && value !== undefined && REQUEST_ID.test(value) ? value : crypto.randomUUID();
}

/**
 * One JSON line per request handled by a route handler and per OIDC step, plus a `bff_stats` line
 * every 60 seconds (F.2 H.10) and a `bff_request_error` line per server error Next.js captured. Every field is typed and bounded: the logger has no field for
 * cookies, `Authorization`, tokens, `code`, `state`, `nonce`, invitation tokens, one-time secrets,
 * bodies or query strings, and the string fields it has are checked against fixed patterns.
 */
export function createLogger(write: LineWriter = stdoutWriter, clock: Clock = Date.now): Logger {
  const time = (): string => new Date(clock()).toISOString();
  return {
    request(entry) {
      write(
        JSON.stringify({
          time: time(),
          level: entry.level ?? 'info',
          event: 'bff_request',
          requestId: REQUEST_ID.test(entry.requestId) ? entry.requestId : 'invalid',
          route: entry.route,
          method: METHODS.has(entry.method) ? entry.method : 'OTHER',
          outcome: entry.outcome,
          status: Math.trunc(entry.status),
          durationMs: Math.max(0, Math.round(entry.durationMs)),
          ...(entry.userSubject !== undefined && SUBJECT.test(entry.userSubject)
            ? { userSubject: entry.userSubject }
            : {}),
        }),
      );
    },
    stats(entry) {
      write(
        JSON.stringify({
          time: time(),
          level: 'info',
          event: 'bff_stats',
          liveSessions: entry.liveSessions,
          loginTransactions: entry.loginTransactions,
          invitationStashEntries: entry.invitationStashEntries,
          refreshFailures: entry.refreshFailures,
        }),
      );
    },
    requestError(entry) {
      write(
        JSON.stringify({
          time: time(),
          level: 'error',
          event: 'bff_request_error',
          requestId: entry.requestId === undefined ? 'none' : REQUEST_ID.test(entry.requestId) ? entry.requestId : 'invalid',
          digest: entry.digest === undefined ? 'none' : DIGEST.test(entry.digest) ? entry.digest : 'invalid',
          routeType: ROUTE_TYPES.has(entry.routeType) ? entry.routeType : 'other',
          routePath: ROUTE_PATH.test(entry.routePath) ? entry.routePath : 'invalid',
        }),
      );
    },
    configInvalid(variables) {
      write(
        JSON.stringify({
          time: time(),
          level: 'error',
          event: 'bff_config_invalid',
          variables: variables.filter((name) => VARIABLE.test(name)),
        }),
      );
    },
  };
}
