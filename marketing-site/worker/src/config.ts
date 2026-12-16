// The Worker's configuration: runtime `vars` (environment, origin, retention periods, budgets) and
// Worker secrets (key rings, the rate-bucket key, the Turnstile secret, the maintenance switch). The
// configuration check refuses to serve on anything it cannot prove safe: an unknown environment, a
// capture transport or a challenge stub on the production origin (MW.4 criterion 5), key versions
// whose prefix is not the environment's (MW-D24), a ledger period shorter than the D1 Time Travel
// window plus one day (ADR-042 decision 10), or a retention period over its ceiling (MW-Q15).
// Values are never logged; an invalid configuration is reported by a code only.
import { siteOrigin as PRODUCTION_ORIGIN } from '../../src/config/site.ts';
import { isTurnstileTestCredential } from './challenge.ts';
import { aesKey, fromBase64Url, hmacKey } from './crypto.ts';
import type { D1Database, Fetcher, RateLimit } from './platform.ts';
import { CURRENT_NOTICE, CURRENT_TEMPLATES, NOTICES, TEMPLATES } from './legal.generated.ts';

export const DAY = 86_400_000;
export const HOUR = 3_600_000;
export const MINUTE = 60_000;

/** The bindings, vars and secrets the Worker reads (wrangler configuration and `wrangler secret put`). */
export interface Env {
  DB: D1Database;
  ASSETS?: Fetcher;
  RL_SUBMIT: RateLimit;
  RL_CONFIRM: RateLimit;
  RL_FOLLOW_UP: RateLimit;
  RL_MANAGE: RateLimit;
  RL_ONE_CLICK: RateLimit;
  [name: string]: unknown;
}

export type Environment = 'local' | 'preview' | 'production';

const PREFIX: Record<Environment, string> = { local: 'dev', preview: 'prev', production: 'prod' };

export interface KeyRing<K> {
  /** The version new values are written with (the number of the `<prefix>-<n>` id). */
  current: number;
  keys: ReadonlyMap<number, K>;
}

/** Retention periods (MW-Q15, decided 2026-12-16): every one is configurable. */
export interface Retention {
  pendingMs: number;
  confirmedMonths: number;
  unsubscribedMs: number;
  outboxMetadataMs: number;
  idempotencyMs: number;
  subjectCounterMs: number;
  sendCounterMs: number;
  ledgerWithdrawalMs: number;
  suppressedMonths: number;
  funnelMonths: number;
  timeTravelMs: number;
  capturedMailMs: number;
}

/** Abuse budgets (plan 11.5). */
export interface Budgets {
  confirmationsPerAddressDay: number;
  confirmationCooldownMs: number;
  ipSubmitHour: number;
  prefixMailDay: number;
  globalSubmitHour: number;
  ipManageHour: number;
  send24h: number;
  send31d: number;
  confirmReservedShare: number;
}

export interface Config {
  environment: Environment;
  siteOrigin: string;
  siteHost: string;
  maintenance: boolean;
  mailTransport: 'capture';
  challengeVerifier: 'turnstile' | 'stub';
  turnstileSecret: string | null;
  emailHashKeys: KeyRing<CryptoKey>;
  emailEncKeys: KeyRing<CryptoKey>;
  manageLinkKeys: KeyRing<CryptoKey>;
  captureKeys: KeyRing<CryptoKey> | null;
  rateBucketKey: CryptoKey;
  retention: Retention;
  budgets: Budgets;
}

export class ConfigError extends Error {
  readonly code: string;

  constructor(code: string) {
    super(code);
    this.code = code;
  }
}

function text(env: Env, name: string): string | null {
  const value = env[name];
  if (typeof value === 'string' && value !== '') return value;
  if (typeof value === 'number') return String(value);
  return null;
}

function positive(env: Env, name: string, fallback: number): number {
  const raw = text(env, name);
  if (raw === null) return fallback;
  if (!/^\d+$/.test(raw)) throw new ConfigError(`invalid_${name.toLowerCase()}`);
  const value = Number(raw);
  if (!Number.isSafeInteger(value) || value <= 0) throw new ConfigError(`invalid_${name.toLowerCase()}`);
  return value;
}

