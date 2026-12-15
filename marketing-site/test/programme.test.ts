// The programme statements mechanism (decision MW-Q32).
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { programmeProblems } from '../scripts/check-programme.ts';
import { loadStatements, statementProblems, type Statement } from '../src/content/programme.ts';

const valid: Statement = { id: 'access-line', sentence: 'Private beta · Access by invitation only.', kind: 'access', decision: 'D1', decided: '2026-12-15', reviewBy: '2027-03-15' };

test('givenCommittedStatements_whenChecked_thenEveryEntryHasDecisionDatesAndReview', () => {
  assert.deepEqual(statementProblems(loadStatements(), '2026-12-15'), []);
});

test('givenEntryWithoutDecision_whenChecked_thenFails', () => {
  assert.deepEqual(statementProblems([{ ...valid, decision: '' }], '2026-12-15'), ['access-line: no approving decision']);
});

test('givenReviewDatePassed_whenChecked_thenFails', () => {
  assert.deepEqual(statementProblems([valid], '2027-04-01'), ['access-line: review-by date 2027-03-15 has passed']);
});

test('givenBetaSentenceOutsideProgrammeText_whenChecked_thenFails', () => {
  const problems = programmeProblems({ '/a.html': '<p>The beta is free for everyone.</p>' }, [valid], [], {});
  assert.equal(problems.length, 1);
});

test('givenProgrammeSentenceInItsSpan_whenChecked_thenPasses', () => {
  assert.deepEqual(programmeProblems({ '/a.html': `<p><span data-programme="access-line">${valid.sentence}</span></p>` }, [valid], [], {}), []);
});

test('givenProgrammeSpanWithAlteredSentence_whenChecked_thenFails', () => {
  assert.equal(programmeProblems({ '/a.html': '<p><span data-programme="access-line">Private beta, open to all.</span></p>' }, [valid], [], {}).length, 1);
});

// MW-Q28 (maintainer decision of 2026-12-16): the access line is the approved wording, and the site
// has one access wording (the superseded "Private beta · Access by invitation only." is gone).
test('givenCommittedStatements_whenRead_thenAccessLineIsTheApprovedFreeBetaWording', () => {
  const access = loadStatements().find((statement) => statement.id === 'access-line');
  assert.equal(access?.sentence, 'Free during the private beta. Access by invitation.');
  assert.match(access?.decision ?? '', /MW-Q28/);
  assert.equal(access?.decided, '2026-12-16');
});

test('givenCommittedStatements_whenRead_thenNoSecondAccessOrPricingWording', () => {
  const others = loadStatements().filter((statement) => statement.id !== 'access-line');
  for (const statement of others) {
    assert.doesNotMatch(statement.sentence, /invitation|\bfree\b|pric/i, statement.id);
  }
});

test('givenUnknownProgrammeId_whenChecked_thenFails', () => {
  assert.equal(programmeProblems({ '/a.html': '<p><span data-programme="nope">Private beta · Access by invitation only.</span></p>' }, [valid], [], {}).length, 1);
});

test('givenClaimTextMentioningAccess_whenChecked_thenExempt', () => {
  const claim = 'An operation reads or changes only the resources of the key’s project.';
  assert.deepEqual(programmeProblems({ '/a.html': `<p><span data-claim="x">${claim}</span></p>` }, [valid], [{ id: 'x', text: claim }], {}), []);
});
