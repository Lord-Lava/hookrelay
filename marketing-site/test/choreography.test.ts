// The hero's choreography (plan 8.2 and 8.7): derived from the engine's run, monotonic, with the
// acceptance transaction before the 202, the 202 before fan-out, and the replay as its own step
// after the dead letter.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { compress, figure1Choreography, MOTION } from '../src/sim/choreography.ts';
import { simulate } from '../src/sim/engine.ts';
import { heroScenario, heroSeed } from '../src/sim/scenarios.ts';

const run = (seed = heroSeed) => figure1Choreography(simulate({ seed, scenario: heroScenario }));
const at = (choreography: ReturnType<typeof run>, key: string) => {
  const cue = choreography.cues.find((entry) => entry.key === key);
  assert.ok(cue, `cue ${key}`);
  return cue.at;
};

// ==================== TIME COMPRESSION ====================

test('givenLongerSimulatedWaits_whenCompressed_thenMonotonicAndLogScaled', () => {
  const points = [0, 0.1, 1, 10, 60, 300, 3600, 86_400].map((seconds) => compress(seconds));
  points.forEach((value, index) => assert.ok(index === 0 || value > points[index - 1]!));
  // Ten times the wait is far less than ten times the playback.
  assert.ok(compress(600) < 3 * compress(10));
  assert.throws(() => compress(-1), /negative/);
});

// ==================== FIGURE 1 SEQUENCE ====================

test('givenScenarioS1_whenChoreographed_thenTransactionThenAnswerThenFanOut', () => {
  const choreography = run();
  assert.equal(at(choreography, 'store-event'), at(choreography, 'store-intent'), 'event and publish intent appear together');
  assert.ok(at(choreography, 'store-event') < at(choreography, 'answer-label'));
  assert.ok(at(choreography, 'answer-label') < at(choreography, 'store-later'));
  assert.ok(at(choreography, 'answer-label') < at(choreography, 'fanout'));
});

test('givenScenarioS1_whenChoreographed_thenEveryAttemptOfTheRunHasACue', () => {
  const choreography = run();
  for (const key of ['a-1', 'b-1', 'b-wait-1', 'b-2', 'b-wait-2', 'b-3', 'b-same-id', 'c-1', 'a-pill', 'b-pill', 'c-pill', 'c-replay-route', 'c-replay', 'c-2', 'c-final']) {
    at(choreography, key);
  }
  assert.equal(choreography.cues.some((cue) => cue.key === 'a-2' || cue.key === 'c-3'), false);
});

test('givenScenarioS1_whenChoreographed_thenReplayIsStepSixAfterTheDeadLetter', () => {
  const choreography = run();
  assert.equal(choreography.steps.length, 6);
  assert.ok(at(choreography, 'c-pill') < at(choreography, 'c-replay-route'));
  assert.ok(at(choreography, 'c-replay') < at(choreography, 'c-2'));
  for (const key of ['c-replay-route', 'c-replay', 'c-2', 'c-final', 'step-6']) {
    assert.equal(choreography.cues.find((cue) => cue.key === key)!.step, 6);
  }
  assert.equal(choreography.cues.find((cue) => cue.key === 'c-1')!.step, 5);
});

test('givenScenarioS1_whenChoreographed_thenRetryHopsFollowTheirWaits', () => {
  const choreography = run();
  assert.ok(at(choreography, 'b-1') <= at(choreography, 'b-wait-1'));
  assert.ok(at(choreography, 'b-wait-1') <= at(choreography, 'b-hop-2'));
  assert.ok(at(choreography, 'b-2') < at(choreography, 'b-3'));
  // A one-minute wait takes longer to play than a ten-second one.
  assert.ok(at(choreography, 'b-3') - at(choreography, 'b-2') > at(choreography, 'b-2') - at(choreography, 'b-1'));
});

test('givenAnySeed_whenChoreographed_thenStepsAreContiguousAndPlaybackIsBounded', () => {
  for (let seed = 1; seed < 200; seed += 1) {
    const choreography = run(seed);
    choreography.steps.forEach((step, index) => {
      assert.ok(step.end > step.start);
      if (index > 0) assert.equal(step.start, choreography.steps[index - 1]!.end);
    });
    assert.equal(choreography.steps.at(-1)!.end, choreography.total);
    for (const cue of choreography.cues) {
      assert.ok(cue.at >= 0 && cue.at + cue.duration <= choreography.total, `${cue.key} inside the playback`);
      const step = choreography.steps[cue.step - 1]!;
      assert.ok(cue.at >= step.start && cue.at < step.end, `${seed}: ${cue.key} at ${cue.at} in step ${cue.step} ${step.start}-${step.end}`);
    }
    // Plan 8.2: about 21 s at most, and long enough to follow.
    assert.ok(choreography.total > 9_000 && choreography.total < 22_000, String(choreography.total));
    assert.ok(choreography.cues.length <= 60, 'at most 60 animated nodes (plan 8.4)');
  }
});

test('givenMotionTokens_whenRead_thenThePlanDurations', () => {
  assert.equal(MOTION.travel, 600);
  assert.equal(MOTION.dwell, 900);
});
