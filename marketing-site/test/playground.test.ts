// The delivery playground's model (authorisation section 11): the twelve scenarios tell the stories
// the page promises, a run is deterministic and an action changes nothing before its moment, the
// step-by-step reading covers the run, and the event editor refuses or explains what the engine
// does not simulate.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import type { SimEvent } from '../src/sim/engine.ts';
import { checkEventInput, checkReplayInput, utf8Bytes, type EventInput, type ReplayInput } from '../src/sim/event-input.ts';
import { illustrative } from '../src/sim/illustrative.ts';
import { actionTime, answerPatternIds, presets, run, stateAt, steps, type Action, type Preset, type State } from '../src/sim/playground.ts';
import { policy } from '../src/sim/policy.ts';

const preset = (id: string): Preset => presets.find((candidate) => candidate.id === id)!;
const finalState = (events: readonly SimEvent[]): State => stateAt(events, events.length - 1);
const ends = (state: State, endpoint: string) => state.deliveries.find((delivery) => delivery.endpoint === endpoint)!.cycles.map((cycle) => {
  const end = cycle.end;
  return end === undefined ? 'open' : end.status === 'DELIVERED' ? 'DELIVERED' : end.reason;
});
const attempts = (state: State, endpoint: string) => state.deliveries.find((delivery) => delivery.endpoint === endpoint)!.cycles.map((cycle) => cycle.attempts.length);
const valid: EventInput = { eventType: 'order.created', idempotencyKey: 'order-1001', data: '{"orderId":"ord_1001"}' };

// ==================== SCENARIOS ====================

test('givenThePlayground_whenListed_thenTwelveScenariosInThePageOrder', () => {
  assert.deepEqual(presets.map((entry) => entry.id),
    ['success', 'mixed', 'persistent', 'permanent', 'retry', 'exhausted', 'horizon', 'duplicate', 'conflict', 'replay', 'replay-fails', 'refusals']);
});

test('givenEachScenario_whenRun_thenItTellsItsStory', () => {
  const stories: Record<string, (state: State) => void> = {
    success: (state) => assert.deepEqual(ends(state, 'A'), ['DELIVERED']),
    mixed: (state) => {
      assert.deepEqual(ends(state, 'A'), ['DELIVERED']);
      assert.deepEqual(attempts(state, 'B'), [3]);
      assert.deepEqual(ends(state, 'B'), ['DELIVERED']);
      assert.deepEqual(ends(state, 'C'), ['HTTP_4XX', 'DELIVERED']);
    },
    persistent: (state) => {
      assert.deepEqual(attempts(state, 'A'), [6]);
      assert.deepEqual(ends(state, 'A'), ['DELIVERED']);
    },
    permanent: (state) => {
      assert.deepEqual(ends(state, 'A'), ['HTTP_4XX']);
      assert.deepEqual(ends(state, 'B'), ['HTTP_3XX']);
      assert.deepEqual(attempts(state, 'A'), [1]);
    },
    retry: (state) => {
      assert.deepEqual(attempts(state, 'A'), [2]);
      // The lost answer: the receiver did the work, so the retry is a duplicate for it.
      const b = state.deliveries.find((delivery) => delivery.endpoint === 'B')!.cycles[0]!.attempts;
      assert.equal(b[1]!.duplicate, true);
    },
    exhausted: (state) => {
      assert.deepEqual(attempts(state, 'A'), [policy.retry.maxAttempts]);
      assert.deepEqual(ends(state, 'A'), ['RETRY_EXHAUSTED']);
    },
    horizon: (state) => {
      assert.deepEqual(ends(state, 'A'), ['HTTP_4XX', 'RETRY_HORIZON_EXPIRED']);
      assert.ok(attempts(state, 'A')[1]! < policy.retry.maxAttempts);
      const cycle = state.deliveries[0]!.cycles[1]!;
      // The replay's cycle ends where the replay window ends (accepted + 30 days), not 24 hours later.
      assert.equal(cycle.deadline, illustrative.commitSeconds + policy.replay.windowSeconds);
    },
    duplicate: (state) => {
      assert.deepEqual(state.requests.map((request) => request.answer), [{ status: 202, replayed: false }, { status: 202, replayed: true }]);
      assert.equal(state.deliveries.length, 1);
    },
    conflict: (state) => {
      assert.deepEqual(state.requests.map((request) => request.answer?.status), [202, 409]);
      assert.equal(state.deliveries.length, 1);
    },
    replay: (state) => {
      assert.deepEqual(ends(state, 'A'), ['HTTP_4XX', 'DELIVERED']);
      assert.deepEqual(state.replays.map((replay) => replay.answer?.status), [202]);
    },
    'replay-fails': (state) => assert.deepEqual(ends(state, 'A'), ['HTTP_4XX', 'HTTP_4XX']),
    refusals: (state) => {
      const answers = state.replays.map((replay) => `${replay.answer!.status}${replay.answer!.refusal === undefined ? '' : ` ${replay.answer!.refusal}`}`);
      assert.deepEqual(answers, ['409 not-dead-lettered', '202', '200', '409 reason-conflict', ...Array<string>(policy.replay.quotaRequests - 4).fill('200'),
        '429 quota', '409 outside-window']);
      assert.ok(state.replays.find((replay) => replay.answer!.status === 429)!.answer!.retryAfterSeconds! >= 1);
    },
  };
  for (const entry of presets) stories[entry.id]!(finalState(run({ preset: entry })));
});

