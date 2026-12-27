// The waitlist Worker's request pipeline (plan 11.4 and 11.5, ADR-042 decision 8). An exact route
// table (anything else 404; a known path with another method 405 with Allow), then for every route
// the guards in order: the configuration (503), maintenance mode (503 on every mutating route),
// Content-Type (415), Origin and Sec-Fetch-Site on the JSON routes (403; exempt are only the one-click
// route, exception B, and the provider's events, which their signature authenticates), the end of the waitlist and
// the country of a new sign-up (410 and 403, src/end.ts and src/country.ts), the rate-limit binding (429), the body cap (413; 4 KiB, or 64 KiB for a provider's event) and the
// schema-version gate (503), before the handler runs. Every response carries the common headers of src/http.ts and no cookie;
// every request ends in one log line without personal data.
import { ConfigError, loadConfig, type Config, type Env } from './config.ts';
import type { ChallengeVerifier } from './challenge.ts';
import { stubVerifier, turnstileVerifier } from './challenge.ts';
import { requireListedCountry } from './country.ts';
import { reached, requireOpen } from './end.ts';
import { HttpError, mediaType, problem, readCapped } from './http.ts';
import { logLine, type Logger } from './log.ts';
import type { MailTransport } from './mail.ts';
import { captureTransport } from './mail.ts';
import { resendTransport } from './resend.ts';
import type { ExecutionContext, RateLimit, ScheduledController } from './platform.ts';
import { randomBytes, toHex } from './crypto.ts';
import { limiterKey } from './subjects.ts';
import { submit } from './handlers/submit.ts';
import { confirm } from './handlers/confirm.ts';
import { acknowledgeEvent, linkExpired, withdrawalWithoutStorage } from './handlers/after-storage.ts';
import { followUp } from './handlers/follow-up.ts';
import { designPartnerWithdrawal, erasure, oneClick, unsubscribe } from './handlers/manage.ts';
import { health } from './handlers/health.ts';
import { MAX_EVENT_BYTES, providerEvents } from './handlers/provider-events.ts';
import { runScheduled } from './scheduled.ts';
import { schemaOpen } from './schema-gate.ts';

export { MIN_SCHEMA_VERSION } from './schema-gate.ts';

/** Injected collaborators: the clock, the log sink and, in tests, the verifier and the transport. */
export interface Deps {
  now: () => number;
  logger: Logger;
  verifier?: ChallengeVerifier;
  transport?: MailTransport;
  fetcher?: typeof fetch;
  /** False holds new mail in the outbox for the cron (tests of queued mail); dispatch runs after the 202 by default. */
  dispatchAfterResponse?: boolean;
}

/** What a handler gets: the checked configuration, the request and its context. */
export interface RequestContext {
  config: Config;
  env: Env;
  deps: Deps;
  ctx: ExecutionContext;
  request: Request;
  now: number;
  /** 16 random bytes that stamp this request's writes (plan 11.5, MW-D29). */
  req: Uint8Array;
  requestId: string;
  ip: string;
  params: readonly string[];
  verifier: ChallengeVerifier;
  transport: MailTransport;
}

type Handler = (rc: RequestContext, body: Uint8Array) => Promise<Response>;

interface Route {
  name: string;
  pattern: RegExp;
  method: 'GET' | 'POST';
  /** JSON body with the Origin check, the one-click form body without it, or the provider's signed JSON without it. */
  body: 'json' | 'one-click' | 'signed' | 'none';
  limiter: 'RL_SUBMIT' | 'RL_CONFIRM' | 'RL_FOLLOW_UP' | 'RL_MANAGE' | 'RL_ONE_CLICK' | 'RL_PROVIDER_EVENTS' | null;
  /** Refused after the waitlist's end and outside its countries: the first submission only, so nobody is kept from withdrawing. */
  newSignUp?: true;
  handler: Handler;
  /**
   * Answers before the handler once the waitlist's data should be deleted for good (src/end.ts storageEnds). It
   * works without the database; null means that the link's entry is still there, so the handler goes on.
   */
  afterStorage?: (rc: RequestContext, body: Uint8Array) => Promise<Response | null>;
}

