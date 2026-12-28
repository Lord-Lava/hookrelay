// The Worker's configuration: runtime `vars` (environment, origin, retention periods, budgets) and
// Worker secrets (key rings, the rate-bucket key, the Turnstile secret, the maintenance switch). The
// configuration check refuses to serve on anything it cannot prove safe: an unknown environment, a
// capture transport or a challenge stub on the production origin (MW.4 criterion 5), key versions
// whose prefix is not the environment's (MW-D24), a ledger period shorter than the D1 Time Travel
// window plus one day (ADR-042 decision 10), or a retention period over its ceiling (MW-Q15). Real mail
// (MW.6) runs on production only, and production stays closed until its domain, its final texts, the
// provider's credentials and the sender's name, postal address and reply address are all there.
// Values are never logged; an invalid configuration is reported by a code only.
import { siteOrigin as PRODUCTION_ORIGIN } from '../../src/config/site.ts';
import { listedCountryRules, parseCountryRules, type CountryRules } from '../../src/config/waitlist-countries.ts';
import { listedWaitlistEnd, parseWaitlistEnd, type WaitlistEnd } from '../../src/config/waitlist-end.ts';
import { isTurnstileTestCredential } from './challenge.ts';
import { aesKey, fromBase64Url, hmacKey } from './crypto.ts';
import type { D1Database, Fetcher, RateLimit } from './platform.ts';
import { CURRENT_FORM, CURRENT_NOTICE, CURRENT_TEMPLATES, FORMS, NOTICES, TEMPLATES } from './legal.generated.ts';
import { isResendTestKey, isWebhookTestSecret, RESEND_API, RESEND_KEY, webhookSecretBytes } from './resend-credentials.ts';
import { normaliseEmail } from './validate.ts';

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
  RL_PROVIDER_EVENTS: RateLimit;
  [name: string]: unknown;
}

export type Environment = 'local' | 'preview' | 'production';

const PREFIX: Record<Environment, string> = { local: 'dev', preview: 'prev', production: 'prod' };

export interface KeyRing<K> {
  /** The version new values are written with (the number of the `<prefix>-<n>` id). */
  current: number;
  keys: ReadonlyMap<number, K>;
}

/** Retention periods (MW-Q15, decided 2026-12-16; the unsubscribed one changed on 2026-12-27): every one is configurable. */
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

/** Who sends the mail, as every template states it (production: secrets without a default). */
export interface SenderIdentity {
  name: string;
  postalAddress: string;
  replyTo: string | null;
}

export interface Config {
  environment: Environment;
  siteOrigin: string;
  siteHost: string;
  maintenance: boolean;
  mailTransport: MailTransportName;
  /** The mail provider's API, with the resend transport only. */
  resend: { apiKey: string; baseUrl: string } | null;
  /** The key of the provider's event signatures, with the resend transport only. */
  providerEventsKey: CryptoKey | null;
  senderIdentity: SenderIdentity;
  challengeVerifier: 'turnstile' | 'stub';
  turnstileSecret: string | null;
  emailHashKeys: KeyRing<CryptoKey>;
  emailEncKeys: KeyRing<CryptoKey>;
  manageLinkKeys: KeyRing<CryptoKey>;
  captureKeys: KeyRing<CryptoKey> | null;
  rateBucketKey: CryptoKey;
  retention: Retention;
  budgets: Budgets;
  /** Whose sign-ups are taken (src/config/waitlist-countries.json). */
  countries: CountryRules;
  /** Whether a tester may name a country (src/country.ts); never on production. */
  testCountryHeader: boolean;
  /** When the waitlist ends (src/config/waitlist-end.json); never null on production. */
  end: WaitlistEnd | null;
  /** Whether the end comes only for a request that names a time (src/end.ts); never on production. */
  testEndHeader: boolean;
}

export type MailTransportName = 'capture' | 'resend';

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

/** True while the current notice, the form's statement or a current mail template is a placeholder (legal/notices.json). */
export function placeholderLegalInUse(): boolean {
  return NOTICES[CURRENT_NOTICE]?.placeholder !== false || FORMS[CURRENT_FORM]?.placeholder !== false
    || Object.values(CURRENT_TEMPLATES).some((version) => TEMPLATES[version]?.placeholder !== false);
}

