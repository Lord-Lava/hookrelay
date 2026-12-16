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
const TIMEOUT_MS = 5000;

/**
 * Turnstile siteverify (form-encoded POST to a fixed URL, so no request-controlled destination).
 * A token is single use and valid for 300 seconds; the idempotency key lets a retry of the same
 * request re-verify its token while a solved token cannot carry another body. The answer's hostname
 * must be the site's; only outside production (the preview with Cloudflare's test keys, whose answers
 * may name no hostname, VERIFY in MW.5) may it be absent.
 */
export function turnstileVerifier(secret: string, expectedHost: string, fetcher: typeof fetch = fetch, requireHostname = true): ChallengeVerifier {
  return {
    async verify(input) {
      const body = new URLSearchParams({ secret, response: input.token, remoteip: input.remoteIp, idempotency_key: input.idempotencyKey });
      let response: Response;
      try {
        response = await fetcher(SITEVERIFY, { method: 'POST', body, signal: AbortSignal.timeout(TIMEOUT_MS), redirect: 'error' });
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
      if (answer.hostname === undefined && !requireHostname) return 'ok';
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
