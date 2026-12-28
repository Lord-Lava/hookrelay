// The country check of a new sign-up (ADR-042, amendment of step MW.8). Cloudflare reports the country of
// the client's address in request.cf.country, the value of its CF-IPCountry header: an ISO 3166-1 alpha-2
// code, XX when it has no data, T1 for the Tor network, or null (developers.cloudflare.com/workers/
// runtime-apis/request/ and /fundamentals/reference/http-headers/, read 2026-12-27). The Worker reads it once,
// compares it with src/config/waitlist-countries.json and forgets it: it is never stored, logged or counted.
// It is a hint, not a proof: a VPN gets around it, and a traveller from a listed country can be refused.
//
// The answer is 403: the request is understood and refused, and sending it again does not help. 451 is for a
// demand of the law (RFC 7725), and this list is the maintainer's own choice.
import type { CountryRules } from '../../src/config/waitlist-countries.ts';
import type { Config } from './config.ts';
import { HttpError } from './http.ts';

export type CountryDecision = 'open' | 'not-open' | 'unknown';

export function countryDecision(rules: CountryRules, reported: unknown): CountryDecision {
  if (typeof reported !== 'string' || !/^[A-Z]{2}$/.test(reported) || reported === 'XX') return rules.unknownCountry === 'accept' ? 'open' : 'unknown';
  return rules.countries.includes(reported) ? 'open' : 'not-open';
}

/**
 * The country a tester claims, where the configuration has COUNTRY_TEST_HEADER=on: the preview's checks run
 * on machines whose country nobody knows. Production refuses that setting (src/config.ts checkVars) and
 * ignores the header.
 */
export const TEST_COUNTRY_HEADER = 'X-Waitlist-Test-Country';

/** Refuses a sign-up from a country that is not on the list, before anything of the request is read or counted. */
export function requireListedCountry(config: Config, request: Request): void {
  const claimed = config.testCountryHeader ? request.headers.get(TEST_COUNTRY_HEADER) : null;
  const decision = countryDecision(config.countries, claimed ?? (request as { cf?: { country?: unknown } }).cf?.country);
  if (decision !== 'open') throw new HttpError(403, decision === 'unknown' ? 'country-unknown' : 'country-not-open');
}
