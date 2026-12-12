// Unit tests of the sample runner's verdict (scripts/run-samples.ts): a harness passes only when it
// exits 0 and prints PASS for exactly the expected cases.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { verdict } from '../scripts/run-samples.ts';

const EXPECTED = ['givenVectorA_whenVerified_thenAccepted', 'givenTamperedBody_whenVerified_thenRejected'];
const OUTPUT = EXPECTED.map((name) => `PASS ${name}`).join('\n');

describe('sample runner verdict', () => {
  test('givenEveryCasePassed_whenJudged_thenNoProblems', () => {
    assert.deepEqual(verdict('node', 0, OUTPUT, EXPECTED), []);
  });

  test('givenHarnessSkippingACase_whenJudged_thenFails', () => {
    assert.deepEqual(verdict('node', 0, `PASS ${EXPECTED[0]}`, EXPECTED), [`node: case ${EXPECTED[1]} did not pass`]);
  });

  test('givenFailedCase_whenJudged_thenFails', () => {
    const output = `PASS ${EXPECTED[0]}\nFAIL ${EXPECTED[1]} (expected false, got true)`;
    assert.deepEqual(verdict('go', 1, output, EXPECTED), ['go: exit status 1', `go: case ${EXPECTED[1]} did not pass`]);
  });

  test('givenUnexpectedCaseOrDockerError_whenJudged_thenFails', () => {
    assert.deepEqual(verdict('java', 0, `${OUTPUT}\nPASS givenExtra_whenVerified_thenAccepted`, EXPECTED),
      ['java: unexpected case givenExtra_whenVerified_thenAccepted']);
    assert.equal(verdict('java', 'docker could not run: ENOENT', '', []).length, 1);
  });
});