test('givenEveryScenarioAndAnswerPattern_whenRun_thenTheEngineAcceptsIt', () => {
  for (const entry of presets) {
    for (const pattern of answerPatternIds) {
      const answers = Object.fromEntries(entry.endpoints.map((endpoint) => [endpoint.id, pattern]));
      assert.doesNotThrow(() => run({ preset: entry, answers }), `${entry.id} with ${pattern}`);
    }
  }
});

// ==================== DETERMINISM AND ACTIONS ====================

test('givenTheSameScenarioAnswersAndActions_whenRunTwice_thenTheSameRun', () => {
  const actions: Action[] = [{ kind: 'replay', at: 900, endpoint: 'A', submission: 0, idempotencyKey: 'r-1', reason: 'fixed' }];
  for (const entry of presets) assert.deepEqual(run({ preset: entry, actions }), run({ preset: entry, actions }), entry.id);
});

test('givenAnAction_whenAdded_thenNothingBeforeItsMomentChanges', () => {
  for (const entry of presets) {
    const before = run({ preset: entry });
    for (const [index, step] of steps(before).entries()) {
      if (index % 3 !== 0) continue;
      const at = actionTime(steps(before), index);
      const after = run({ preset: entry, actions: [{ kind: 'send', at, event: { eventType: 'order.created', idempotencyKey: 'other', data: '{"orderId":"ord_2"}' } }] });
      const prefix = (events: SimEvent[]) => events.filter((event) => event.t < at);
      assert.deepEqual(prefix(after), prefix(before), `${entry.id} at step ${index} (${step.kind})`);
    }
  }
});

test('givenADeadLetteredDelivery_whenYouReplayIt_thenANewCycleWithContinuingAttemptNumbers', () => {
  const entry = preset('permanent');
  const before = run({ preset: entry });
  const stepList = steps(before);
  const at = actionTime(stepList, stepList.length - 1);
  const events = run({ preset: entry, actions: [{ kind: 'replay', at, endpoint: 'A', submission: 0, idempotencyKey: 'replay-1', reason: 'fixed' }] });
  const state = finalState(events);
  assert.deepEqual(state.replays.map((replay) => replay.answer?.status), [202]);
  const a = state.deliveries.find((delivery) => delivery.endpoint === 'A')!;
  assert.deepEqual(a.cycles.map((cycle) => cycle.attempts.map((attempt) => attempt.attempt)), [[1], [2]]);
  assert.equal(new Set(events.filter((event) => event.kind === 'attempt-started' && event.endpoint === 'A').map((event) => 'webhookId' in event && event.webhookId)).size, 1);
});