/** Parses a key ring secret: a JSON object of `<prefix>-<n>` ids to base64url 32-byte keys. */
function parseRing(raw: string | null, currentId: string | null, prefix: string, name: string): KeyRing<Uint8Array> {
  if (raw === null) throw new ConfigError(`missing_${name}`);
  if (currentId === null) throw new ConfigError(`missing_${name}_current`);
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    throw new ConfigError(`invalid_${name}`);
  }
  if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) throw new ConfigError(`invalid_${name}`);
  const pattern = new RegExp(`^${prefix}-([1-9][0-9]{0,5})$`);
  const keys = new Map<number, Uint8Array>();
  for (const [id, value] of Object.entries(parsed)) {
    const match = pattern.exec(id);
    // A version of another environment (MW-D24: prev- on the preview, prod- on production).
    if (match === null) throw new ConfigError(`${name}_version_prefix`);
    const key = typeof value === 'string' ? fromBase64Url(value) : null;
    if (key === null || key.length !== 32) throw new ConfigError(`invalid_${name}`);
    keys.set(Number(match[1]), key);
  }
  const current = pattern.exec(currentId);
  if (current === null) throw new ConfigError(`${name}_version_prefix`);
  if (!keys.has(Number(current[1]))) throw new ConfigError(`missing_${name}_current`);
  return { current: Number(current[1]), keys };
}

async function importRing(ring: KeyRing<Uint8Array>, importer: (raw: Uint8Array) => Promise<CryptoKey>): Promise<KeyRing<CryptoKey>> {
  const keys = new Map<number, CryptoKey>();
  for (const [version, raw] of ring.keys) keys.set(version, await importer(raw));
  return { current: ring.current, keys };
}

function origin(raw: string | null, environment: Environment): URL {
  if (raw === null) throw new ConfigError('missing_site_origin');
  let url: URL;
  try {
    url = new URL(raw);
  } catch {
    throw new ConfigError('invalid_site_origin');
  }
  if (url.origin !== raw) throw new ConfigError('invalid_site_origin');
  const loopback = url.hostname === '127.0.0.1' || url.hostname === 'localhost';
  if (url.protocol !== 'https:' && !(environment === 'local' && loopback && url.protocol === 'http:')) throw new ConfigError('invalid_site_origin');
  return url;
}

/** True while the current notice or a current mail template is a placeholder (legal/notices.json). */
export function placeholderLegalInUse(): boolean {
  return NOTICES[CURRENT_NOTICE]?.placeholder !== false
    || Object.values(CURRENT_TEMPLATES).some((version) => TEMPLATES[version]?.placeholder !== false);
}

/** Names of mail-provider credentials and settings, refused outside production. */
const MAIL_PROVIDER_NAME = /^(?:(?:RESEND|SES|AWS|SENDGRID|POSTMARK|MAILGUN|MAIL_PROVIDER)_|PROVIDER_EVENTS_KEY$)/;
/**
 * The Worker's own bindings (Env above). They are skipped by the mail-binding check below: workerd's
 * Fetcher (ASSETS) is an RPC stub on which any property, `send` included, reads as a function.
 */
const OWN_BINDINGS: ReadonlySet<string> = new Set(['DB', 'ASSETS', 'RL_SUBMIT', 'RL_CONFIRM', 'RL_FOLLOW_UP', 'RL_MANAGE', 'RL_ONE_CLICK']);

const KEY_RINGS = ['EMAIL_HASH_KEYS', 'EMAIL_ENC_KEYS', 'MANAGE_LINK_KEYS', 'CAPTURE_KEYS'] as const;
const KEY_IDS = ['EMAIL_HASH_KEY_ID', 'EMAIL_ENC_KEY_ID', 'MANAGE_LINK_KEY_ID', 'CAPTURE_KEY_ID'] as const;

/**
 * What production refuses beyond the key-prefix check of parseRing (MW.5 requirement 3): Cloudflare's
 * Turnstile test secret or sitekey, the preview-only capture ring CAPTURE_KEYS (plan 11.10: its absence on
 * production is asserted), and any key-version id or ring version that is not `prod-`. The
 * Worker runs it before anything else on production, and the wrangler template check runs it on a
 * production configuration's vars; the codes name the setting, never its value.
 */
export function productionCredentialProblems(env: Readonly<Record<string, unknown>>): string[] {
  const problems: string[] = [];
  const secret = env.TURNSTILE_SECRET;
  if (typeof secret === 'string' && isTurnstileTestCredential(secret)) problems.push('turnstile_test_secret_on_production');
  const sitekey = env.TURNSTILE_SITEKEY;
  if (typeof sitekey === 'string' && isTurnstileTestCredential(sitekey)) problems.push('turnstile_test_sitekey_on_production');
  if (env.CAPTURE_KEYS !== undefined) problems.push('capture_keys_on_production');
  if (env.CAPTURE_KEY_ID !== undefined) problems.push('capture_key_id_on_production');
  for (const name of KEY_IDS) {
    const id = env[name];
    if (typeof id === 'string' && !/^prod-[1-9][0-9]{0,5}$/.test(id)) problems.push(`${name.toLowerCase()}_not_production`);
  }
  for (const name of KEY_RINGS) {
    const raw = env[name];
    if (typeof raw !== 'string') continue;
    let parsed: unknown;
    try {
      parsed = JSON.parse(raw);
    } catch {
      continue; // parseRing refuses it with its own code
    }
    if (typeof parsed === 'object' && parsed !== null && Object.keys(parsed).some((id) => !id.startsWith('prod-'))) {
      problems.push(`${name.toLowerCase()}_holds_non_production_version`);
    }
  }
  return problems;
}

