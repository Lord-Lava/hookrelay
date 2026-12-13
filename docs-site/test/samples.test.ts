// Unit tests of the sample runner's verdict (scripts/run-samples.ts): a harness passes only when it
// exits 0 and prints PASS for exactly the expected cases.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { describe, test } from 'node:test';
import { idempotencyGuard, idempotentSampleCases, pullImages, verdict } from '../scripts/run-samples.ts';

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

describe('sample image pulls', () => {
  test('givenTransientPullFailure_whenPulled_thenRetriedWithBackoffAndSucceeds', () => {
    // Given: the registry refuses the first two pulls (for example Docker Hub's 429)
    const calls: string[] = [];
    const waits: number[] = [];
    let failures = 2;

    // When
    const failed = pullImages(['a@sha256:1', 'a@sha256:1'], 3, [10, 30], (image) => {
      calls.push(image);
      return failures-- > 0 ? 1 : 0;
    }, (milliseconds) => waits.push(milliseconds));

    // Then: one image (deduplicated), three attempts, two growing waits
    assert.deepEqual(failed, []);
    assert.equal(calls.length, 3);
    assert.deepEqual(waits, [10, 30]);
  });

  test('givenPersistentPullFailure_whenPulled_thenBoundedAndReported', () => {
    const calls: string[] = [];
    const failed = pullImages(['b@sha256:2'], 3, [1, 1], (image) => (calls.push(image), 1), () => {});
    assert.deepEqual(failed, ['b@sha256:2']);
    assert.equal(calls.length, 3);
  });
});

describe('idempotency key runs', () => {
  /** Runs the guard condition on one shell script, as the idempotency runs do for each sample. */
  function guarded(script: string): boolean {
    const directory = mkdtempSync(path.join(tmpdir(), 'guard-'));
    try {
      const file = path.join(directory, 'sample.sh');
      writeFileSync(file, script);
      const result = spawnSync('sh', ['-c', `f="$1"; if ${idempotencyGuard('sh', 'request attempted')}; then echo PASS; fi`, 'sh', file],
        { encoding: 'utf8', env: { PATH: process.env.PATH ?? '/usr/bin:/bin' } });
      return result.stdout.trim() === 'PASS';
    } finally {
      rmSync(directory, { recursive: true, force: true });
    }
  }

  test('givenSampleThatStopsWithoutTheKeyAndSendsWithIt_whenRun_thenPasses', () => {
    assert.equal(guarded(': "${IDEMPOTENCY_KEY:?set it to your own ID}"\necho request attempted; exit 7\n'), true);
  });

  test('givenSampleWithoutTheCheck_whenRunWithoutTheKey_thenFails', () => {
    // Given: a sample that sends its request (here: says so) whether or not the key is set
    assert.equal(guarded('echo request attempted with "${IDEMPOTENCY_KEY:-a generated key}"; exit 7\n'), false);
  });

  test('givenSampleThatStopsEvenWithTheKey_whenRun_thenFails', () => {
    assert.equal(guarded('echo "IDEMPOTENCY_KEY is never read"; exit 1\n'), false);
  });

  test('givenPublishedSamples_whenSelected_thenOnlyThoseThatReadTheKey', () => {
    // Given
    const published = ['docs-site/samples/curl/send-event.sh', 'docs-site/samples/curl/get-event.sh',
      'docs-site/samples/node/requests/send-event.mjs'];
    const texts: Record<string, string> = {
      'docs-site/samples/curl/send-event.sh': '--header "Idempotency-Key: $IDEMPOTENCY_KEY"',
      'docs-site/samples/curl/get-event.sh': '--header "X-Api-Key: $API_KEY"',
    };

    // When / Then
    assert.deepEqual(idempotentSampleCases(published, 'curl', (file) => texts[file] ?? ''), [{ name: 'send-event.sh' }]);
  });
});
