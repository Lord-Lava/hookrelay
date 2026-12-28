// The Worker under test: an in-memory D1 (node:sqlite) with the migrations applied, fresh random key
// rings with the local `dev-` prefix, fake rate-limit bindings on a controllable clock, the local
// challenge stub, the capture transport and a log sink. Keys are generated per harness and never
// printed; assertions name only booleans, counts and the test's own synthetic values.
import { listedCountryRules, parseCountryRules } from '../../src/config/waitlist-countries.ts';
import { createWorker, type Deps } from '../src/app.ts';
import type { Env } from '../src/config.ts';
import { aesKey, decrypt, fromBase64Url, randomBytes, toBase64Url } from '../src/crypto.ts';
import type { ChallengeVerifier } from '../src/challenge.ts';
import { CURRENT_FORM, CURRENT_NOTICE } from '../src/legal.generated.ts';
import type { MailTransport } from '../src/mail.ts';
import type { ExecutionContext, RateLimit } from '../src/platform.ts';
import { SqliteD1 } from './d1-sqlite.ts';

export const ORIGIN = 'http://127.0.0.1:8787';
/** 2026-12-16T10:00:00Z, a Wednesday. */
export const T0 = Date.UTC(2026, 11, 16, 10, 0, 0);

/** The first country of the list, so no test depends on which ones it holds. */
const LISTED_COUNTRY = parseCountryRules(listedCountryRules).countries[0]!;

export class Clock {
  now: number;

  constructor(start = T0) {
    this.now = start;
  }

  advance(ms: number): void {
    this.now += ms;
  }
}

/** A rate-limit binding with a fixed limit per 60 seconds per key. */
export function fakeLimiter(clock: Clock, limit: number): RateLimit & { calls: number } {
  const windows = new Map<string, { start: number; count: number }>();
  const limiter = {
    calls: 0,
    async limit({ key }: { key: string }) {
      limiter.calls += 1;
      const window = windows.get(key);
      if (window === undefined || clock.now - window.start >= 60_000) {
        windows.set(key, { start: clock.now, count: 1 });
        return { success: limit >= 1 };
      }
      window.count += 1;
      return { success: window.count <= limit };
    },
  };
  return limiter;
}

function key(): string {
  return toBase64Url(randomBytes(32));
}

export interface CapturedMail {
  outboxId: string;
  kind: string;
  to: string;
  subject: string;
  text: string;
  html: string;
  headers: Record<string, string>;
  confirmToken: string | null;
  manageToken: string | null;
  oneClickToken: string | null;
}

export interface HarnessOptions {
  env?: Record<string, unknown>;
  verifier?: ChallengeVerifier;
  transport?: MailTransport;
  fetcher?: typeof fetch;
  preview?: boolean;
  migrate?: boolean;
  /** Hold new mail in the outbox until h.cron() (tests of queued mail). */
  hold?: boolean;
  limits?: Partial<Record<'RL_SUBMIT' | 'RL_CONFIRM' | 'RL_FOLLOW_UP' | 'RL_MANAGE' | 'RL_ONE_CLICK' | 'RL_PROVIDER_EVENTS', number>>;
}

export class Harness {
  readonly clock: Clock;
  readonly db: SqliteD1;
  readonly logs: string[] = [];
  readonly env: Env;
  readonly worker: ReturnType<typeof createWorker>;
  readonly deps: Deps;
  readonly captureKey: string;
  readonly encKey: string;
  pending: Promise<unknown>[] = [];
  readonly hold: boolean;