test('givenYourOwnSends_whenTheyRepeatOrConflict_thenTheIdempotencyAnswers', () => {
  const entry = preset('success');
  const original = entry.sends[0]!.event;
  const events = run({ preset: entry, actions: [
    { kind: 'send', at: 10, event: original },
    { kind: 'send', at: 11, event: { ...original, data: original.data.replace('10.00', '11.00') } },
    { kind: 'send', at: 12, event: { ...original, idempotencyKey: '' } },
  ] });
  const state = finalState(events);
  assert.deepEqual(state.requests.map((request) => request.answer), [{ status: 202, replayed: false }, { status: 202, replayed: true }, { status: 409 }, { status: 202, replayed: false }]);
  assert.equal(state.deliveries.length, 2);
});

test('givenReplayRequestsBeyondTheQuota_whenSentWithinOneWindow_thenRefusedWith429AndRetryAfter', () => {
  const entry = preset('permanent');
  const at = actionTime(steps(run({ preset: entry })), steps(run({ preset: entry })).length - 1);
  const actions: Action[] = Array.from({ length: policy.replay.quotaRequests + 1 }, (_, index) => ({ kind: 'replay', at: at + index, endpoint: 'A', submission: 0, idempotencyKey: 'replay-1', reason: 'fixed' }));
  const state = finalState(run({ preset: entry, actions }));
  assert.deepEqual(state.replays.at(-1)!.answer, { status: 429, refusal: 'quota', retryAfterSeconds: policy.replay.quotaWindowSeconds - policy.replay.quotaRequests });
});

// ==================== STEPS AND STATE ====================

test('givenARun_whenReadStepByStep_thenTheStepsAreOrderedAndCoverEachStoryEvent', () => {
  for (const entry of presets) {
    const events = run({ preset: entry });
    const list = steps(events);
    for (const [index, step] of list.entries()) {
      assert.ok(step.from <= step.to);
      if (index > 0) assert.ok(step.from > list[index - 1]!.to, `${entry.id}: steps overlap`);
      if (index > 0) assert.ok(step.t >= list[index - 1]!.t);
    }
    const covered = new Set(list.flatMap((step) => Array.from({ length: step.to - step.from + 1 }, (_, offset) => step.from + offset)));
    for (const [index, event] of events.entries()) {
      if (['submitted', 'committed', 'accepted', 'conflict', 'fanned-out', 'attempt-finished', 'retry-scheduled', 'delivered', 'dead-lettered', 'replay-requested', 'replay-answered'].includes(event.kind)) {
        assert.ok(covered.has(index), `${entry.id}: ${event.kind} at ${index} is in no step`);
      }
    }
  }
});

test('givenTheMixedScenario_whenInspectedBeforeTheReplay_thenCIsDeadLetteredInCycleZero', () => {
  const events = run({ preset: preset('mixed') });
  const list = steps(events);
  const replayStep = list.findIndex((step) => step.kind === 'replay');
  const before = stateAt(events, list[replayStep - 1]!.to);
  const c = before.deliveries.find((delivery) => delivery.endpoint === 'C')!;
  assert.equal(c.status, 'DEAD_LETTERED');
  assert.equal(c.cycles.length, 1);
  const after = stateAt(events, list[replayStep]!.to);
  assert.equal(after.deliveries.find((delivery) => delivery.endpoint === 'C')!.status, 'PENDING');
  assert.equal(after.deliveries.find((delivery) => delivery.endpoint === 'C')!.cycles.length, 2);
});

test('givenARetryingDelivery_whenInspectedBetweenAttempts_thenItsScheduledRetryIsShown', () => {
  const events = run({ preset: preset('exhausted') });
  const list = steps(events);
  const state = stateAt(events, list.find((step) => step.kind === 'attempt')!.to);
  const retry = state.deliveries[0]!.cycles[0]!.retry!;
  const step = policy.retry.scheduleSeconds[0]!;
  assert.equal(retry.stepSeconds, step);
  assert.ok(retry.drawnSeconds >= Math.floor(step / 2) && retry.drawnSeconds <= step + Math.floor(step / 2));
});

// ==================== EVENT EDITOR ====================

test('givenValidEvent_whenChecked_thenSimulatedWithItsCanonicalForm', () => {
  assert.deepEqual(checkEventInput({ ...valid, data: '{ "b": 1, "a": [true, null] }' }), { verdict: 'simulated', canonical: '{"a":[true,null],"b":1}', bytes: 29 });
  assert.equal(checkEventInput({ ...valid, idempotencyKey: '' }).verdict, 'simulated');
});

