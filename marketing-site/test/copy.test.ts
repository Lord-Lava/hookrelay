// The homepage's claims map (src/content/home.ts): every factual sentence rests on published claims
// of docs-site/claims.json, and every claim rendered verbatim exists and is published (plan A.3.1,
// COPY-1, COPY-3).
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { homeClaimTexts, homeCopy } from '../src/content/home.ts';

const register = JSON.parse(readFileSync(new URL('../../docs-site/claims.json', import.meta.url), 'utf8')) as {
  claims: { id: string; status: string }[];
};
const published = new Set(register.claims.filter((claim) => claim.status === 'published').map((claim) => claim.id));

test('givenHomeCopy_whenFactualEntriesChecked_thenEachNamesOnlyPublishedClaims', () => {
  const problems = homeCopy
    .filter((entry) => entry.kind === 'fact' || entry.kind === 'positioning')
    .flatMap((entry) => (entry.claims.length === 0
      ? [`no claim: ${entry.text}`]
      : entry.claims.filter((id) => !published.has(id)).map((id) => `unknown or unpublished ${id}: ${entry.text}`)));
  assert.deepEqual(problems, []);
});

test('givenHomeClaimTexts_whenChecked_thenEveryIdIsPublished', () => {
  assert.deepEqual(homeClaimTexts.filter((id) => !published.has(id)), []);
});

test('givenInterfaceAndProgrammeEntries_whenChecked_thenTheyNameNoClaims', () => {
  assert.deepEqual(homeCopy.filter((entry) => (entry.kind === 'interface' || entry.kind === 'programme') && entry.claims.length > 0), []);
});
