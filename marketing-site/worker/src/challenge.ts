// The challenge check of a submission behind an interface (ADR-042 exception A): Cloudflare
// Turnstile's siteverify in deployments, and a local stub for tests and wrangler dev, which the
// configuration check refuses on the production origin. Every failure is a refusal: a failed or
// replayed token is 403, and an unreachable verifier is 503 with nothing stored (fail closed).

export type ChallengeOutcome = 'ok' | 'failed' | 'unavailable';

export interface ChallengeInput {
  token: string;
  remoteIp: string;
  /** UUID-shaped HMAC over the Idempotency-Key and the request fingerprint (plan 11.5 step 5). */
  idempotencyKey: string;
}

export interface ChallengeVerifier {
  verify(input: ChallengeInput): Promise<ChallengeOutcome>;
}

export const SITEVERIFY = 'https://challenges.cloudflare.com/turnstile/v0/siteverify';

/**
 * Cloudflare's documented dummy sitekeys and secret keys (developers.cloudflare.com/turnstile/
 * troubleshooting/testing/, read 2026-12-16). They work on any hostname and answer for the dummy
 * token only, so they may run on the preview but never on production (MW.5 requirement 3): the
 * production configuration check, the wrangler template check and the post-deploy check refuse them.
 */
export const TURNSTILE_TEST_SITEKEYS: ReadonlySet<string> = new Set([
  '1x00000000000000000000AA', '2x00000000000000000000AB', '1x00000000000000000000BB', '2x00000000000000000000BB', '3x00000000000000000000FF',
]);
export const TURNSTILE_TEST_SECRETS: ReadonlySet<string> = new Set([
  '1x0000000000000000000000000000000AA', '2x0000000000000000000000000000000AA', '3x0000000000000000000000000000000AA',
]);
/** The hostname siteverify names for every success under a test secret key (Cloudflare's testing page). */
export const TURNSTILE_TEST_HOSTNAME = 'example.com';

/** Whether `value` (surrounding whitespace ignored) is one of Cloudflare's Turnstile test credentials. */
export function isTurnstileTestCredential(value: string): boolean {
  const trimmed = value.trim();
  return TURNSTILE_TEST_SITEKEYS.has(trimmed) || TURNSTILE_TEST_SECRETS.has(trimmed);
}
const TIMEOUT_MS = 5000;

/**
 * Turnstile siteverify (form-encoded POST to a fixed URL, so no request-controlled destination).
 * A token is single use and valid for 300 seconds; the idempotency key lets a retry of the same
 * request re-verify its token while a solved token cannot carry another body. The answer's hostname
 * must be the site's. Only outside production (the preview, which runs Cloudflare's test keys until a
 * preview widget exists) may it be absent, or the test keys' fixed `example.com` (verified in MW.5:
 * a test secret answers every success with that hostname, so the site's own could never match).
 */
export function turnstileVerifier(secret: string, expectedHost: string, fetcher: typeof fetch = fetch, requireHostname = true): ChallengeVerifier {
  return {
    async verify(input) {
      const body = new URLSearchParams({ secret, response: input.token, remoteip: input.remoteIp, idempotency_key: input.idempotencyKey });
      let response: Response;
      try {
        // redirect: 'manual' works on compatibility_date 2026-12-01 (where 'error' throws TypeError
        // without fetch_redirect_error); any 3xx is never followed and fails !response.ok below.
        response = await fetcher(SITEVERIFY, { method: 'POST', body, signal: AbortSignal.timeout(TIMEOUT_MS), redirect: 'manual' });
      } catch {
        return 'unavailable';
      }
      if (!response.ok) return 'unavailable';
      let answer: { success?: unknown; hostname?: unknown };
      try {
        answer = (await response.json()) as { success?: unknown; hostname?: unknown };
      } catch {
        return 'unavailable';
      }
      if (answer.success !== true) return 'failed';
      if (!requireHostname && (answer.hostname === undefined || answer.hostname === TURNSTILE_TEST_HOSTNAME)) return 'ok';
      if (answer.hostname !== expectedHost) return 'failed';
      return 'ok';
    },
  };
}

/**
 * The local stub (never on the production origin): `stub-pass-…` tokens pass once, and again only
 * with the same idempotency key (as siteverify's idempotency_key allows); `stub-unavailable-…`
 * behaves as an unreachable verifier; anything else fails.
 */
export function stubVerifier(): ChallengeVerifier {
  const used = new Map<string, string>();
  return {
    async verify(input) {
      if (/^stub-unavailable(?:-[A-Za-z0-9_-]{1,64})?$/.test(input.token)) return 'unavailable';
      if (!/^stub-pass-[A-Za-z0-9_-]{1,64}$/.test(input.token)) return 'failed';
      const key = used.get(input.token);
      if (key !== undefined && key !== input.idempotencyKey) return 'failed';
      used.set(input.token, input.idempotencyKey);
      return 'ok';
    },
  };
}
