import 'server-only';

import { readFileSync } from 'node:fs';
import { z } from 'zod';

import { hasErrorKind, markErrorKind } from '#server/errors.ts';

/**
 * A secret value that does not show itself: `JSON.stringify`, string conversion and
 * `util.inspect` print a placeholder, and only {@link reveal} returns the value.
 */
export class Secret {
  readonly #value: string;

  constructor(value: string) {
    this.#value = value;
  }

  reveal(): string {
    return this.#value;
  }

  toJSON(): string {
    return '[redacted]';
  }

  toString(): string {
    return '[redacted]';
  }

  [Symbol.for('nodejs.util.inspect.custom')](): string {
    return 'Secret([redacted])';
  }
}

/** The dashboard's server-side configuration (docs/FRONTEND_PLAN.md section 8, rows of F.2). */
export interface DashboardConfig {
  /** Exact origin of the dashboard, e.g. `https://app.example.in`. */
  readonly dashboardOrigin: string;
  /** Origin of the backend on the internal network, e.g. `http://backend:8080`. */
  readonly backendInternalUrl: string;
  /** The realm's public issuer, e.g. `https://auth.example.in/realms/hookrelay`. */
  readonly oidcIssuer: string;
  /** Keycloak's origin on the internal network, e.g. `http://keycloak-edge:8080`. */
  readonly oidcInternalBaseUrl: string;
  readonly oidcClientId: string;
  readonly oidcClientSecret: Secret;
  readonly sessionIdleSeconds: number;
  readonly sessionAbsoluteSeconds: number;
  readonly sessionMaxEntries: number;
  readonly backendTimeoutMs: number;
  /**
   * Keycloak's account console for the password, two-factor authentication and sessions (F.7), e.g.
   * `https://auth.example.in/realms/hookrelay/account`: a fixed address below the issuer, never one
   * taken from a request.
   */
  readonly keycloakAccountUrl: string;
}

/** Thrown with the names of the invalid variables only, never their values. */
export class ConfigError extends Error {
  readonly variables: readonly string[];

  constructor(variables: readonly string[]) {
    super(`Invalid dashboard configuration: ${variables.join(', ')}`);
    this.name = 'ConfigError';
    this.variables = variables;
    markErrorKind(this, 'ConfigError');
  }
}

/** Whether `value` is a {@link ConfigError} of any bundle (never use `instanceof`: `#server/errors.ts`). */
export function isConfigError(value: unknown): value is ConfigError {
  return hasErrorKind(value, 'ConfigError');
}

export type Environment = Readonly<Record<string, string | undefined>>;
export type ReadSecretFile = (path: string) => Uint8Array;

const REALM_PATH = '/realms/hookrelay';
const MAX_SECRET_BYTES = 256;
const PRINTABLE = /^[\x21-\x7E]+$/;

function parseUrl(raw: string): URL | null {
  if (!PRINTABLE.test(raw) || raw.includes('?') || raw.includes('#') || raw.includes('@')) {
    return null;
  }
  try {
    return new URL(raw);
  } catch {
    return null;
  }
}

/**
 * The localhost rule of section 8: `http://` only for the host `localhost` or `127.0.0.1` with a
 * port; anything else must be `https://` with a host that contains a dot.
 */
function isPublicUrl(url: URL): boolean {
  if (url.protocol === 'http:') {
    return (url.hostname === 'localhost' || url.hostname === '127.0.0.1') && url.port !== '';
  }
  return url.protocol === 'https:' && url.hostname.includes('.');
}

/** An internal service on the Compose network: a host without a dot, such as `backend` or `localhost`. */
function isInternalUrl(url: URL): boolean {
  return (url.protocol === 'http:' || url.protocol === 'https:') && !url.hostname.includes('.');
}

/** The value must already be in its serialized form: an origin, no path or trailing slash. */
const publicOrigin = z.string().refine((raw) => {
  const url = parseUrl(raw);
  return url !== null && url.origin === raw && isPublicUrl(url);
});

const internalOrigin = z.string().refine((raw) => {
  const url = parseUrl(raw);
  return url !== null && url.origin === raw && isInternalUrl(url);
});

/** The issuer: the localhost rule and the path exactly `/realms/hookrelay`, in serialized form. */
const issuer = z.string().refine((raw) => {
  const url = parseUrl(raw);
  return url !== null && url.pathname === REALM_PATH && url.origin + REALM_PATH === raw && isPublicUrl(url);
});

const clientId = z.string().regex(/^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/);

function integer(min: number, max: number, fallback: number): z.ZodType<number> {
  return z
    .string()
    .regex(/^[0-9]{1,9}$/)
    .optional()
    .transform((raw) => (raw === undefined ? fallback : Number(raw)))
    .refine((value) => value >= min && value <= max);
}

/**
 * The largest `HOOKRELAY_SESSION_MAX_ENTRIES`. It depends on the image's heap limit
 * (`--max-old-space-size=384` in frontend/Dockerfile): measured on Node 26.13.0 under that limit
 * (PR #53 review, BFF finding 2), one session with tokens of 1,400, 750 and 1,300 characters
 * (access, refresh, ID) takes about 4.1 KB of heap, so 25,000 sessions take about 105 MiB (about
 * 190 MiB with tokens twice that size) beside about 41 MiB for the warmed-up standalone server,
 * and 100,000 ran out of heap. Raise it only together with the heap limit, after measuring again.
 */