  constructor(options: HarnessOptions = {}) {
    this.clock = new Clock();
    this.db = new SqliteD1();
    if (options.migrate !== false) this.db.migrate({ preview: options.preview !== false });
    this.captureKey = key();
    this.encKey = key();
    this.hold = options.hold === true;
    const limits = { RL_SUBMIT: 10, RL_CONFIRM: 30, RL_FOLLOW_UP: 10, RL_MANAGE: 10, RL_ONE_CLICK: 30, RL_PROVIDER_EVENTS: 60, ...options.limits };
    this.env = {
      DB: this.db,
      RL_SUBMIT: fakeLimiter(this.clock, limits.RL_SUBMIT),
      RL_CONFIRM: fakeLimiter(this.clock, limits.RL_CONFIRM),
      RL_FOLLOW_UP: fakeLimiter(this.clock, limits.RL_FOLLOW_UP),
      RL_MANAGE: fakeLimiter(this.clock, limits.RL_MANAGE),
      RL_ONE_CLICK: fakeLimiter(this.clock, limits.RL_ONE_CLICK),
      RL_PROVIDER_EVENTS: fakeLimiter(this.clock, limits.RL_PROVIDER_EVENTS),
      ENVIRONMENT: 'local',
      SITE_ORIGIN: ORIGIN,
      MAIL_TRANSPORT: 'capture',
      CHALLENGE_VERIFIER: 'stub',
      EMAIL_HASH_KEYS: JSON.stringify({ 'dev-1': key() }),
      EMAIL_HASH_KEY_ID: 'dev-1',
      EMAIL_ENC_KEYS: JSON.stringify({ 'dev-1': this.encKey }),
      EMAIL_ENC_KEY_ID: 'dev-1',
      MANAGE_LINK_KEYS: JSON.stringify({ 'dev-1': key() }),
      MANAGE_LINK_KEY_ID: 'dev-1',
      CAPTURE_KEYS: JSON.stringify({ 'dev-1': this.captureKey }),
      CAPTURE_KEY_ID: 'dev-1',
      RATE_BUCKET_KEY: key(),
      // The waitlist's end comes only where a test asks for it (worker/test/end.test.ts), whatever the dates are.
      END_TEST_HEADER: 'on',
      ...options.env,
    };
    this.deps = {
      now: () => this.clock.now,
      logger: (line) => this.logs.push(line),
      ...(options.verifier === undefined ? {} : { verifier: options.verifier }),
      ...(options.transport === undefined ? {} : { transport: options.transport }),
      ...(options.fetcher === undefined ? {} : { fetcher: options.fetcher }),
      dispatchAfterResponse: !this.hold,
    };
    this.worker = createWorker(this.deps);
  }

  ctx(): ExecutionContext {
    return { waitUntil: (promise) => { this.pending.push(promise); } };
  }

  /** Waits for every waitUntil promise (the post-response dispatch). */
  async settle(): Promise<void> {
    while (this.pending.length > 0) {
      const batch = this.pending;
      this.pending = [];
      await Promise.all(batch);
    }
  }

  /** Handles a request and waits for its post-response work (the mail dispatch) to finish. */
  async fetch(request: Request): Promise<Response> {
    const response = await this.worker.fetch(request, this.env, this.ctx());
    await this.settle();
    return response;
  }

  /** `country` is what Cloudflare reports in request.cf.country: a listed one by default, null for none at all. */
  request(path: string, init: { method?: string; body?: BodyInit | null; headers?: Record<string, string>; country?: string | null } = {}): Request {
    const request = new Request(`${ORIGIN}${path}`, {
      method: init.method ?? 'POST',
      body: init.body ?? null,
      headers: init.headers ?? {},
      ...(init.body instanceof ReadableStream ? { duplex: 'half' } : {}),
    } as RequestInit);
    if (init.country !== null) Object.defineProperty(request, 'cf', { value: { country: init.country ?? LISTED_COUNTRY } });
    return request;
  }

  /** A same-origin JSON POST, as the site's pages send it. */
  async post(path: string, body: unknown, headers: Record<string, string> = {}, country?: string | null): Promise<Response> {
    return this.fetch(this.request(path, {
      ...(country === undefined ? {} : { country }),
      body: typeof body === 'string' ? body : JSON.stringify(body),
      headers: { 'Content-Type': 'application/json', Origin: ORIGIN, 'Sec-Fetch-Site': 'same-origin', 'CF-Connecting-IP': '198.51.100.7', ...headers },
    }));
  }

  submission(email: string, extra: Record<string, unknown> = {}): Record<string, unknown> {
    return { email, challengeToken: `stub-pass-${toBase64Url(randomBytes(9))}`, noticeVersion: CURRENT_NOTICE, formVersion: CURRENT_FORM, ageAndCountryConfirmed: true, ...extra };
  }

  async submit(email: string, options: { key?: string; extra?: Record<string, unknown>; ip?: string; country?: string | null } = {}): Promise<Response> {
    return this.post('/api/v1/waitlist', this.submission(email, options.extra), {
      'Idempotency-Key': options.key ?? crypto.randomUUID(),
      ...(options.ip === undefined ? {} : { 'CF-Connecting-IP': options.ip }),
    }, options.country);
  }

