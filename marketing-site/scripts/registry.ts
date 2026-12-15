// The copy registry: every string the site may show (src/content/*), every claim of the register at
// MARKETING_CONTRACT_REF, every programme statement and the brand values.
import { brand, navigation } from '../src/config/site.ts';
import { claims } from '../src/content/claims.ts';
import { chrome } from '../src/content/chrome.ts';
import { collectCopy, type Copy } from '../src/content/copy.ts';
import * as home from '../src/content/home.ts';
import * as lab from '../src/content/lab.ts';
import * as pages from '../src/content/pages.ts';
import * as simulator from '../src/content/simulator.ts';
import { loadStatements } from '../src/content/programme.ts';
import { applyBrandTokens } from '../src/config/site.ts';

export function registryCopy(): Copy[] {
  return collectCopy([chrome, home, pages, simulator, lab]);
}

export function registryStrings(): string[] {
  return [
    ...registryCopy().map((entry) => entry.text),
    ...claims.filter((claim) => claim.status === 'published').map((claim) => applyBrandTokens(claim.text)),
    ...loadStatements().map((statement) => statement.sentence),
    brand.productName, brand.wordmark, ...navigation.map((item) => item.label),
  ].map((text) => text.replace(/\s+/g, ' ').trim());
}

export function claimEntries(): { id: string; text: string }[] {
  // Only published claims are registered: a pending one pasted into markup must fail the gates.
  return claims.filter((claim) => claim.status === 'published')
    .map((claim) => ({ id: claim.id, text: applyBrandTokens(claim.text).replace(/\s+/g, ' ').trim() }));
}