/** Checks the vars alone (no key material): the part a test or a deploy check can run on a wrangler file. */
export function checkVars(env: Env): { environment: Environment; siteOrigin: URL; retention: Retention; budgets: Budgets; transport: 'capture'; verifier: 'turnstile' | 'stub' } {
  const name = text(env, 'ENVIRONMENT');
  if (name !== 'local' && name !== 'preview' && name !== 'production') throw new ConfigError('invalid_environment');
  const environment: Environment = name;
  const site = origin(text(env, 'SITE_ORIGIN'), environment);
  const productionOrigin = site.origin === PRODUCTION_ORIGIN;
  if (environment === 'production' && !productionOrigin) throw new ConfigError('production_origin_mismatch');
  if (environment !== 'production' && productionOrigin) throw new ConfigError('production_origin_outside_production');
  const verifier = text(env, 'CHALLENGE_VERIFIER');
  if (verifier !== 'turnstile' && verifier !== 'stub') throw new ConfigError('unknown_challenge_verifier');
  // The challenge stub runs only locally (ADR-042 exception A: tests and wrangler dev); the preview
  // runs Turnstile with Cloudflare's test keys (SEC-2) and production with the real ones.
  if (verifier === 'stub' && environment !== 'local') throw new ConfigError('challenge_stub_outside_local');
  // No mail provider outside production (MW-D23; MW.5 requirement 5): the preview and local Workers
  // have the capture transport only, so a provider binding (any other binding with a send method, such
  // as a send_email binding) or a provider credential in their configuration is refused, never ignored.
  if (environment !== 'production') {
    for (const [key, value] of Object.entries(env)) {
      if (!OWN_BINDINGS.has(key) && typeof value === 'object' && value !== null && typeof (value as { send?: unknown }).send === 'function') {
        throw new ConfigError('mail_binding_outside_production');
      }
      if (MAIL_PROVIDER_NAME.test(key)) throw new ConfigError('mail_provider_outside_production');
    }
  }
  const transport = text(env, 'MAIL_TRANSPORT');
  // MW.4 has only the capture transport (ADR-042 decision 9); it never runs on the production origin
  // (MW.4 criterion 5). MW.6 adds the chosen provider's transport for production.
  if (transport !== 'capture') throw new ConfigError('unknown_mail_transport');
  if (environment === 'production' || productionOrigin) throw new ConfigError('capture_transport_on_production');

  const days = (key: string, fallback: number) => positive(env, key, fallback) * DAY;
  const timeTravelMs = days('TIME_TRAVEL_WINDOW_DAYS', 7);
  const retention: Retention = {
    pendingMs: days('RETENTION_PENDING_DAYS', 7),
    confirmedMonths: positive(env, 'RETENTION_CONFIRMED_MONTHS', 12),
    unsubscribedMs: days('RETENTION_UNSUBSCRIBED_DAYS', 30),
    outboxMetadataMs: days('RETENTION_OUTBOX_METADATA_DAYS', 30),
    idempotencyMs: positive(env, 'RETENTION_IDEMPOTENCY_HOURS', 24) * HOUR,
    subjectCounterMs: positive(env, 'RETENTION_SUBJECT_COUNTER_HOURS', 24) * HOUR,
    sendCounterMs: days('RETENTION_SEND_COUNTER_DAYS', 32),
    ledgerWithdrawalMs: days('RETENTION_LEDGER_WITHDRAWAL_DAYS', 8),
    suppressedMonths: positive(env, 'RETENTION_SUPPRESSED_MONTHS', 12),
    funnelMonths: positive(env, 'RETENTION_FUNNEL_MONTHS', 24),
    timeTravelMs,
    capturedMailMs: days('RETENTION_CAPTURED_MAIL_DAYS', 1),
  };
  // Idempotency records and counters keyed to a subject: 24 hours, at most 48 (MW-Q15). A counter
  // expires its retention after the end of its window, and the longest subject window is a day.
  if (retention.idempotencyMs > 48 * HOUR) throw new ConfigError('idempotency_retention_over_48_hours');
  if (retention.subjectCounterMs > 24 * HOUR) throw new ConfigError('subject_counter_retention_over_24_hours');
  // The send budget sums day buckets over a rolling 31 days, so they must outlive it by a day.
  if (retention.sendCounterMs < 32 * DAY) throw new ConfigError('send_counter_retention_under_32_days');
  // ADR-042 decision 10: the ledger outlives a restore point by the Time Travel window plus one day.
  if (retention.ledgerWithdrawalMs < timeTravelMs + DAY) throw new ConfigError('ledger_period_shorter_than_time_travel_window');

  const share = Number(text(env, 'SEND_CONFIRM_RESERVED_PERCENT') ?? '25');
  if (!Number.isInteger(share) || share < 0 || share > 90) throw new ConfigError('invalid_send_confirm_reserved_percent');
  const budgets: Budgets = {
    confirmationsPerAddressDay: positive(env, 'BUDGET_CONFIRMATIONS_PER_ADDRESS_DAY', 3),
    confirmationCooldownMs: positive(env, 'BUDGET_CONFIRMATION_COOLDOWN_SECONDS', 120) * 1000,
    ipSubmitHour: positive(env, 'BUDGET_IP_SUBMIT_HOUR', 20),
    prefixMailDay: positive(env, 'BUDGET_PREFIX_MAIL_DAY', 30),
    globalSubmitHour: positive(env, 'BUDGET_GLOBAL_SUBMIT_HOUR', 600),
    ipManageHour: positive(env, 'BUDGET_IP_MANAGE_HOUR', 60),
    // 80 % of the provider's daily limit over a rolling 24 hours; the monthly allowance over 31 days.
    send24h: Math.floor(positive(env, 'PROVIDER_DAILY_LIMIT', 100) * 0.8),
    send31d: positive(env, 'BUDGET_SEND_31_DAYS', 3000),
    confirmReservedShare: share / 100,
  };
  return { environment, siteOrigin: site, retention, budgets, transport, verifier };
}

