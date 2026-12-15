// scripts/check-ledger.ts: the ledger-to-rule mapping (MW-D03, COPY-2), the pages' ledger rows
// (COPY-3) and the registered honest negatives (allowed-phrases.json, MW-D02).
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { allowedPhrasesProblems, ledgerProblems, pageLedgerProblems, type Ledger } from '../scripts/check-ledger.ts';
import { forbiddenProblems } from '../scripts/check-forbidden.ts';

const context = { rules: ['exactly-once', 'ordering'], claims: ['at-least-once'], statements: ['access-line'], programmeWords: /\bfree\b/i };
const ledger: Ledger = {
  rows: [
    { id: 'A2', status: 'forbidden', group: 'Delivery promises', enforcedBy: ['rule:exactly-once', 'claim:at-least-once'] },
    { id: 'A18', status: 'forbidden', group: 'Delivery promises', enforcedBy: ['rule:ordering'] },
    { id: 'A1', status: 'safe', group: 'Delivery semantics', enforcedBy: [] },
  ],
  pages: { '/index.html': ['A1', 'A2'], '/privacy/index.html': 'utility' },
};

// ==================== LEDGER MAPPING TESTS ====================

test('givenEveryForbiddenAndQualifiedRowMappedToARule_whenChecked_thenPasses', () => {
  assert.deepEqual(ledgerProblems(ledger, context), []);
});

test('givenLedgerRowWithoutRule_whenChecked_thenFails', () => {
  const broken: Ledger = { ...ledger, rows: [...ledger.rows, { id: 'E8', status: 'forbidden', group: 'Commercial proof', enforcedBy: [] }] };
  assert.equal(ledgerProblems(broken, context).length, 1);
});

test('givenRowNamingAnUnknownRuleClaimOrStatement_whenChecked_thenFails', () => {
  for (const reference of ['rule:no-such-rule', 'claim:pending-claim', 'programme:no-such-statement', 'programme-gate:discount', 'other:x']) {
    const broken: Ledger = { ...ledger, rows: [{ id: 'A2', status: 'forbidden', group: 'g', enforcedBy: [reference] }, ledger.rows[1]!] };
    assert.equal(ledgerProblems(broken, context).length > 0, true, reference);
  }
});

test('givenForbiddenRuleThatNoRowNames_whenChecked_thenFails', () => {
  assert.equal(ledgerProblems(ledger, { ...context, rules: [...context.rules, 'orphan-rule'] }).length, 1);
});

// ==================== PAGE LEDGER TESTS (COPY-3) ====================

// MW-Q28: "free during the beta" (ledger row E7) is published only through the approved access line,
// and the pages that show that line carry the row.
test('givenCommittedLedger_whenRead_thenFreeDuringTheBetaRowIsEnforcedByTheApprovedStatement', () => {
  const committed = JSON.parse(readFileSync('ledger.json', 'utf8')) as Ledger;
  const e7 = committed.rows.find((row) => row.id === 'E7');
  assert.ok(e7?.enforcedBy.includes('programme:access-line'), 'E7 names programme:access-line');
  assert.ok(e7?.enforcedBy.includes('programme-gate:free'), 'E7 keeps the programme gate');
  const e8 = committed.rows.find((row) => row.id === 'E8');
  assert.ok(e8?.enforcedBy.includes('rule:commercial-free-terms'), 'E8 names the MW-Q28 limits rule');
  for (const page of ['/index.html', '/early-access/index.html', '/faq/index.html', '/design-partners/index.html']) {
    const rows = committed.pages[page];
    assert.ok(Array.isArray(rows) && rows.includes('E7'), `${page} carries E7`);
  }
});

test('givenEveryPageWithRowsOrUtilityKind_whenChecked_thenPasses', () => {
  assert.deepEqual(pageLedgerProblems(['/index.html', '/privacy/index.html'], ledger), []);
});

test('givenPageWithoutLedgerRowsOrUtilityKind_whenChecked_thenFails', () => {
  assert.equal(pageLedgerProblems(['/index.html', '/privacy/index.html', '/faq/index.html'], ledger).length, 1);
  assert.equal(pageLedgerProblems(['/index.html'], { ...ledger, pages: { '/index.html': [] } }).length, 1);
  assert.equal(pageLedgerProblems(['/index.html'], { ...ledger, pages: { '/index.html': ['Z9'] } }).length, 1);
});

// ==================== ALLOWED PHRASES TESTS (MW-D02) ====================

const phrase = { sentence: 'There is no SDK.', ledger: 'D1', reviewer: 'maintainer', decision: 'MW-D02', date: '2026-12-15' };
const ledgerWithD1: Ledger = { ...ledger, rows: [...ledger.rows, { id: 'D1', status: 'forbidden', group: 'Developer surface', enforcedBy: ['rule:exactly-once'] }] };

test('givenRegisteredNegativeSentence_whenLinted_thenPasses', () => {
  assert.deepEqual(allowedPhrasesProblems([phrase], ledgerWithD1), []);
  assert.deepEqual(forbiddenProblems({ '/a.html': '<p>There is no SDK.</p>' }, [], ['There is no SDK.']), []);
});

test('givenUnregisteredNegativeSentence_whenLinted_thenFails', () => {
  assert.equal(forbiddenProblems({ '/a.html': '<p>There is no SDK.</p>' }, [], []).length, 1);
  assert.equal(forbiddenProblems({ '/a.html': '<p>There is no SDK. Use any URL.</p>' }, [], ['There is no SDK.']).length > 0, true);
});

test('givenAllowedPhraseWithoutReviewerDecisionOrKnownRow_whenChecked_thenFails', () => {
  assert.equal(allowedPhrasesProblems([{ ...phrase, reviewer: '' }], ledgerWithD1).length, 1);
  assert.equal(allowedPhrasesProblems([{ ...phrase, decision: '' }], ledgerWithD1).length, 1);
  assert.equal(allowedPhrasesProblems([{ ...phrase, ledger: 'Z9' }], ledgerWithD1).length, 1);
});

// ==================== COMMITTED FILES TESTS ====================

test('givenCommittedLedgerAndPhrases_whenChecked_thenEveryRowIsEnforcedAndEveryPhraseRegistered', async () => {
  const { committedProblems } = await import('../scripts/check-ledger.ts');
  assert.deepEqual(committedProblems(), []);
  assert.equal(JSON.parse(readFileSync(new URL('../ledger.json', import.meta.url), 'utf8')).rows.length === 84, true);
});