/** Names of mail-provider credentials and settings and of the real sender's identity, refused outside production. */
const MAIL_PROVIDER_NAME = /^(?:(?:RESEND|SES|AWS|SENDGRID|POSTMARK|MAILGUN|MAIL_PROVIDER)_|PROVIDER_EVENTS_KEY$|MAIL_(?:SENDER_NAME|POSTAL_ADDRESS|REPLY_TO)$)/;
/** What a local Worker may set with the resend transport: a fake provider on loopback, with test values. */
const LOCAL_PROVIDER_NAMES: ReadonlySet<string> = new Set(['RESEND_API_KEY', 'RESEND_BASE_URL', 'PROVIDER_EVENTS_KEY']);
const LOOPBACK_URL = /^http:\/\/127\.0\.0\.1:[1-9][0-9]{0,4}$/;
/** The identity in the mail of the preview and local Workers, which never reaches a real person. */
const TEST_IDENTITY: SenderIdentity = { name: 'a test Worker', postalAddress: 'no postal address (test mail)', replyTo: null };

/**
 * The most a configuration may set for real mail (ADR-042, amendment of 2026-12-27). The free plan
 * takes 100 mails a UTC day and 3,000 a month for the whole account. The product's own mail may share
 * it: its backends may use 60 a day and 1,500 in 31 days, and its identity and alert mail needs room too.
 * In the day after an outage of the provider twice the daily budget can leave (src/outbox.ts), and that
 * still fits beside the backends.
 */
export const SEND_CEILING = { hours24: 20, days31: 1000 } as const;
/**
 * How long a queued mail may wait for its first call to the provider. A confirmation link lives 48 hours
 * from the submission, so its reader keeps at least 12; an update waits for as many days of the budget as
 * one mailing may need (src/ops.ts updateCapacity).
 */
export const MAIL_LIFE = { confirm: 36 * HOUR, beta_update: 14 * DAY } as const;
/** One network (an IPv4 /24 or an IPv6 /48) may use at most this share of the daily budget on production. */
const PREFIX_SHARE = 0.25;
/**
 * The Worker's own bindings (Env above). They are skipped by the mail-binding check below: workerd's
 * Fetcher (ASSETS) is an RPC stub on which any property, `send` included, reads as a function.
 */
const OWN_BINDINGS: ReadonlySet<string> = new Set(['DB', 'ASSETS', 'RL_SUBMIT', 'RL_CONFIRM', 'RL_FOLLOW_UP', 'RL_MANAGE', 'RL_ONE_CLICK', 'RL_PROVIDER_EVENTS']);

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

/**
 * Text of one line without markup, long enough to be a real value. Control characters and those that turn
 * the reading direction are refused; the joiners that some scripts need inside a name are not.
 */
function isIdentityText(value: string, min: number, max: number): boolean {
  return value.length >= min && value.length <= max && value.trim() === value && !/[\p{Cc}\p{Zl}\p{Zp}\u202a-\u202e\u2066-\u2069<>{}]/u.test(value);
}
/** Words of a value that somebody still has to replace. */
const UNFINISHED = /\b(?:placeholder|example|todo|tbd|test|changeme|lorem|xxx+)\b/i;
/** A reserved name (RFC 2606, RFC 6761), where no mailbox can exist. */
const RESERVED_DOMAIN = /[@.](?:example(?:\.(?:com|net|org))?|test|invalid|localhost)$/i;

/**
 * What real mail still lacks on production (MW.6): the provider's API key, the key of its event
 * signatures, and the sender's name, postal address and reply address. All are Worker secrets, so
 * nothing personal is committed, and none has a default. The codes name the setting, never its value.
 */
export function productionMailProblems(env: Readonly<Record<string, unknown>>): string[] {
  const problems: string[] = [];
  const check = (name: string, isTest: (value: string) => boolean, isValid: (value: string) => boolean) => {
    const value = env[name];
    const label = name.toLowerCase();
    if (typeof value !== 'string' || value === '') problems.push(`missing_${label}`);
    else if (isTest(value)) problems.push(`${label}_is_a_test_value`);
    else if (!isValid(value)) problems.push(`invalid_${label}`);
  };
  check('RESEND_API_KEY', isResendTestKey, (value) => RESEND_KEY.test(value));
  check('PROVIDER_EVENTS_KEY', isWebhookTestSecret, (value) => webhookSecretBytes(value) !== null);
  check('MAIL_SENDER_NAME', (value) => UNFINISHED.test(value), (value) => isIdentityText(value, 2, 100));
  check('MAIL_POSTAL_ADDRESS', (value) => UNFINISHED.test(value), (value) => isIdentityText(value, 15, 300));
  check('MAIL_REPLY_TO', (value) => RESERVED_DOMAIN.test(value), (value) => {
    const normalised = normaliseEmail(value);
    return normalised.ok && normalised.address === value;
  });
  return problems;
}