/** The exact route table. */
export const ROUTES: readonly Route[] = [
  { name: 'waitlist.submit', pattern: /^\/api\/v1\/waitlist$/, method: 'POST', body: 'json', limiter: 'RL_SUBMIT', newSignUp: true, handler: submit },
  { name: 'waitlist.confirm', pattern: /^\/api\/v1\/waitlist\/confirmations$/, method: 'POST', body: 'json', limiter: 'RL_CONFIRM', handler: confirm, afterStorage: linkExpired },
  { name: 'waitlist.follow-up', pattern: /^\/api\/v1\/waitlist\/follow-up$/, method: 'POST', body: 'json', limiter: 'RL_FOLLOW_UP', handler: followUp, afterStorage: linkExpired },
  { name: 'waitlist.unsubscribe', pattern: /^\/api\/v1\/waitlist\/unsubscribe$/, method: 'POST', body: 'json', limiter: 'RL_MANAGE', handler: unsubscribe, afterStorage: withdrawalWithoutStorage('already-deleted') },
  { name: 'waitlist.one-click', pattern: /^\/api\/v1\/waitlist\/unsubscribe\/([A-Za-z0-9._-]{1,200})$/, method: 'POST', body: 'one-click', limiter: 'RL_ONE_CLICK', handler: oneClick, afterStorage: withdrawalWithoutStorage('already-deleted') },
  { name: 'waitlist.design-partner-withdrawal', pattern: /^\/api\/v1\/waitlist\/design-partner-withdrawal$/, method: 'POST', body: 'json', limiter: 'RL_MANAGE', handler: designPartnerWithdrawal, afterStorage: withdrawalWithoutStorage('already-deleted') },
  { name: 'waitlist.erasure', pattern: /^\/api\/v1\/waitlist\/erasure$/, method: 'POST', body: 'json', limiter: 'RL_MANAGE', handler: erasure, afterStorage: withdrawalWithoutStorage('erased') },
  { name: 'provider.events', pattern: /^\/api\/v1\/provider-events$/, method: 'POST', body: 'signed', limiter: 'RL_PROVIDER_EVENTS', handler: providerEvents, afterStorage: acknowledgeEvent },
  { name: 'health', pattern: /^\/api\/v1\/health$/, method: 'GET', body: 'none', limiter: null, handler: health },
];

const CF_RAY = /^[0-9a-f]{16}(?:-[A-Z]{3})?$/;

function requestIdOf(request: Request): string {
  const ray = request.headers.get('cf-ray');
  return ray !== null && CF_RAY.test(ray) ? ray : toHex(randomBytes(8));
}

/** The client address as Cloudflare reports it; only ever used through keyed HMACs. */
function clientIp(request: Request): string {
  const ip = request.headers.get('CF-Connecting-IP') ?? '';
  return /^[0-9A-Fa-f:.]{2,45}$/.test(ip) ? ip : 'unknown';
}

const ONE_CLICK_TYPES = new Set(['application/x-www-form-urlencoded', 'multipart/form-data']);

/** Per-isolate defaults: the verifier and transport the configuration selects. */
const stub = stubVerifier();

function verifierFor(config: Config, deps: Deps): ChallengeVerifier {
  if (deps.verifier !== undefined) return deps.verifier;
  if (config.challengeVerifier === 'stub') return stub;
  return turnstileVerifier(config.turnstileSecret!, config.siteHost, deps.fetcher ?? fetch, config.environment === 'production');
}

function transportFor(config: Config, env: Env, deps: Deps): MailTransport {
  if (deps.transport !== undefined) return deps.transport;
  return config.resend === null ? captureTransport(env.DB, config, deps.now) : resendTransport(config.resend, deps.fetcher ?? fetch, deps.now);
}