  async cron(cron = '* * * * *'): Promise<void> {
    await this.worker.scheduled({ cron, scheduledTime: this.clock.now }, this.env, this.ctx());
    await this.settle();
  }

  /** The captured mail, decrypted with the harness's own capture key, in capture order. */
  async captured(): Promise<CapturedMail[]> {
    const raw = fromBase64Url(this.captureKey)!;
    const keyObject = await aesKey(raw);
    const rows = this.db.sqlite.prepare('SELECT * FROM captured_mail ORDER BY captured_at, rowid').all() as Record<string, unknown>[];
    const out: CapturedMail[] = [];
    for (const row of rows) {
      const body = JSON.parse(new TextDecoder().decode(await decrypt(keyObject, row.body_ciphertext as Uint8Array, `captured_mail.body|${String(row.id)}`))) as {
        to: string; subject: string; text: string; html: string; headers: Record<string, string>;
      };
      const confirm = /\/confirm\/#token=([A-Za-z0-9_-]{43})/.exec(body.text);
      const manage = /\/manage\/#token=(m1\.[A-Za-z0-9._-]+)/.exec(body.text);
      const oneClick = /\/api\/v1\/waitlist\/unsubscribe\/(u1\.[A-Za-z0-9._-]+)>/.exec(body.headers['List-Unsubscribe'] ?? '');
      out.push({
        outboxId: String(row.outbox_id), kind: String(row.kind), ...body,
        confirmToken: confirm?.[1] ?? null, manageToken: manage?.[1] ?? null, oneClickToken: oneClick?.[1] ?? null,
      });
    }
    return out;
  }

  /** The raw confirmation tokens held by the outbox rows that can still be sent, oldest first. */
  async outboxTokens(): Promise<string[]> {
    const keyObject = await aesKey(fromBase64Url(this.encKey)!);
    const rows = this.db.sqlite.prepare("SELECT id, params_ciphertext FROM email_outbox WHERE params_ciphertext IS NOT NULL ORDER BY created_at, rowid").all() as Record<string, unknown>[];
    const out: string[] = [];
    for (const row of rows) {
      const params = JSON.parse(new TextDecoder().decode(await decrypt(keyObject, row.params_ciphertext as Uint8Array, `email_outbox.params|${String(row.id)}`))) as { token: string };
      out.push(params.token);
    }
    return out;
  }

  /** A manage or one-click link for the first entry at an epoch (the entry's own by default). */
  async link(purpose: 'manage' | 'unsubscribe', epoch?: number): Promise<string> {
    const { loadConfig } = await import('../src/config.ts');
    const { mintLink } = await import('../src/tokens.ts');
    const entry = this.entry()!;
    return mintLink(await loadConfig(this.env), purpose, String(entry.id), epoch ?? Number(entry.manage_epoch));
  }

  /** The newest confirmation token: from a row still queued in the outbox, otherwise from the captured mail. */
  async latestConfirmToken(): Promise<string> {
    const queued = await this.outboxTokens();
    if (queued.length > 0) return queued.at(-1)!;
    return (await this.captured()).filter((mail) => mail.kind === 'confirm').at(-1)!.confirmToken!;
  }

  /** Confirms the first entry with the newest confirmation token; returns the response body. */
  async confirmLatest(): Promise<Record<string, unknown>> {
    const token = await this.latestConfirmToken();
    const response = await this.post('/api/v1/waitlist/confirmations', { token });
    return { httpStatus: response.status, ...(await response.json()) as Record<string, unknown> };
  }

  entry(): Record<string, unknown> | undefined {
    return this.db.rows('waitlist_entry')[0];
  }
}

/**
 * The link with another first character in its MAC: still well formed, never the same link. (Ending it in "AA"
 * instead leaves about one link in 1,024 as it was, because its MAC happens to end that way.)
 */
export function forgedLink(token: string): string {
  const mac = token.lastIndexOf('.') + 1;
  return `${token.slice(0, mac)}${token[mac] === 'A' ? 'B' : 'A'}${token.slice(mac + 1)}`;
}

export async function bodyOf(response: Response): Promise<Record<string, unknown>> {
  return (await response.json()) as Record<string, unknown>;
}