/**
 * Who builds the configuration. The maintainer's tools send no mail and check no challenge, so they need
 * neither the mail's nor Turnstile's secrets, and none has to be in their key file.
 */
export type Scope = 'worker' | 'tools';

/** The mail settings of a checked environment: production's from its secrets, or the test values of the others. */
async function mailSettings(env: Env, environment: Environment, transport: MailTransportName, scope: Scope): Promise<Pick<Config, 'resend' | 'providerEventsKey' | 'senderIdentity'>> {
  if (transport === 'capture' || scope === 'tools') return { resend: null, providerEventsKey: null, senderIdentity: TEST_IDENTITY };
  const apiKey = text(env, 'RESEND_API_KEY');
  const secret = webhookSecretBytes(text(env, 'PROVIDER_EVENTS_KEY') ?? '');
  if (apiKey === null || secret === null) throw new ConfigError('missing_mail_provider_credentials');
  const providerEventsKey = await hmacKey(secret);
  if (environment === 'local') return { resend: { apiKey, baseUrl: text(env, 'RESEND_BASE_URL')! }, providerEventsKey, senderIdentity: TEST_IDENTITY };
  const senderIdentity = { name: text(env, 'MAIL_SENDER_NAME')!, postalAddress: text(env, 'MAIL_POSTAL_ADDRESS')!, replyTo: text(env, 'MAIL_REPLY_TO') };
  return { resend: { apiKey, baseUrl: RESEND_API }, providerEventsKey, senderIdentity };
}

/** What only the repository can change: the production origin, whether the final texts, accepted by the maintainer, are in, and the country list. Tests pass their own. */
export interface ReleaseFacts {
  productionOrigin: string;
  placeholderLegal: boolean;
  /** The committed list when absent. */
  countryRules?: unknown;
  /** The committed end dates when absent. */
  waitlistEnd?: unknown;
}
const releaseFacts = (): ReleaseFacts => ({ productionOrigin: PRODUCTION_ORIGIN, placeholderLegal: placeholderLegalInUse() });

