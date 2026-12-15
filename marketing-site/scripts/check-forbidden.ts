// The forbidden list of plan A.3.2 (the docs list plus the marketing extras) over the visible text
// of every built page. A registered claim, rendered verbatim, is exempt as a whole: that is how its
// honest negatives ("does not deliver exactly once") pass; nothing else is.
// Usage (from marketing-site/, after the build): node scripts/check-forbidden.ts [--dist dist]
import path from 'node:path';
import { parseArgs } from 'node:util';
import { distPages, report } from './lib/dist.ts';
import { forbiddenIn } from './lib/forbidden.ts';
import { codeBlocks, visibleBlocks, withoutVerifiedClaims } from './lib/text.ts';
import { assetProblems } from './check-assets.ts';

export { FORBIDDEN, forbiddenIn } from './lib/forbidden.ts';

export interface ClaimEntry {
  id: string;
  text: string;
}

/**
 * Forbidden wording on the built pages. `allowed` holds the sentences of allowed-phrases.json: a block
 * that is, as a whole, exactly one of them passes (MW-D02); a registered sentence inside longer text
 * does not exempt the rest.
 */
export function forbiddenProblems(pages: Record<string, string>, claims: readonly ClaimEntry[], allowed: readonly string[] = []): string[] {
  const byId = new Map(claims.map((claim) => [claim.id, claim.text]));
  const registered = new Set(allowed);
  const problems: string[] = [];
  for (const [page, html] of Object.entries(pages)) {
    for (const block of visibleBlocks(html)) {
      if (registered.has(block.text)) continue;
      // Only a ClaimText span that shows exactly its claim is exempt (review finding R1).
      const text = withoutVerifiedClaims(block, byId);
      for (const hit of forbiddenIn(text)) problems.push(`${page}: forbidden (${hit.why}) "${hit.match}" in "${block.text}"`);
    }
    // A listing that check-code proves is a contiguous excerpt of a contract file is the contract's
    // own text (the Java sample's java.time.Instant, for one); illustrations and inline code are not.
    for (const code of codeBlocks(html).filter((block) => block.source === null)) {
      for (const hit of forbiddenIn(code.text)) problems.push(`${page}: forbidden (${hit.why}) "${hit.match}" in code "${code.text.slice(0, 60)}"`);
    }
  }
  return problems;
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' } } });
  const { claimEntries } = await import('./registry.ts');
  const { allowedSentences } = await import('./check-ledger.ts');
  const root = path.resolve(values.dist);
  process.exitCode = report('check-forbidden', [...forbiddenProblems(distPages(root), claimEntries(), allowedSentences()), ...assetProblems(root)]);
}
