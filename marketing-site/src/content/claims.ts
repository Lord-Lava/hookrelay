// The shared reliability-claims register (docs-site/claims.json, plan A.3). The marketing site reads
// it; it never copies a claim's wording. An unknown id or a claim that is not published throws, so
// the build fails (plan COPY-1).
import register from '../../../docs-site/claims.json';
import { applyBrandTokens } from '../config/site.ts';

export interface Claim {
  id: string;
  text: string;
  status: string;
}

export const claims: readonly Claim[] = register.claims;

export function publishedClaim(id: string): Claim {
  const claim = claims.find((entry) => entry.id === id);
  if (claim === undefined) throw new Error(`unknown claim id "${id}"`);
  if (claim.status !== 'published') throw new Error(`claim "${id}" is ${claim.status} and must not be published`);
  return claim;
}

/** The claim's sentence with brand tokens applied, verbatim otherwise. */
export function claimText(id: string): string {
  return applyBrandTokens(publishedClaim(id).text);
}