export function createWorker(deps: Deps) {
  async function handleApi(request: Request, env: Env, ctx: ExecutionContext, url: URL, requestId: string): Promise<{ response: Response; route: string; code?: string }> {
    const route = ROUTES.find((candidate) => candidate.pattern.test(url.pathname));
    if (route === undefined) return { response: problem(404, 'not-found', requestId), route: 'unknown', code: 'not-found' };
    if (request.method !== route.method) {
      return { response: problem(405, 'method-not-allowed', requestId, { Allow: route.method }), route: route.name, code: 'method-not-allowed' };
    }
    let config: Config;
    try {
      config = await loadConfig(env);
    } catch (error) {
      const code = error instanceof ConfigError ? `config:${error.code}` : 'config:error';
      return { response: problem(503, 'temporarily-unavailable', requestId, { 'Retry-After': '300' }), route: route.name, code };
    }
    const rc: RequestContext = {
      config, env, deps, ctx, request, now: deps.now(), req: randomBytes(16), requestId, ip: clientIp(request),
      params: route.pattern.exec(url.pathname)!.slice(1), verifier: verifierFor(config, deps), transport: transportFor(config, env, deps),
    };
    if (route.body === 'none') return { response: await route.handler(rc, new Uint8Array(0)), route: route.name };
    // Maintenance mode (a Worker secret, never a D1 row: a restore rewinds D1): every mutating route
    // refuses before it reads anything (plan SEC-21).
    if (config.maintenance) throw new HttpError(503, 'temporarily-unavailable', { 'Retry-After': '300' });
    const type = mediaType(request);
    if (route.body === 'json') {
      if (type !== 'application/json') throw new HttpError(415, 'unsupported-media-type');
      // ADR-042 decision 8: Origin equal to the site's, and Sec-Fetch-Site same-origin when present.
      if (request.headers.get('Origin') !== config.siteOrigin) throw new HttpError(403, 'origin-rejected');
      const site = request.headers.get('Sec-Fetch-Site');
      if (site !== null && site !== 'same-origin') throw new HttpError(403, 'origin-rejected');
    } else if (route.body === 'signed' ? type !== 'application/json' : !ONE_CLICK_TYPES.has(type)) {
      throw new HttpError(415, 'unsupported-media-type');
    }
    // Before the limiter and the body: a refusal reads no address, takes no hash of the client address and
    // answers the same whatever the request holds.
    if (route.newSignUp === true) {
      requireOpen(config, rc.now, request);
      requireListedCountry(config, request);
    }
    if (route.limiter !== null) {
      const limiter = env[route.limiter] as RateLimit | undefined;
      const allowed = limiter === undefined ? false : (await limiter.limit({ key: `${route.name}|${await limiterKey(config, rc.ip)}` })).success;
      if (!allowed) throw new HttpError(429, 'rate-limited', { 'Retry-After': '60' });
    }
    const body = await readCapped(request, route.body === 'signed' ? MAX_EVENT_BYTES : undefined);
    if (route.afterStorage !== undefined && reached(config, 'storageEnds', rc.now, request)) {
      const response = await route.afterStorage(rc, body);
      if (response !== null) return { response, route: route.name };
    }
    // The schema gate and the restore lock (MW-D25, migration 0002): a schema this code cannot run
    // against, or a restore reconciliation in progress, refuses as maintenance mode does.
    if (!(await schemaOpen(env.DB))) throw new HttpError(503, 'temporarily-unavailable', { 'Retry-After': '300' });
    return { response: await route.handler(rc, body), route: route.name };
  }

  return {
    async fetch(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
      const url = new URL(request.url);
      if (!url.pathname.startsWith('/api/')) {
        // Static assets are served by the platform; the Worker runs first on /api/* only.
        return env.ASSETS !== undefined ? env.ASSETS.fetch(request) : problem(404, 'not-found', requestIdOf(request));
      }
      const started = deps.now();
      const requestId = requestIdOf(request);
      let result: { response: Response; route: string; code?: string };
      try {
        result = await handleApi(request, env, ctx, url, requestId);
      } catch (error) {
        const route = ROUTES.find((candidate) => candidate.pattern.test(url.pathname))?.name ?? 'unknown';
        if (error instanceof HttpError) {
          result = { response: problem(error.status, error.code, requestId, error.headers), route, code: error.code };
        } else {
          // A store or platform failure: nothing partial is stored (every write is one batch).
          result = { response: problem(503, 'temporarily-unavailable', requestId, { 'Retry-After': '30' }), route, code: 'internal' };
        }
      }
      const status = result.response.status;
      logLine(deps.logger, {
        route: result.route,
        outcome: status < 400 ? 'ok' : status < 500 ? 'refused' : 'unavailable',
        code: result.code ?? (status >= 400 ? `http-${status}` : undefined),
        durationMs: deps.now() - started,
        requestId,
      });
      return result.response;
    },

    async scheduled(controller: ScheduledController, env: Env, ctx: ExecutionContext): Promise<void> {
      const started = deps.now();
      let config: Config;
      try {
        config = await loadConfig(env);
      } catch (error) {
        logLine(deps.logger, { route: 'cron', outcome: 'unavailable', code: error instanceof ConfigError ? `config:${error.code}` : 'config:error', durationMs: deps.now() - started });
        return;
      }
      let counts: Awaited<ReturnType<typeof runScheduled>>;
      try {
        counts = await runScheduled(controller.cron, config, env, deps, transportFor(config, env, deps), ctx, controller.scheduledTime);
      } catch {
        // A failed pass (a database outage) still leaves one log line; the next trigger retries.
        logLine(deps.logger, { route: 'cron', outcome: 'error', code: 'cron:error', durationMs: deps.now() - started });
        return;
      }
      const outcome = counts.kind === 'maintenance' || counts.kind === 'schema' || counts.kind === 'ended' ? 'skipped' : (counts.values.error ?? 0) > 0 || (counts.values.held_credentials ?? 0) > 0 ? 'error' : 'ok';
      logLine(deps.logger, { route: `cron:${counts.kind}`, outcome, durationMs: deps.now() - started, counts: counts.values });
    },
  };
}