/** Checks the vars alone (no key material): the part a test or a deploy check can run on a wrangler file. */
export function checkVars(env: Env, facts: ReleaseFacts = releaseFacts()): { environment: Environment; siteOrigin: URL; retention: Retention; budgets: Budgets; transport: MailTransportName; verifier: 'turnstile' | 'stub'; countries: CountryRules; testCountryHeader: boolean; end: WaitlistEnd | null; testEndHeader: boolean } {
  const name = text(env, 'ENVIRONMENT');
  if (name !== 'local' && name !== 'preview' && name !== 'production') throw new ConfigError('invalid_environment');
  const environment: Environment = name;
  const site = origin(text(env, 'SITE_ORIGIN'), environment);
  const productionOrigin = site.origin === facts.productionOrigin;
  if (environment === 'production' && !productionOrigin) throw new ConfigError('production_origin_mismatch');
  if (environment !== 'production' && productionOrigin) throw new ConfigError('production_origin_outside_production');
  const verifier = text(env, 'CHALLENGE_VERIFIER');
  if (verifier !== 'turnstile' && verifier !== 'stub') throw new ConfigError('unknown_challenge_verifier');
  // The challenge stub runs only locally (ADR-042 exception A: tests and wrangler dev); the preview
  // runs Turnstile with Cloudflare's test keys (SEC-2) and production with the real ones.
  if (verifier === 'stub' && environment !== 'local') throw new ConfigError('challenge_stub_outside_local');
  const transport = text(env, 'MAIL_TRANSPORT');
  if (transport !== 'capture' && transport !== 'resend') throw new ConfigError('unknown_mail_transport');
  // No mail provider outside production (MW-D23; MW.5 requirement 5): a provider credential or setting in
  // the configuration of the preview or a local Worker is refused, never ignored. The one exception is a
  // local Worker with the resend transport, for the integration suite: it talks to a fake provider on
  // loopback only, and its key must be a test key. A mail binding (any other binding with a send method,
  // such as a send_email binding) is refused everywhere, because the one provider is an HTTPS API.
  const localProvider = environment === 'local' && transport === 'resend';
  for (const [key, value] of Object.entries(env)) {
    if (!OWN_BINDINGS.has(key) && typeof value === 'object' && value !== null && typeof (value as { send?: unknown }).send === 'function') {
      throw new ConfigError(environment === 'production' ? 'mail_binding_on_production' : 'mail_binding_outside_production');
    }
    if (environment !== 'production' && MAIL_PROVIDER_NAME.test(key) && !(localProvider && LOCAL_PROVIDER_NAMES.has(key))) {
      throw new ConfigError('mail_provider_outside_production');
    }
  }
  if (transport === 'capture' && environment === 'production') throw new ConfigError('capture_transport_on_production');
  if (transport === 'resend' && environment === 'preview') throw new ConfigError('mail_provider_outside_production');
  if (localProvider) {
    if (!LOOPBACK_URL.test(text(env, 'RESEND_BASE_URL') ?? '')) throw new ConfigError('mail_provider_not_on_loopback');
    const key = text(env, 'RESEND_API_KEY');
    if (key !== null && !isResendTestKey(key)) throw new ConfigError('real_mail_provider_key_outside_production');
  }
  if (environment === 'production') {
    // The provider's address is fixed in the code: no setting can send the key or a mail anywhere else.
    if (env.RESEND_BASE_URL !== undefined) throw new ConfigError('mail_provider_url_on_production');
    // src/config/brand.ts holds a reserved name until the site has its domain (MW-Q20).
    if (site.hostname.endsWith('.invalid')) throw new ConfigError('placeholder_origin_on_production');
  }

  let countries: CountryRules;
  try {
    countries = parseCountryRules(facts.countryRules === undefined ? listedCountryRules : facts.countryRules);
  } catch {
    throw new ConfigError('invalid_waitlist_countries');
  }
  // On production nobody but Cloudflare says where a sign-up comes from, so even `off` is refused there.
  const testCountry = env.COUNTRY_TEST_HEADER;
  if (testCountry !== undefined && environment === 'production') throw new ConfigError('country_test_header_on_production');
  if (testCountry !== undefined && testCountry !== 'on') throw new ConfigError('invalid_country_test_header');

  let end: WaitlistEnd | null;
  try {
    end = parseWaitlistEnd(facts.waitlistEnd === undefined ? listedWaitlistEnd : facts.waitlistEnd);
  } catch {
    throw new ConfigError('invalid_waitlist_end');
  }
  // No real sign-up without a promised end, and on production the clock alone decides when it comes.
  if (end === null && environment === 'production') throw new ConfigError('missing_waitlist_end');
  const testEnd = env.END_TEST_HEADER;
  if (testEnd !== undefined && environment === 'production') throw new ConfigError('end_test_header_on_production');
  if (testEnd !== undefined && testEnd !== 'on') throw new ConfigError('invalid_end_test_header');

  const days = (key: string, fallback: number) => positive(env, key, fallback) * DAY;
  const timeTravelMs = days('TIME_TRAVEL_WINDOW_DAYS', 7);
  const retention: Retention = {
    pendingMs: days('RETENTION_PENDING_DAYS', 7),
    confirmedMonths: positive(env, 'RETENTION_CONFIRMED_MONTHS', 12),
    unsubscribedMs: days('RETENTION_UNSUBSCRIBED_DAYS', 1),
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
  // The maintainer's decision of 2026-12-27; the manage page promises "about two days", this day and the time to the next daily cleanup.
  if (retention.unsubscribedMs > DAY) throw new ConfigError('unsubscribed_retention_over_1_day');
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
    // Rolling 24 hours and rolling 31 days, far below the free plan's shared limits (SEND_CEILING).
    send24h: positive(env, 'BUDGET_SEND_24_HOURS', 20),
    send31d: positive(env, 'BUDGET_SEND_31_DAYS', 500),
    confirmReservedShare: share / 100,
  };
  if (transport === 'resend' && (budgets.send24h > SEND_CEILING.hours24 || budgets.send31d > SEND_CEILING.days31)) throw new ConfigError('send_budget_over_ceiling');
  // Otherwise one visitor could use up everybody's confirmation mail for the day.
  if (environment === 'production' && budgets.prefixMailDay > budgets.send24h * PREFIX_SHARE) throw new ConfigError('network_mail_budget_too_large');
  return { environment, siteOrigin: site, retention, budgets, transport, verifier, countries, testCountryHeader: testCountry === 'on', end, testEndHeader: testEnd === 'on' };
}

