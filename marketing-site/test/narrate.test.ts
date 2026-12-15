// The delivery simulator's narration (MW.3 workstream C): every step of every scenario is told with
// registered sentences whose placeholders are all filled, the sentences say what the run did, and
// times are formatted the same way everywhere.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { textOf } from '../src/content/copy.ts';
import { simulator } from '../src/content/simulator.ts';
import { duration, fill, narrate } from '../src/sim/narrate.ts';
import { presets, run, sendsOf, steps } from '../src/sim/playground.ts';

const text = textOf(simulator);
const told = (id: string) => {
  const preset = presets.find((entry) => entry.id === id)!;
  const events = run({ preset });
  return steps(events).map((step) => narrate(events, step, sendsOf({ preset }), text));
};

// ==================== FORMATTING ====================

test('givenTemplates_whenFilled_thenEveryKnownPlaceholderIsReplacedAndUnknownOnesStay', () => {
  assert.equal(fill('Attempt {n} to endpoint {endpoint}', { n: 3, endpoint: 'B' }), 'Attempt 3 to endpoint B');
  assert.equal(fill('{missing}', {}), '{missing}');
});

test('givenSimulatedDurations_whenFormatted_thenTheLargestUnitsFirst', () => {
  const cases: [number, string][] = [[0.27, '270 ms'], [1, '1 s'], [47.4, '47 s'], [60, '1 min'], [67, '1 min 7 s'], [3600, '1 h'], [7500, '2 h 5 min'],
    [86_400, '1 d'], [2_595_600, '30 d 1 h']];
  for (const [seconds, expected] of cases) assert.equal(duration(seconds, text.units), expected, String(seconds));
});

// ==================== NARRATION ====================

test('givenEveryScenario_whenEachStepIsTold_thenEveryStepHasSentencesWithNoPlaceholderLeft', () => {
  for (const preset of presets) {
    for (const [index, lines] of told(preset.id).entries()) {
      assert.ok(lines.length > 0, `${preset.id} step ${index}`);
      for (const line of lines) assert.doesNotMatch(line, /\{\w+\}/, `${preset.id} step ${index}: ${line}`);
    }
  }
});

test('givenTheMixedScenario_whenTold_thenAcceptanceFanOutRetryDeadLetterAndReplayInOrder', () => {
  const lines = told('mixed').flat();
  const at = (pattern: RegExp) => lines.findIndex((line) => pattern.test(line));
  assert.ok(at(/^Your app sends order\.created with Idempotency-Key order-1001\.$/) === 0);
  assert.ok(at(/committed in one transaction/) < at(/^202 Accepted: stored, not yet delivered\.$/));
  assert.ok(at(/^202 Accepted/) < at(/fan-out creates one delivery/));
  assert.ok(at(/Attempt 1 to endpoint C: 410, a failure that sending again cannot fix/) >= 0);
  assert.ok(at(/Dead-lettered at once in cycle 0: HTTP_4XX\./) >= 0);
  assert.ok(at(/Attempt 2 to endpoint B: no response in time, which is retried/) >= 0);
  assert.ok(at(/may already have processed it/) > at(/Attempt 2 to endpoint B/));
  assert.ok(at(/You request a replay of endpoint C/) > at(/Dead-lettered at once in cycle 0/));
  assert.ok(at(/^202: cycle 1 opens/) > at(/You request a replay/));
  assert.ok(at(/Attempt 2 to endpoint C: 200\. Delivered\./) > at(/^202: cycle 1 opens/));
});

test('givenRetries_whenTold_thenTheDrawAndItsBoundsAreShown', () => {
  const lines = told('exhausted').flat();
  assert.ok(lines.includes('Retry wait for the step of 10 s: ' + lines.find((line) => line.startsWith('Retry wait for the step of 10 s: '))!.slice(33)));
  assert.match(lines.find((line) => line.startsWith('Retry wait for the step of 10 s'))!, /drawn between 5 s and 15 s\.$/);
  assert.match(lines.find((line) => line.startsWith('Retry wait for the step of 10 h'))!, /drawn between 5 h and 15 h\.$/);
  assert.ok(lines.includes('Dead-lettered in cycle 0: RETRY_EXHAUSTED, every attempt of the cycle failed.'));
});

test('givenTheHorizonScenario_whenTold_thenTheShortenedWaitAndTheHorizonAreNamed', () => {
  const lines = told('horizon').flat();
  assert.ok(lines.includes('The wait is shortened so that the attempt is sent before the cycle’s deadline.'));
  assert.ok(lines.includes('Dead-lettered in cycle 1: RETRY_HORIZON_EXPIRED, the cycle ended without a successful attempt.'));
});

test('givenTheRefusalsScenario_whenTold_thenEachReplayAnswerHasItsSentence', () => {
  const lines = told('refusals').flat();
  for (const sentence of ['409: only a dead-lettered delivery can be replayed.', '200: the same key and reason return cycle 1, which the first request opened.',
    '409: the same replay key with another reason.', '429: over the replay quota.', '409: the event was accepted more than 30 days ago.']) {
    assert.ok(lines.includes(sentence), sentence);
  }
});

test('givenALostAnswer_whenTold_thenTheRetryIsADuplicateForTheReceiver', () => {
  const lines = told('retry').flat();
  assert.ok(lines.includes('Attempt 1 to endpoint B: 200, lost on the way, which is retried.'));
  assert.ok(lines.includes('The receiver had already processed this webhook-id, because the earlier 200 was lost: a duplicate to skip.'));
});

test('givenIdempotentRepeatsAndConflicts_whenTold_thenTheAnswersAreNamed', () => {
  assert.ok(told('duplicate').flat().some((line) => line.startsWith('202 Accepted with Idempotent-Replayed: true')));
  assert.ok(told('conflict').flat().includes('409: the same Idempotency-Key with different content.'));
});

test('givenTheLastAttemptOfACycleFailsRetryably_whenTold_thenItIsNotSaidToBeRetried', () => {
  // Review finding 2: attempt 8 of the exhaustion scenario and attempt 7 of the horizon scenario.
  for (const [id, n] of [['exhausted', 8], ['horizon', 7]] as const) {
    const last = told(id).at(-1)!;
    assert.equal(last[0], `Attempt ${n} to endpoint A: 503, a failure that is normally retried.`, id);
    assert.ok(!last.some((line) => line.includes('which is retried')), id);
  }
});