test('givenInputTheContractRefuses_whenChecked_thenTheApiWouldAnswer400ForItsReason', () => {
  const cases: [Partial<EventInput>, string][] = [
    [{ eventType: 'Order.Created' }, 'event-type'], [{ eventType: 'order..created' }, 'event-type'], [{ eventType: 'a'.repeat(policy.ingest.eventType.maxLength + 1) }, 'event-type'],
    [{ idempotencyKey: 'has space' }, 'idempotency-key'], [{ idempotencyKey: 'k'.repeat(policy.ingest.idempotencyKey.maxLength + 1) }, 'idempotency-key'],
    [{ data: '{"a":' }, 'not-json'], [{ data: '[1,2]' }, 'data-not-object'], [{ data: '"text"' }, 'data-not-object'],
    [{ data: '{"v":"\\u0000"}' }, 'nul'], [{ data: `{"v":${'9'.repeat(policy.ingest.maxNumberDigits + 1)}}` }, 'number-digits'], [{ data: '{"\\ud800":1}' }, 'surrogate-name'],
  ];
  for (const [change, reason] of cases) assert.deepEqual(checkEventInput({ ...valid, ...change }), { verdict: 'api-400', reason }, JSON.stringify(change));
  // The boundaries themselves are accepted.
  assert.equal(checkEventInput({ ...valid, eventType: 'a'.repeat(policy.ingest.eventType.maxLength) }).verdict, 'simulated');
  assert.equal(checkEventInput({ ...valid, idempotencyKey: 'k'.repeat(policy.ingest.idempotencyKey.maxLength) }).verdict, 'simulated');
  assert.equal(checkEventInput({ ...valid, data: `{"v":${'9'.repeat(policy.ingest.maxNumberDigits)}}` }).verdict, 'simulated');
});

test('givenInputTheEngineDoesNotCompareLikeTheBackend_whenChecked_thenNotSimulatedWithItsReason', () => {
  const cases: [string, string][] = [['{"a":1e2}', 'exponent'], ['{"a":-0}', 'negative-zero'], ['{"a":1,"a":1}', 'duplicate-name'], ['{"v":"\\ud800"}', 'surrogate-value']];
  for (const [data, reason] of cases) assert.deepEqual(checkEventInput({ ...valid, data }), { verdict: 'not-simulated', reason }, data);
});

test('givenDataOverThePlaygroundLimit_whenChecked_thenNotSimulatedAndTheLimitIsFarBelowTheApis', () => {
  const filler = (bytes: number) => `{"v":"${'x'.repeat(bytes - 8)}"}`;
  assert.equal(utf8Bytes(filler(illustrative.playgroundMaxDataBytes)), illustrative.playgroundMaxDataBytes);
  assert.equal(checkEventInput({ ...valid, data: filler(illustrative.playgroundMaxDataBytes) }).verdict, 'simulated');
  assert.deepEqual(checkEventInput({ ...valid, data: filler(illustrative.playgroundMaxDataBytes + 1) }), { verdict: 'not-simulated', reason: 'over-playground-limit' });
  // Multi-byte characters count as their UTF-8 bytes.
  assert.equal(utf8Bytes('é€😀'), 9);
  // Far below the contract's 413 limits, so none of them can be reached from the editor.
  assert.ok(illustrative.playgroundMaxDataBytes * 16 <= policy.ingest.maxDataBytes);
});

test('givenPlaygroundSources_whenScanned_thenNoClockRandomnessDomOrNetwork', () => {
  for (const file of ['playground.ts', 'event-input.ts']) {
    const source = readFileSync(new URL(`../src/sim/${file}`, import.meta.url), 'utf8').replace(/\/\/.*$/gm, '');
    for (const banned of [/\bDate\b/, /Math\.random/, /\bfetch\b/, /\bdocument\./, /\bwindow\./, /\bglobalThis\b/, /XMLHttpRequest/, /performance\.now/, /localStorage|sessionStorage/]) {
      assert.doesNotMatch(source, banned, `${file}: ${banned}`);
    }
  }
});

