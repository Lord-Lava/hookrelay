// The copy registry itself (src/content/*): every factual entry rests on published claims of the
// register at MARKETING_CONTRACT_REF, interface, site and programme entries name none, and no entry
// outside programme-statements.json speaks about access, invitations, the beta or prices
// (decision MW-Q32).
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { claims } from '../src/content/claims.ts';
import { PROGRAMME_WORDS } from '../src/content/programme.ts';
import { forbiddenIn } from '../scripts/lib/forbidden.ts';
import { registryCopy } from '../scripts/registry.ts';

const published = new Set(claims.filter((claim) => claim.status === 'published').map((claim) => claim.id));
const copy = registryCopy();

test('givenRegistry_whenFactualEntriesChecked_thenEachNamesOnlyPublishedClaims', () => {
  const problems = copy.filter((entry) => entry.kind === 'fact' || entry.kind === 'positioning' || entry.kind === 'claim')
    .flatMap((entry) => (entry.claims.length === 0
      ? [`no claim: ${entry.text}`]
      : entry.claims.filter((id) => !published.has(id)).map((id) => `unknown or unpublished ${id}: ${entry.text}`)));
  assert.deepEqual(problems, []);
});

test('givenRegistry_whenLabelEntriesChecked_thenTheyNameNoClaims', () => {
  assert.deepEqual(copy.filter((entry) => ['interface', 'site', 'programme'].includes(entry.kind) && entry.claims.length > 0).map((entry) => entry.text), []);
});

test('givenRegistry_whenNonProgrammeEntriesChecked_thenNoneUsesProgrammeWording', () => {
  assert.deepEqual(copy.filter((entry) => entry.kind !== 'programme' && entry.kind !== 'claim' && PROGRAMME_WORDS.test(entry.text)).map((entry) => entry.text), []);
});

test('givenRegistry_whenEveryEntryOutsideTheClaimsChecked_thenNoneMatchesTheForbiddenList', () => {
  // The forbidden list over the sources as well as the build (review finding R11): verbatim claims
  // are the only exemption, as on the pages.
  const problems = copy.filter((entry) => entry.kind !== 'claim')
    .flatMap((entry) => forbiddenIn(entry.text).map((hit) => `${hit.why} "${hit.match}": ${entry.text}`));
  assert.deepEqual(problems, []);
});