/** Builds and checks the configuration; `facts` differ from the repository's own in tests only. */
export async function buildConfig(env: Env, facts: ReleaseFacts = releaseFacts(), scope: Scope = 'worker'): Promise<Config> {
  if (text(env, 'ENVIRONMENT') === 'production') {
    const problems = productionCredentialProblems(env);
    if (problems.length > 0) throw new ConfigError(problems[0]!);
  }
  const vars = checkVars(env, facts);
  if (vars.environment === 'production') {
    // No real sign-up before the final texts, accepted by the maintainer (MW-Q27): production refuses placeholder notices and templates.
    if (facts.placeholderLegal) throw new ConfigError('placeholder_legal_on_production');
    const problems = scope === 'tools' ? [] : productionMailProblems(env);
    if (problems.length > 0) throw new ConfigError(problems[0]!);
  }
  const prefix = PREFIX[vars.environment];
  const hashRing = parseRing(text(env, 'EMAIL_HASH_KEYS'), text(env, 'EMAIL_HASH_KEY_ID'), prefix, 'email_hash_keys');
  const encRing = parseRing(text(env, 'EMAIL_ENC_KEYS'), text(env, 'EMAIL_ENC_KEY_ID'), prefix, 'email_enc_keys');
  const linkRing = parseRing(text(env, 'MANAGE_LINK_KEYS'), text(env, 'MANAGE_LINK_KEY_ID'), prefix, 'manage_link_keys');
  // The capture ring comes with the capture transport only; production refuses it (productionCredentialProblems).
  const captureRing = vars.transport === 'capture' ? parseRing(text(env, 'CAPTURE_KEYS'), text(env, 'CAPTURE_KEY_ID'), prefix, 'capture_keys') : null;
  const bucket = fromBase64Url(text(env, 'RATE_BUCKET_KEY') ?? '');
  if (bucket === null || bucket.length !== 32) throw new ConfigError('invalid_rate_bucket_key');
  const turnstileSecret = text(env, 'TURNSTILE_SECRET');
  if (scope === 'worker' && vars.verifier === 'turnstile' && turnstileSecret === null) throw new ConfigError('missing_turnstile_secret');
  const maintenance = text(env, 'MAINTENANCE_MODE');
  if (maintenance !== null && maintenance !== 'on' && maintenance !== 'off') throw new ConfigError('invalid_maintenance_mode');
  return {
    environment: vars.environment,
    siteOrigin: vars.siteOrigin.origin,
    siteHost: vars.siteOrigin.hostname,
    maintenance: maintenance === 'on',
    mailTransport: vars.transport,
    ...await mailSettings(env, vars.environment, vars.transport, scope),
    challengeVerifier: vars.verifier,
    turnstileSecret,
    emailHashKeys: await importRing(hashRing, hmacKey),
    emailEncKeys: await importRing(encRing, aesKey),
    manageLinkKeys: await importRing(linkRing, hmacKey),
    captureKeys: captureRing === null ? null : await importRing(captureRing, aesKey),
    rateBucketKey: await hmacKey(bucket),
    retention: vars.retention,
    budgets: vars.budgets,
    countries: vars.countries,
    testCountryHeader: vars.testCountryHeader,
    end: vars.end,
    testEndHeader: vars.testEndHeader,
  };
}

const cache = new WeakMap<object, Promise<Config>>();

/** The checked configuration of `env`, built once per env object; rejects with a ConfigError. */
export function loadConfig(env: Env): Promise<Config> {
  let config = cache.get(env);
  if (config === undefined) {
    config = buildConfig(env);
    cache.set(env, config);
  }
  return config;
}

/** The test domains the local Worker accepts (MW-D23); production accepts every domain. */
export const TEST_DOMAINS = ['.example', '.test', '.invalid'] as const;

/** The only address domain the public preview accepts (decision row 370): example.com itself, no subdomain. */
export const PREVIEW_DOMAIN = 'example.com';