async function build(env: Env): Promise<Config> {
  if (text(env, 'ENVIRONMENT') === 'production') {
    const problems = productionCredentialProblems(env);
    if (problems.length > 0) throw new ConfigError(problems[0]!);
  }
  const vars = checkVars(env);
  // No real sign-up before the reviewed texts (MW-Q27): production refuses placeholder notices and
  // templates. Unreachable while checkVars refuses production; it stays when MW.6 adds a transport.
  if (vars.environment === 'production' && placeholderLegalInUse()) throw new ConfigError('placeholder_legal_on_production');
  const prefix = PREFIX[vars.environment];
  const hashRing = parseRing(text(env, 'EMAIL_HASH_KEYS'), text(env, 'EMAIL_HASH_KEY_ID'), prefix, 'email_hash_keys');
  const encRing = parseRing(text(env, 'EMAIL_ENC_KEYS'), text(env, 'EMAIL_ENC_KEY_ID'), prefix, 'email_enc_keys');
  const linkRing = parseRing(text(env, 'MANAGE_LINK_KEYS'), text(env, 'MANAGE_LINK_KEY_ID'), prefix, 'manage_link_keys');
  // Every environment of MW.4 runs the capture transport, so every one needs the capture ring. MW.6,
  // which adds the provider transport, makes it optional; production already refuses it
  // (productionCredentialProblems, plan 11.10).
  const captureRing = parseRing(text(env, 'CAPTURE_KEYS'), text(env, 'CAPTURE_KEY_ID'), prefix, 'capture_keys');
  const bucket = fromBase64Url(text(env, 'RATE_BUCKET_KEY') ?? '');
  if (bucket === null || bucket.length !== 32) throw new ConfigError('invalid_rate_bucket_key');
  const turnstileSecret = text(env, 'TURNSTILE_SECRET');
  if (vars.verifier === 'turnstile' && turnstileSecret === null) throw new ConfigError('missing_turnstile_secret');
  const maintenance = text(env, 'MAINTENANCE_MODE');
  if (maintenance !== null && maintenance !== 'on' && maintenance !== 'off') throw new ConfigError('invalid_maintenance_mode');
  return {
    environment: vars.environment,
    siteOrigin: vars.siteOrigin.origin,
    siteHost: vars.siteOrigin.hostname,
    maintenance: maintenance === 'on',
    mailTransport: vars.transport,
    challengeVerifier: vars.verifier,
    turnstileSecret,
    emailHashKeys: await importRing(hashRing, hmacKey),
    emailEncKeys: await importRing(encRing, aesKey),
    manageLinkKeys: await importRing(linkRing, hmacKey),
    captureKeys: await importRing(captureRing, aesKey),
    rateBucketKey: await hmacKey(bucket),
    retention: vars.retention,
    budgets: vars.budgets,
  };
}

const cache = new WeakMap<object, Promise<Config>>();

/** The checked configuration of `env`, built once per env object; rejects with a ConfigError. */
export function loadConfig(env: Env): Promise<Config> {
  let config = cache.get(env);
  if (config === undefined) {
    config = build(env);
    cache.set(env, config);
  }
  return config;
}

/** The test domains the local Worker accepts (MW-D23); production accepts every domain. */
export const TEST_DOMAINS = ['.example', '.test', '.invalid'] as const;

/** The only address domain the public preview accepts (decision row 370): example.com itself, no subdomain. */
export const PREVIEW_DOMAIN = 'example.com';