export const SESSION_MAX_ENTRIES_LIMIT = 25_000;

const VARIABLES = {
  HOOKRELAY_DASHBOARD_ORIGIN: publicOrigin,
  HOOKRELAY_BACKEND_INTERNAL_URL: internalOrigin,
  HOOKRELAY_OIDC_ISSUER: issuer,
  HOOKRELAY_OIDC_INTERNAL_BASE_URL: internalOrigin,
  HOOKRELAY_OIDC_CLIENT_ID: clientId,
  HOOKRELAY_SESSION_IDLE_SECONDS: integer(300, 7_200, 1_800),
  HOOKRELAY_SESSION_ABSOLUTE_SECONDS: integer(3_600, 86_400, 43_200),
  HOOKRELAY_SESSION_MAX_ENTRIES: integer(100, SESSION_MAX_ENTRIES_LIMIT, 10_000),
  HOOKRELAY_BACKEND_TIMEOUT_MS: integer(500, 30_000, 5_000),
} as const;

type VariableName = keyof typeof VARIABLES;

const ACCOUNT_URL_VARIABLE = 'HOOKRELAY_KEYCLOAK_ACCOUNT_URL';

/**
 * The account console's address (docs/FRONTEND_PLAN.md section 8, F.7): the localhost rule, in
 * serialized form, and below the issuer (`<issuer>/...`), so it has the sign-in host's origin and
 * the realm's path. The page links to this value only, so no request can change where it points.
 * When the issuer itself is invalid, that variable is reported and only the URL rules apply here.
 */
function isAccountUrl(raw: string | undefined, issuerValue: string | undefined): boolean {
  if (raw === undefined) {
    return false;
  }
  const url = parseUrl(raw);
  if (url === null || url.href !== raw || !isPublicUrl(url)) {
    return false;
  }
  return issuerValue === undefined || (raw.startsWith(`${issuerValue}/`) && raw.length > issuerValue.length + 1);
}

const SECRET_FILE_VARIABLE = 'HOOKRELAY_OIDC_CLIENT_SECRET_FILE';

/** The client secret: a readable file of at most 256 bytes, printable ASCII, one trailing newline allowed. */
function readClientSecret(path: string | undefined, read: ReadSecretFile): Secret | null {
  if (path === undefined || path === '') {
    return null;
  }
  let bytes: Uint8Array;
  try {
    bytes = read(path);
  } catch {
    return null;
  }
  if (bytes.byteLength > MAX_SECRET_BYTES) {
    return null;
  }
  const value = Buffer.from(bytes)
    .toString('utf8')
    .replace(/\r?\n$/, '');
  return PRINTABLE.test(value) ? new Secret(value) : null;
}

/**
 * Validates the environment (pure: the environment and the file reader are parameters). Throws a
 * {@link ConfigError} that lists every invalid variable by name.
 */
export function parseConfig(env: Environment, read: ReadSecretFile): DashboardConfig {
  const invalid: string[] = [];
  const values = new Map<VariableName, unknown>();
  for (const name of Object.keys(VARIABLES) as VariableName[]) {
    const result = VARIABLES[name].safeParse(env[name]);
    if (result.success) {
      values.set(name, result.data);
    } else {
      invalid.push(name);
    }
  }
  const issuerValue = values.has('HOOKRELAY_OIDC_ISSUER') ? String(values.get('HOOKRELAY_OIDC_ISSUER')) : undefined;
  const accountUrl = env[ACCOUNT_URL_VARIABLE];
  if (!isAccountUrl(accountUrl, issuerValue)) {
    invalid.push(ACCOUNT_URL_VARIABLE);
  }
  const secret = readClientSecret(env[SECRET_FILE_VARIABLE], read);
  if (secret === null) {
    invalid.push(SECRET_FILE_VARIABLE);
  }
  if (invalid.length > 0 || secret === null) {
    throw new ConfigError(invalid);
  }
  const text = (name: VariableName): string => String(values.get(name));
  const number = (name: VariableName): number => Number(values.get(name));
  return Object.freeze({
    dashboardOrigin: text('HOOKRELAY_DASHBOARD_ORIGIN'),
    backendInternalUrl: text('HOOKRELAY_BACKEND_INTERNAL_URL'),
    oidcIssuer: text('HOOKRELAY_OIDC_ISSUER'),
    oidcInternalBaseUrl: text('HOOKRELAY_OIDC_INTERNAL_BASE_URL'),
    oidcClientId: text('HOOKRELAY_OIDC_CLIENT_ID'),
    oidcClientSecret: secret,
    sessionIdleSeconds: number('HOOKRELAY_SESSION_IDLE_SECONDS'),
    sessionAbsoluteSeconds: number('HOOKRELAY_SESSION_ABSOLUTE_SECONDS'),
    sessionMaxEntries: number('HOOKRELAY_SESSION_MAX_ENTRIES'),
    backendTimeoutMs: number('HOOKRELAY_BACKEND_TIMEOUT_MS'),
    keycloakAccountUrl: String(accountUrl),
  });
}

let loaded: DashboardConfig | undefined;

/**
 * The process configuration from `process.env`, validated once and memoised. Never called at
 * import time: `next build` has no runtime variables. `register()` in instrumentation.ts calls it
 * at server start so that an invalid configuration stops the process.
 */
export function loadConfig(): DashboardConfig {
  loaded ??= parseConfig(process.env, (path) => readFileSync(path));
  return loaded;
}