test('givenReplayInputs_whenChecked_thenTheReplayRequestRulesApply', () => {
  const ok = { idempotencyKey: 'replay-a-1', reason: 'receiver fixed' };
  assert.equal(checkReplayInput(ok), null);
  assert.equal(checkReplayInput({ ...ok, reason: 'r'.repeat(policy.replay.reasonMaxLength) }), null);
  const cases: [Partial<ReplayInput>, string][] = [
    [{ idempotencyKey: '' }, 'replay-key'], [{ idempotencyKey: 'has space' }, 'replay-key'], [{ idempotencyKey: 'k'.repeat(policy.replay.idempotencyKey.maxLength + 1) }, 'replay-key'],
    [{ reason: '' }, 'reason-length'], [{ reason: 'r'.repeat(policy.replay.reasonMaxLength + 1) }, 'reason-length'],
    [{ reason: 'line\nbreak' }, 'reason-control'], [{ reason: 'tab\there' }, 'reason-control'],
    [{ reason: ' fixed' }, 'reason-spaces'], [{ reason: 'fixed ' }, 'reason-spaces'],
  ];
  for (const [change, problem] of cases) assert.equal(checkReplayInput({ ...ok, ...change }), problem, JSON.stringify(change));
});

// ==================== C REVIEW REGRESSIONS ====================

test('givenDeeplyNestedData_whenChecked_thenNotSimulatedInsteadOfOverflowingTheStack', () => {
  // Review finding 1: 8,000 levels inside the 16 KiB bound overflowed the call stack; the API
  // refuses deep nesting (its JSON reader's limit), so the simulator runs only shallow data.
  const nested = (depth: number) => `{"a":${'['.repeat(depth)}${']'.repeat(depth)}}`;
  assert.deepEqual(checkEventInput({ ...valid, data: nested(8000) }), { verdict: 'not-simulated', reason: 'nesting' });
  assert.deepEqual(checkEventInput({ ...valid, data: nested(illustrative.playgroundMaxNesting) }), { verdict: 'not-simulated', reason: 'nesting' });
  assert.equal(checkEventInput({ ...valid, data: nested(illustrative.playgroundMaxNesting - 1) }).verdict, 'simulated');
});

test('givenAReplayReasonOfAstralCharacters_whenChecked_thenCountedInCodePointsAsTheApiCounts', () => {
  // Review finding 5: ReplayRequest counts code points.
  const ok = { idempotencyKey: 'replay-a-1', reason: '😀'.repeat(policy.replay.reasonMaxLength) };
  assert.equal(checkReplayInput(ok), null);
  assert.equal(checkReplayInput({ ...ok, reason: '😀'.repeat(policy.replay.reasonMaxLength + 1) }), 'reason-length');
});

test('givenReplayReasonsTheApiTreatsOtherwise_whenChecked_thenRefusedOrNotSimulatedAsTheApiStripsJavaWhiteSpace', () => {
  // Review findings 8 and 9: a lone surrogate is refused; C1 controls are refused; the API strips
  // Java white space (not a no-break space) before it checks for control characters.
  const ok = { idempotencyKey: 'replay-a-1', reason: 'fixed' };
  assert.equal(checkReplayInput({ ...ok, reason: 'fix\ud800ed' }), 'reason-surrogate');
  assert.equal(checkReplayInput({ ...ok, reason: 'fix\u0085ed' }), 'reason-control');
  assert.equal(checkReplayInput({ ...ok, reason: '\tfixed' }), 'reason-spaces');
  assert.equal(checkReplayInput({ ...ok, reason: ' fixed' }), 'reason-spaces');
  // A no-break space is no Java white space: the API keeps it, as the engine does.
  assert.equal(checkReplayInput({ ...ok, reason: '\u00a0fixed' }), null);
  assert.equal(checkReplayInput({ ...ok, reason: ' \t ' }), 'reason-blank');
});

test('givenACycleThatEnded_whenInspected_thenNoScheduledRetryIsLeft', () => {
  // Review finding 9: a delivered or dead-lettered cycle shows no next attempt.
  for (const id of ['exhausted', 'retry', 'horizon']) {
    const events = run({ preset: preset(id) });
    for (const delivery of finalState(events).deliveries) for (const cycle of delivery.cycles) assert.equal(cycle.retry, undefined, id);
  }
});
