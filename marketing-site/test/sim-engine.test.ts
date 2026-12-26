// The simulation engine (plan 10.1 and 10.4): unit tests of the ported retry rule and the
// classification, scenario tests of the documented behaviours, and property tests over many seeds.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { canonicalJson, classify, EventDataRefusal, nextAttemptAt, simulate, type EventOf, type Response, type Scenario, type SimEvent } from '../src/sim/engine.ts';
import { illustrative } from '../src/sim/illustrative.ts';
import { policy } from '../src/sim/policy.ts';
import { sfc32 } from '../src/sim/random.ts';
import { heroScenario, heroSeed } from '../src/sim/scenarios.ts';

const SEEDS = Array.from({ length: 400 }, (_, index) => index * 7919 + 1);
const order = { eventType: 'order.created', data: '{"orderId":"ord_1"}' };

function only<K extends SimEvent['kind']>(events: SimEvent[], kind: K): EventOf<K>[] {
  return events.filter((event): event is EventOf<K> => event.kind === kind);
}

function oneEndpoint(responses: Response[], extra: Partial<Scenario> = {}): Scenario {
  return { endpoints: [{ id: 'A', responses }], submissions: [{ at: 0, idempotencyKey: 'k1', ...order }], ...extra };
}

const always503: Response[] = [{ kind: 'status', status: 503 }];

// ==================== RETRY RULE (RetryScheduler parity) ====================

test('givenAnySeed_whenDrawingDelay_thenWithinHalfToOneAndHalfStep', () => {
  for (const seed of SEEDS) {
    const random = sfc32(seed);
    policy.retry.scheduleSeconds.forEach((step, index) => {
      const next = nextAttemptAt(index + 1, undefined, 0, 10 * policy.retry.cycleHorizonSeconds, random)!;
      assert.ok(Number.isInteger(next.drawnSeconds));
      assert.ok(next.drawnSeconds >= Math.floor(step / 2) && next.drawnSeconds <= step + Math.floor(step / 2), `${step}: ${next.drawnSeconds}`);
      assert.equal(next.at, next.drawnSeconds);
    });
  }
});

test('givenRetryBeyondTheSchedule_whenDrawingDelay_thenTheLastStepRepeats', () => {
  const last = policy.retry.scheduleSeconds.at(-1)!;
  const next = nextAttemptAt(policy.retry.scheduleSeconds.length + 3, undefined, 0, 1e9, sfc32(1))!;
  assert.equal(next.stepSeconds, last);
});

test('givenRetryAfterLongerThanTheDraw_whenDrawingDelay_thenRetryAfterRaisesIt', () => {
  const next = nextAttemptAt(1, 120, 0, 1e9, sfc32(1))!;
  assert.equal(next.at, 120);
  assert.equal(next.raisedByRetryAfter, true);
});

test('givenRetryAfterAboveTheMaximum_whenDrawingDelay_thenItCountsAsTheMaximum', () => {
  const next = nextAttemptAt(1, policy.retry.maxRetryAfterSeconds * 5, 0, 1e9, sfc32(1))!;
  assert.equal(next.at, policy.retry.maxRetryAfterSeconds);
});

test('givenRetryAfterShorterThanTheDraw_whenDrawingDelay_thenTheDrawStands', () => {
  const next = nextAttemptAt(2, 1, 0, 1e9, sfc32(3))!;
  assert.equal(next.raisedByRetryAfter, false);
  assert.equal(next.at, next.drawnSeconds);
});

test('givenDelayCrossingTheDeadline_whenDrawingDelay_thenClampedToDeadlineMinusMargin', () => {
  const deadline = 1000;
  const next = nextAttemptAt(7, undefined, 900, deadline, sfc32(1))!;
  assert.equal(next.at, deadline - policy.retry.deadlineMarginSeconds);
  assert.equal(next.clampedToDeadline, true);
});

test('givenMarginAlreadyReached_whenDrawingDelay_thenNoRetryFits', () => {
  assert.equal(nextAttemptAt(1, undefined, 40, 100, sfc32(1)), null);
});

test('givenNonPositiveAttemptNumber_whenDrawingDelay_thenRejected', () => {
  assert.throws(() => nextAttemptAt(0, undefined, 0, 100, sfc32(1)), /positive/);
});

// ==================== CLASSIFICATION (DeliveryErrorCode) ====================

const CASES: [Response, string, string | undefined][] = [
  [{ kind: 'status', status: 200 }, 'SUCCEEDED', undefined],
  [{ kind: 'status', status: 204 }, 'SUCCEEDED', undefined],
  [{ kind: 'status', status: 301 }, 'PERMANENT_FAILURE', 'HTTP_3XX'],
  [{ kind: 'status', status: 400 }, 'PERMANENT_FAILURE', 'HTTP_4XX'],
  [{ kind: 'status', status: 410 }, 'PERMANENT_FAILURE', 'HTTP_4XX'],
  [{ kind: 'status', status: 408 }, 'RETRYABLE_FAILURE', 'HTTP_408'],
  [{ kind: 'status', status: 429 }, 'RETRYABLE_FAILURE', 'HTTP_429'],
  [{ kind: 'status', status: 500 }, 'RETRYABLE_FAILURE', 'HTTP_5XX'],
  [{ kind: 'status', status: 503 }, 'RETRYABLE_FAILURE', 'HTTP_5XX'],
  [{ kind: 'timeout' }, 'RETRYABLE_FAILURE', 'TIMEOUT'],
  [{ kind: 'too-slow' }, 'RETRYABLE_FAILURE', 'TOTAL_DEADLINE_EXCEEDED'],
  [{ kind: 'lost' }, 'RETRYABLE_FAILURE', 'TRANSPORT_FAILURE'],
];

for (const [response, outcome, code] of CASES) {
  const name = response.kind === 'status' ? `Status${response.status}` : response.kind.replace(/-(\w)/g, (_, letter: string) => letter.toUpperCase());
  test(`givenAnswer${name[0]!.toUpperCase()}${name.slice(1)}_whenClassified_thenOutcomeAndCodeAsTheContract`, () => {
    const result = classify(response);
    assert.equal(result.outcome, outcome);
    assert.equal(result.errorCode, code);
    if (code !== undefined) assert.equal(policy.errorCodes[code], outcome === 'RETRYABLE_FAILURE' ? 'yes' : 'no');
  });
}

test('givenTimeoutAndSlowAnswer_whenClassified_thenDurationsAreTheContractTimeouts', () => {
  assert.equal(classify({ kind: 'timeout' }).durationMs, policy.transport.responseTimeoutSeconds * 1000);
  assert.equal(classify({ kind: 'too-slow' }).durationMs, policy.transport.totalTimeoutSeconds * 1000);
});

test('givenRetryAfterOnAPermanentFailure_whenClassified_thenIgnored', () => {
  assert.equal(classify({ kind: 'status', status: 410, retryAfterSeconds: 60 }).retryAfterSeconds, undefined);
});

// ==================== SCENARIOS ====================

test('givenSameSeed_whenSimulatedTwice_thenIdenticalEvents', () => {
  assert.deepEqual(simulate({ seed: 42, scenario: heroScenario }), simulate({ seed: 42, scenario: heroScenario }));
});

test('givenAnySeed_whenSimulatingAlways503_thenEightAttemptsAndLastWithinHorizonMinusMargin', () => {
  for (const seed of SEEDS) {
    const events = simulate({ seed, scenario: oneEndpoint(always503) });
    const starts = only(events, 'attempt-started');
    assert.equal(starts.length, policy.retry.maxAttempts);
    const created = only(events, 'delivery-created')[0]!;
    const cycleStart = created.t;
    assert.ok(starts.at(-1)!.t <= cycleStart + policy.retry.cycleHorizonSeconds - policy.retry.deadlineMarginSeconds + illustrative.pickupSeconds);
    for (const scheduled of only(events, 'retry-scheduled')) {
      assert.ok(scheduled.nextAttemptAt <= created.deadline - policy.retry.deadlineMarginSeconds);
    }
    assert.deepEqual(only(events, 'dead-lettered').map((event) => event.reason), ['RETRY_EXHAUSTED']);
  }
});

test('givenScenarioS2_whenPlayed_thenEightAttemptsWithin24SimulatedHours', () => {
  const events = simulate({ seed: heroSeed, scenario: oneEndpoint(always503) });
  const starts = only(events, 'attempt-started');
  assert.equal(starts.length, 8);
  assert.ok(starts.at(-1)!.t - starts[0]!.t < 24 * 3600);
});

test('givenRetryAfter429_whenSimulated_thenNextAttemptNotBeforeRequestedTimeWithinOneHourAndCycleDeadline', () => {
  for (const seed of SEEDS.slice(0, 100)) {
    for (const retryAfter of [120, policy.retry.maxRetryAfterSeconds * 2]) {
      const events = simulate({ seed, scenario: oneEndpoint([{ kind: 'status', status: 429, retryAfterSeconds: retryAfter }, { kind: 'status', status: 200 }]) });
      const failed = only(events, 'attempt-finished')[0]!;
      const second = only(events, 'attempt-started')[1]!;
      const honoured = Math.min(retryAfter, policy.retry.maxRetryAfterSeconds);
      assert.equal(failed.errorCode, 'HTTP_429');
      assert.ok(second.t >= failed.t + honoured, `${seed}: ${second.t - failed.t} < ${honoured}`);
      assert.ok(second.t < only(events, 'delivery-created')[0]!.deadline);
      if (retryAfter > policy.retry.maxRetryAfterSeconds) {
        const scheduled = only(events, 'retry-scheduled')[0]!;
        assert.equal(scheduled.nextAttemptAt - failed.t, Math.max(scheduled.drawnSeconds, policy.retry.maxRetryAfterSeconds));
      }
      assert.equal(only(events, 'delivered').length, 1);
    }
  }
});

test('givenSameKeySameBody_whenSentTwice_thenReplayedFlagAndNoNewEvent', () => {
  const events = simulate({ seed: 1, scenario: { endpoints: [{ id: 'A', responses: [{ kind: 'status', status: 200 }] }],
    submissions: [{ at: 0, idempotencyKey: 'k1', ...order }, { at: 30, idempotencyKey: 'k1', ...order }] } });
  const accepted = only(events, 'accepted');
  assert.deepEqual(accepted.map((event) => event.replayed), [false, true]);
  assert.equal(accepted[0]!.eventId, accepted[1]!.eventId);
  assert.equal(only(events, 'committed').length, 1);
  assert.equal(only(events, 'fanned-out').length, 1);
  assert.equal(only(events, 'delivery-created').length, 1);
});

test('givenSameKeyOtherBody_whenSent_thenConflict', () => {
  const events = simulate({ seed: 1, scenario: { endpoints: [{ id: 'A', responses: [{ kind: 'status', status: 200 }] }],
    submissions: [{ at: 0, idempotencyKey: 'k1', ...order }, { at: 30, idempotencyKey: 'k1', eventType: 'order.created', data: '{"orderId":"ord_2"}' }] } });
  assert.deepEqual(only(events, 'conflict').map((event) => event.status), [409]);
  assert.equal(only(events, 'committed').length, 1);
});

test('givenRepeatAfterTheIdempotencyWindow_whenSimulated_thenRefusedAsNotSimulated', () => {
  assert.throws(() => simulate({ seed: 1, scenario: { endpoints: [], submissions: [{ at: 0, idempotencyKey: 'k1', ...order },
    { at: policy.ingest.idempotencyWindowSeconds + 60, idempotencyKey: 'k1', ...order }] } }), /not simulated/);
});

test('givenMixedPreset_whenSimulated_thenEachEndpointHasItsOwnDelivery', () => {
  const events = simulate({ seed: heroSeed, scenario: heroScenario });
  const created = only(events, 'delivery-created');
  assert.deepEqual(created.map((event) => event.endpoint).sort(), ['A', 'B', 'C']);
  assert.equal(new Set(created.map((event) => event.webhookId)).size, 3);
});

test('givenLostTwoHundred_whenSimulating_thenDuplicateCarriesSameWebhookId', () => {
  const events = simulate({ seed: 5, scenario: oneEndpoint([{ kind: 'lost' }, { kind: 'status', status: 200 }]) });
  const finished = only(events, 'attempt-finished');
  assert.equal(finished[0]!.errorCode, 'TRANSPORT_FAILURE');
  assert.equal(finished[0]!.duplicate, false);
  assert.equal(finished[1]!.duplicate, true);
  assert.equal(finished[0]!.webhookId, finished[1]!.webhookId);
  assert.equal(only(events, 'delivered').length, 1);
});

test('givenPermanent410_whenSimulated_thenDeadLetteredAtOnceWithHttp4xx', () => {
  const events = simulate({ seed: 5, scenario: oneEndpoint([{ kind: 'status', status: 410 }]) });
  assert.equal(only(events, 'attempt-started').length, 1);
  assert.deepEqual(only(events, 'dead-lettered').map((event) => event.reason), ['HTTP_4XX']);
  assert.equal(only(events, 'retry-scheduled').length, 0);
});

test('givenRedirect_whenSimulated_thenDeadLetteredAtOnceWithHttp3xx', () => {
  const events = simulate({ seed: 5, scenario: oneEndpoint([{ kind: 'status', status: 301 }]) });
  assert.deepEqual(only(events, 'dead-lettered').map((event) => event.reason), ['HTTP_3XX']);
});

test('givenScenarioS1_whenPlayed_thenReplayOpensNewCycleWithSameWebhookId', () => {
  const events = simulate({ seed: heroSeed, scenario: heroScenario });
  const cAttempts = only(events, 'attempt-started').filter((event) => event.endpoint === 'C');
  assert.deepEqual(cAttempts.map((event) => [event.attempt, event.cycle, event.cycleAttempt]), [[1, 0, 1], [2, 1, 1]]);
  assert.equal(cAttempts[0]!.webhookId, cAttempts[1]!.webhookId);
  const answered = only(events, 'replay-answered');
  assert.deepEqual(answered.map((event) => [event.status, event.cycle]), [[202, 1]]);
  assert.deepEqual(only(events, 'dead-lettered').map((event) => [event.endpoint, event.cycle, event.reason]), [['C', 0, 'HTTP_4XX']]);
  assert.deepEqual(only(events, 'delivered').map((event) => event.endpoint).sort(), ['A', 'B', 'C']);
});

test('givenScenarioS1_whenPlayed_thenEndpointBRetriesOnTheFirstTwoSteps', () => {
  const events = simulate({ seed: heroSeed, scenario: heroScenario });
  const b = only(events, 'attempt-finished').filter((event) => event.endpoint === 'B');
  assert.deepEqual(b.map((event) => event.errorCode ?? event.httpStatus), ['HTTP_5XX', 'TIMEOUT', 200]);
  assert.deepEqual(only(events, 'retry-scheduled').filter((event) => event.endpoint === 'B').map((event) => event.stepSeconds),
    policy.retry.scheduleSeconds.slice(0, 2));
});

test('givenReplayThatFailsAgain_whenSimulated_thenCycleOneEndsDeadLetteredToo', () => {
  const events = simulate({ seed: 9, scenario: oneEndpoint([{ kind: 'status', status: 410 }], {
    replays: [{ endpoint: 'A', afterDeadLetterSeconds: 60, idempotencyKey: 'r1', reason: 'try again' }] }) });
  assert.deepEqual(only(events, 'dead-lettered').map((event) => event.cycle), [0, 1]);
  assert.equal(only(events, 'delivered').length, 0);
});

test('givenReplayOfADeliveryThatIsNotDeadLettered_whenRequested_thenConflict', () => {
  const events = simulate({ seed: 9, scenario: oneEndpoint(always503, { replays: [{ endpoint: 'A', at: 30, idempotencyKey: 'r1', reason: 'too early' }] }) });
  const answer = only(events, 'replay-answered')[0]!;
  assert.equal(answer.status, 409);
  assert.equal(answer.refusal, 'not-dead-lettered');
  assert.equal(only(events, 'attempt-started').every((event) => event.cycle === 0), true);
});

test('givenReplayAfterThirtyDays_whenRequested_thenConflict', () => {
  const events = simulate({ seed: 9, scenario: oneEndpoint([{ kind: 'status', status: 410 }], {
    replays: [{ endpoint: 'A', at: policy.replay.windowSeconds + 3600, idempotencyKey: 'r1', reason: 'late' }] }) });
  assert.equal(only(events, 'replay-answered')[0]!.refusal, 'outside-window');
});

test('givenReplayOfUnknownEndpoint_whenRequested_thenNotFound', () => {
  const events = simulate({ seed: 9, scenario: oneEndpoint([{ kind: 'status', status: 410 }], {
    replays: [{ endpoint: 'Z', at: 30, idempotencyKey: 'r1', reason: 'nobody' }] }) });
  assert.equal(only(events, 'replay-answered')[0]!.status, 404);
});

test('givenSameReplayKeyAndReason_whenRepeated_thenOkWithTheSameCycle', () => {
  const events = simulate({ seed: 9, scenario: oneEndpoint([{ kind: 'status', status: 410 }, { kind: 'status', status: 200 }], {
    replays: [{ endpoint: 'A', at: 30, idempotencyKey: 'r1', reason: 'fixed' }, { endpoint: 'A', at: 40, idempotencyKey: 'r1', reason: 'fixed' }] }) });
  assert.deepEqual(only(events, 'replay-answered').map((event) => [event.status, event.cycle]), [[202, 1], [200, 1]]);
  assert.equal(only(events, 'attempt-started').filter((event) => event.cycle === 1).length, 1);
});

test('givenSameReplayKeyOtherReason_whenRepeated_thenConflict', () => {
  const events = simulate({ seed: 9, scenario: oneEndpoint([{ kind: 'status', status: 410 }, { kind: 'status', status: 200 }], {
    replays: [{ endpoint: 'A', at: 30, idempotencyKey: 'r1', reason: 'fixed' }, { endpoint: 'A', at: 40, idempotencyKey: 'r1', reason: 'other' }] }) });
  assert.deepEqual(only(events, 'replay-answered').map((event) => [event.status, event.refusal]), [[202, undefined], [409, 'reason-conflict']]);
});

test('givenMoreReplaysThanTheQuota_whenRequestedInOneWindow_thenTooManyRequests', () => {
  const requests = Array.from({ length: policy.replay.quotaRequests + 1 }, (_, index) => ({ endpoint: 'A', at: 1 + index * 0.01, idempotencyKey: 'r1', reason: 'fixed' }));
  const events = simulate({ seed: 9, scenario: oneEndpoint([{ kind: 'status', status: 410 }, { kind: 'status', status: 503 }], { replays: requests }) });
  const statuses = only(events, 'replay-answered').map((event) => event.status);
  assert.equal(statuses.at(-1), 429);
  assert.equal(statuses.filter((status) => status === 429).length, 1);
});

test('givenReplay_whenAccepted_thenDeadlineIsTheReplayHorizonCappedAtThirtyDays', () => {
  const late = policy.replay.windowSeconds - 3600;
  const events = simulate({ seed: 9, scenario: oneEndpoint([{ kind: 'status', status: 410 }, ...always503], {
    replays: [{ endpoint: 'A', at: late, idempotencyKey: 'r1', reason: 'fixed' }] }) });
  const answer = only(events, 'replay-answered')[0]!;
  const acceptedAt = only(events, 'committed')[0]!.t;
  assert.equal(answer.deadline, acceptedAt + policy.replay.windowSeconds);
  for (const start of only(events, 'attempt-started').filter((event) => event.cycle === 1)) assert.ok(start.t < answer.deadline!);
  const last = only(events, 'dead-lettered').at(-1)!;
  assert.equal(last.cycle, 1);
  // Review M2: the cycle ends because no retry fits before the capped deadline.
  assert.equal(last.reason, 'RETRY_HORIZON_EXPIRED');
});

test('givenOverlongReplayReason_whenSimulated_thenRejectedAsInvalidScenario', () => {
  assert.throws(() => simulate({ seed: 1, scenario: oneEndpoint([{ kind: 'status', status: 410 }], {
    replays: [{ endpoint: 'A', at: 30, idempotencyKey: 'r1', reason: 'x'.repeat(policy.replay.reasonMaxLength + 1) }] }) }), /reason/);
});

test('givenTwoSeeds_whenS1Rendered_thenOutcomeOrderAcrossLanesDiffers', () => {
  const firstOutcomes = (seed: number) => only(simulate({ seed, scenario: heroScenario }), 'attempt-finished')
    .filter((event) => event.cycle === 0 && event.attempt === 1).map((event) => event.endpoint).join('');
  const orders = new Set(SEEDS.slice(0, 40).map(firstOutcomes));
  assert.ok(orders.size >= 2, [...orders].join(' '));
});

// ==================== REVIEW REGRESSIONS (checkpoint review H1 to H5, M2) ====================

const deadThenReplays = (replays: { at: number; idempotencyKey: string; reason: string }[]): Scenario =>
  oneEndpoint([{ kind: 'status', status: 410 }, { kind: 'status', status: 200 }], { replays: replays.map((replay) => ({ endpoint: 'A', ...replay })) });

test('givenRequestsAcrossAnAlignedMinute_whenOverQuota_thenTooManyRequests', () => {
  // H1: the backend opens a window at the first request (window_end = now + 60 s), not on a
  // minute boundary, and refuses the eleventh request inside it with a Retry-After to its end.
  // The first request at a fractional time, so the seconds to the window's end are not whole (re-review N6).
  const requests = Array.from({ length: policy.replay.quotaRequests }, (_, index) => ({ at: 59.5 + index * 0.01, idempotencyKey: 'r1', reason: 'fixed' }));
  const events = simulate({ seed: 3, scenario: deadThenReplays([...requests, { at: 61, idempotencyKey: 'r1', reason: 'fixed' }]) });
  const answers = only(events, 'replay-answered');
  assert.deepEqual(answers.slice(0, policy.replay.quotaRequests).map((event) => event.status), [202, ...Array(policy.replay.quotaRequests - 1).fill(200)]);
  assert.equal(answers.at(-1)!.status, 429);
  assert.equal(answers.at(-1)!.retryAfterSeconds, 59);
  assert.equal(answers.at(-1)!.retryAfterSeconds, Math.ceil(59.5 + policy.replay.quotaWindowSeconds - 61));
});

test('givenWindowExpired_whenReplayRequestedAgain_thenANewWindowOpensAtThatRequest', () => {
  const requests = Array.from({ length: policy.replay.quotaRequests }, (_, index) => ({ at: 10 + index * 0.01, idempotencyKey: 'r1', reason: 'fixed' }));
  const late = 10 + policy.replay.quotaWindowSeconds;
  const events = simulate({ seed: 3, scenario: deadThenReplays([...requests, { at: late, idempotencyKey: 'r1', reason: 'fixed' }, { at: late + 1, idempotencyKey: 'r1', reason: 'fixed' }]) });
  assert.deepEqual(only(events, 'replay-answered').slice(-2).map((event) => event.status), [200, 200]);
});

test('givenReplayAtExactlyThirtyDays_whenRequested_thenConflict', () => {
  // H2: the capped deadline min(now + 24 h, accepted + 30 d) must lie after now.
  const acceptedAt = only(simulate({ seed: 9, scenario: oneEndpoint([{ kind: 'status', status: 410 }]) }), 'committed')[0]!.t;
  const events = simulate({ seed: 9, scenario: deadThenReplays([{ at: acceptedAt + policy.replay.windowSeconds, idempotencyKey: 'r1', reason: 'late' }]) });
  const answer = only(events, 'replay-answered')[0]!;
  assert.equal(answer.status, 409);
  assert.equal(answer.refusal, 'outside-window');
});

test('givenReplayJustBeforeTheThirtyDayCap_whenTheAttemptWouldStartAfterIt_thenDeadLetteredWithHorizonExpired', () => {
  // H3: an attempt never starts at or after its cycle deadline; the delivery is dead-lettered.
  let fenced = 0;
  for (const seed of SEEDS.slice(0, 50)) {
    const acceptedAt = only(simulate({ seed, scenario: oneEndpoint([{ kind: 'status', status: 410 }]) }), 'committed')[0]!.t;
    const events = simulate({ seed, scenario: deadThenReplays([{ at: acceptedAt + policy.replay.windowSeconds - 0.001, idempotencyKey: 'r1', reason: 'late' }]) });
    const answer = only(events, 'replay-answered')[0]!;
    assert.equal(answer.status, 202);
    for (const start of only(events, 'attempt-started').filter((event) => event.cycle === 1)) assert.ok(start.t < answer.deadline!);
    const ends = only(events, 'dead-lettered').filter((event) => event.cycle === 1);
    if (ends.length > 0) {
      fenced += 1;
      assert.deepEqual(ends.map((event) => event.reason), ['RETRY_HORIZON_EXPIRED']);
    }
  }
  assert.ok(fenced > 40, `${fenced} of 50 fenced`);
});

test('givenNoDeadlineMargin_whenSimulatingAnySeed_thenNoAttemptStartsAtOrAfterTheDeadline', () => {
  // H3: the backend allows deadline-margin 0, where a retry can be due exactly at the deadline.
  const noMargin = { ...policy, retry: { ...policy.retry, deadlineMarginSeconds: 0 } };
  for (const seed of SEEDS.slice(0, 300)) {
    const events = simulate({ seed, scenario: oneEndpoint(always503), policy: noMargin });
    const deadline = only(events, 'delivery-created')[0]!.deadline;
    for (const start of only(events, 'attempt-started')) assert.ok(start.t < deadline, `${seed}: ${start.t} >= ${deadline}`);
    const reason = only(events, 'dead-lettered')[0]!.reason;
    assert.ok(reason === 'RETRY_EXHAUSTED' || reason === 'RETRY_HORIZON_EXPIRED');
  }
});

test('givenOddStep_whenDrawingDelay_thenTheBoundsOfTheBackendIntegerDivision', () => {
  // H4: RetryScheduler draws nextLong(step / 2, step + step / 2 + 1) in whole seconds.
  const odd = { ...policy, retry: { ...policy.retry, scheduleSeconds: [11, 7] } };
  const draws = new Set<number>();
  const second = new Set<number>();
  for (const seed of SEEDS) {
    draws.add(nextAttemptAt(1, undefined, 0, 1e9, sfc32(seed), odd)!.drawnSeconds);
    second.add(nextAttemptAt(2, undefined, 0, 1e9, sfc32(seed), odd)!.drawnSeconds);
  }
  assert.equal(Math.min(...draws), 5);
  assert.equal(Math.max(...draws), 16);
  assert.equal(Math.min(...second), 3);
  assert.equal(Math.max(...second), 10);
});

test('givenSameKeySameJsonOtherWhitespaceOrKeyOrder_whenSent_thenReplayed', () => {
  // H5: the fingerprint is event type + canonical JSON (keys sorted recursively, no whitespace).
  const repeats = ['{ "orderId": "ord_1" }', '{"orderId":"ord_1"}\n', '{"b":{"y":1,"x":[2,{"q":1,"p":0}]},"a":"1"}'];
  const firsts = ['{"orderId":"ord_1"}', '{"orderId":"ord_1"}', '{"a":"1","b":{"x":[2,{"p":0,"q":1}],"y":1}}'];
  repeats.forEach((repeat, index) => {
    const events = simulate({ seed: 1, scenario: { endpoints: [], submissions: [
      { at: 0, idempotencyKey: 'k1', eventType: 'order.created', data: firsts[index]! },
      { at: 30, idempotencyKey: 'k1', eventType: 'order.created', data: repeat }] } });
    assert.deepEqual(only(events, 'accepted').map((event) => event.replayed), [false, true], repeat);
    assert.equal(only(events, 'conflict').length, 0);
  });
});

test('givenSameKeyOtherEventTypeOrArrayOrder_whenSent_thenConflict', () => {
  for (const [first, repeat] of [[['order.created', '{"a":[1,2]}'], ['order.created', '{"a":[2,1]}']], [['order.created', '{}'], ['order.paid', '{}']]] as const) {
    const events = simulate({ seed: 1, scenario: { endpoints: [], submissions: [
      { at: 0, idempotencyKey: 'k1', eventType: first[0], data: first[1] }, { at: 30, idempotencyKey: 'k1', eventType: repeat[0], data: repeat[1] }] } });
    assert.equal(only(events, 'conflict').length, 1);
  }
});

test('givenInvalidJsonData_whenSubmitted_thenRejectedAsInvalidScenario', () => {
  assert.throws(() => simulate({ seed: 1, scenario: { endpoints: [], submissions: [{ at: 0, eventType: 'order.created', data: '{"a":' }] } }), /JSON/);
});

for (const status of [503, 408]) {
  test(`givenRetryAfterOn${status}_whenSimulated_thenNextAttemptNotBeforeRequestedTime`, () => {
    // M2: Retry-After counts on every retried response, not only on 429.
    for (const seed of SEEDS.slice(0, 50)) {
      const events = simulate({ seed, scenario: oneEndpoint([{ kind: 'status', status, retryAfterSeconds: 120 }, { kind: 'status', status: 200 }]) });
      const failed = only(events, 'attempt-finished')[0]!;
      assert.ok(only(events, 'attempt-started')[1]!.t >= failed.t + 120);
      assert.equal(only(events, 'retry-scheduled')[0]!.raisedByRetryAfter, true);
    }
  });
}

// ==================== REVIEW LOWS (L1, L4) ====================

test('givenTimeoutThenSuccess_whenSimulated_thenTheRetryIsFlaggedAsPossiblyADuplicate', () => {
  // L1: after a timeout the receiver may have done the work (at least once): the next request may be a duplicate.
  const events = simulate({ seed: 5, scenario: oneEndpoint([{ kind: 'timeout' }, { kind: 'status', status: 200 }]) });
  const finished = only(events, 'attempt-finished');
  assert.deepEqual(finished.map((event) => [event.duplicate, event.possibleDuplicate]), [[false, false], [false, true]]);
});

test('givenTwoEventsToOneEndpoint_whenReplayNamesNoSubmission_thenRejectedAsAmbiguous', () => {
  // L4: a replay is of one delivery; with two events the scenario must say which.
  const two: Scenario = { endpoints: [{ id: 'A', responses: [{ kind: 'status', status: 410 }] }],
    submissions: [{ at: 0, idempotencyKey: 'k1', ...order }, { at: 1, idempotencyKey: 'k2', eventType: 'order.created', data: '{"orderId":"ord_2"}' }] };
  assert.throws(() => simulate({ seed: 2, scenario: { ...two, replays: [{ endpoint: 'A', at: 30, idempotencyKey: 'r1', reason: 'fixed' }] } }), /ambiguous/);
  const events = simulate({ seed: 2, scenario: { ...two, replays: [{ endpoint: 'A', submission: 1, at: 30, idempotencyKey: 'r1', reason: 'fixed' }] } });
  const created = only(events, 'delivery-created');
  const second = created.find((event) => event.eventId === only(events, 'committed')[1]!.eventId)!;
  assert.equal(only(events, 'replay-answered')[0]!.deliveryId, second.deliveryId);
});

test('givenReplayAfterDeadLetterOfOneSubmission_whenTheOtherDeadLettersFirst_thenItWaitsForItsOwn', () => {
  const scenario: Scenario = { endpoints: [{ id: 'A', responses: [{ kind: 'status', status: 410 }] }],
    submissions: [{ at: 0, idempotencyKey: 'k1', ...order }, { at: 100, idempotencyKey: 'k2', eventType: 'order.created', data: '{"orderId":"ord_2"}' }],
    replays: [{ endpoint: 'A', submission: 1, afterDeadLetterSeconds: 5, idempotencyKey: 'r1', reason: 'fixed' }] };
  const events = simulate({ seed: 2, scenario });
  assert.ok(only(events, 'replay-requested')[0]!.t > 100);
});

// ==================== RE-REVIEW REGRESSIONS (N1, N5, N6) ====================

test('givenNumberSpellingsTheBackendNormalises_whenSubmitted_thenRefusedAsNotSimulated', () => {
  // N1: the backend reads numbers as exact decimals (1e2 is 1E+2, -0.0 is 0.0, -0 is 0); the engine
  // compares the text, so it refuses the spellings whose canonical form it cannot know.
  for (const data of ['{"a":1e2}', '{"a":1E+2}', '{"a":-0}', '{"a":-0.0}', '{"a":[-0.00]}', '{"a":1,"a":2}', '{"b":{"x":1,"x":1}}']) {
    assert.throws(() => simulate({ seed: 1, scenario: { endpoints: [], submissions: [{ at: 0, eventType: 'order.created', data }] } }), /not simulated/, data);
  }
  // Second re-review R1, R2: lone surrogates, NUL and numbers over 1,000 digits.
  for (const data of ['{"v":"\\ud800"}', '{"v":"\\udc00x"}', '{"\\ud800":1}', '{"v":"\\u0000"}', `{"v":${'9'.repeat(1001)}}`, `{"v":0.${'1'.repeat(1000)}}`]) {
    assert.throws(() => simulate({ seed: 1, scenario: { endpoints: [], submissions: [{ at: 0, eventType: 'order.created', data }] } }), /not simulated/, data);
  }
  for (const data of ['{"a":0}', '{"a":0.5}', '{"v":"\\ud83d\\ude00"}', `{"v":${'9'.repeat(1000)}}`, '{"a":-1.25,"b":-10}', '{"a":"1e2"}', '{"a":10.00}']) {
    assert.doesNotThrow(() => simulate({ seed: 1, scenario: { endpoints: [], submissions: [{ at: 0, eventType: 'order.created', data }] } }), data);
  }
});

test('givenTwoDeliveriesToOneEndpoint_whenAnUnnamedReplayWaitsForADeadLetter_thenRejectedAsAmbiguous', () => {
  // N5: an afterDeadLetterSeconds replay must name its submission when the endpoint has several deliveries.
  const scenario: Scenario = { endpoints: [{ id: 'A', responses: [{ kind: 'status', status: 410 }] }],
    submissions: [{ at: 0, idempotencyKey: 'k1', ...order }, { at: 1, idempotencyKey: 'k2', eventType: 'order.created', data: '{"orderId":"ord_2"}' }],
    replays: [{ endpoint: 'A', afterDeadLetterSeconds: 5, idempotencyKey: 'r1', reason: 'fixed' }] };
  assert.throws(() => simulate({ seed: 2, scenario }), /ambiguous/);
});

test('givenTimeoutThenLostThenSuccess_whenSimulated_thenAKnownDuplicateIsNeverAlsoAPossibleOne', () => {
  // N6: possibleDuplicate means "perhaps", so it is false once the receiver is known to have the work.
  const events = simulate({ seed: 5, scenario: oneEndpoint([{ kind: 'timeout' }, { kind: 'lost' }, { kind: 'status', status: 200 }]) });
  assert.deepEqual(only(events, 'attempt-finished').map((event) => [event.duplicate, event.possibleDuplicate]), [[false, false], [false, true], [true, false]]);
});

// ==================== PROPERTIES OVER SEEDS ====================

const PROPERTY_SCENARIOS: Record<string, Scenario> = {
  hero: heroScenario,
  always503: oneEndpoint(always503, { replays: [{ endpoint: 'A', afterDeadLetterSeconds: 3600, idempotencyKey: 'r1', reason: 'fixed' }] }),
  rateLimited: oneEndpoint([{ kind: 'status', status: 429, retryAfterSeconds: 7200 }, { kind: 'status', status: 429, retryAfterSeconds: 30 }, { kind: 'status', status: 200 }]),
  slow: oneEndpoint([{ kind: 'too-slow' }, { kind: 'timeout' }, { kind: 'lost' }, { kind: 'status', status: 200 }]),
  mixed: { endpoints: [{ id: 'A', responses: always503 }, { id: 'B', responses: [{ kind: 'status', status: 301 }] }, { id: 'C', responses: [{ kind: 'lost' }, { kind: 'status', status: 200 }] }],
    submissions: [{ at: 0, idempotencyKey: 'k1', ...order }, { at: 5, idempotencyKey: 'k1', ...order }, { at: 9, idempotencyKey: 'k1', eventType: 'order.created', data: '{}' }],
    replays: [{ endpoint: 'B', afterDeadLetterSeconds: 120, idempotencyKey: 'r1', reason: 'fixed' }, { endpoint: 'A', at: 20, idempotencyKey: 'r2', reason: 'early' }] },
};

for (const [name, scenario] of Object.entries(PROPERTY_SCENARIOS)) {
  test(`givenAnySeedOfScenario_${name}_whenSimulated_thenEveryContractPropertyHolds`, () => {
    for (const seed of SEEDS) {
      const events = simulate({ seed, scenario });
      const committedAt = new Map(only(events, 'committed').map((event) => [event.eventId, event.t]));
      // Time never runs backwards.
      events.forEach((event, index) => assert.ok(index === 0 || event.t >= events[index - 1]!.t));
      // A 202 for a new event only after its commit; no delivery without a committed event.
      for (const accepted of only(events, 'accepted')) assert.ok(committedAt.get(accepted.eventId)! <= accepted.t);
      for (const created of only(events, 'delivery-created')) assert.ok(committedAt.has(created.eventId) && committedAt.get(created.eventId)! < created.t);
      const byDelivery = new Map<string, SimEvent[]>();
      for (const event of events) {
        if ('deliveryId' in event && event.deliveryId !== null) {
          byDelivery.set(event.deliveryId, [...(byDelivery.get(event.deliveryId) ?? []), event]);
        }
      }
      for (const [, own] of byDelivery) {
        let status: string | null = null;
        let inFlight = false;
        let lastTimestamp = -Infinity;
        let cycleAttempts = 0;
        let deadline = Infinity;
        let lastEnd = -Infinity;
        const webhookIds = new Set<string>();
        for (const event of own) {
          if (event.kind === 'delivery-created') deadline = event.deadline;
          if (event.kind === 'transition') {
            // Every transition is legal per the contract's state machine.
            assert.equal(event.from, status);
            if (event.from !== null) assert.ok(policy.statuses[event.from]!.includes(event.to), `${event.from} -> ${event.to}`);
            else assert.equal(event.to, 'PENDING');
            status = event.to;
          }
          if (event.kind === 'replay-answered' && event.status === 202) {
            // A replay is accepted only from DEAD_LETTERED.
            assert.equal(status, 'DEAD_LETTERED');
            cycleAttempts = 0;
            deadline = event.deadline!;
          }
          if (event.kind === 'attempt-started') {
            // Never two attempts of one delivery in flight; every attempt signed afresh.
            assert.equal(inFlight, false);
            assert.ok(event.t >= lastEnd);
            assert.ok(event.webhookTimestamp >= lastTimestamp);
            assert.ok(event.t < deadline, 'an attempt starts before its cycle deadline');
            inFlight = true;
            lastTimestamp = event.webhookTimestamp;
            cycleAttempts += 1;
            assert.ok(cycleAttempts <= policy.retry.maxAttempts);
            assert.equal(event.cycleAttempt, cycleAttempts);
            webhookIds.add(event.webhookId);
          }
          if (event.kind === 'attempt-finished') {
            assert.ok(!(event.duplicate && event.possibleDuplicate), 'a known duplicate is not a possible one');
            inFlight = false;
            lastEnd = event.t;
          }
          if (event.kind === 'retry-scheduled') {
            assert.ok(event.nextAttemptAt <= deadline - policy.retry.deadlineMarginSeconds);
            if (!event.raisedByRetryAfter && !event.clampedToDeadline) {
              const step = event.stepSeconds;
              const delay = event.nextAttemptAt - event.t;
              assert.ok(delay >= Math.floor(step / 2) - 1e-9 && delay <= step + Math.floor(step / 2) + 1e-9, `${step}: ${delay}`);
            }
          }
        }
        // One webhook-id per delivery across all attempts and cycles.
        assert.ok(webhookIds.size <= 1);
        assert.ok(status === null || policy.terminalStatuses.includes(status), `ends in ${status}`);
      }
      // Attempt numbers continue across cycles.
      for (const [, own] of byDelivery) {
        const attempts = own.filter((event): event is EventOf<'attempt-started'> => event.kind === 'attempt-started').map((event) => event.attempt);
        assert.deepEqual(attempts, attempts.map((_, index) => index + 1));
      }
    }
  });
}

// ==================== PURITY ====================

test('givenEngineSources_whenScanned_thenNoClockRandomnessDomOrNetwork', () => {
  for (const file of ['engine.ts', 'random.ts', 'policy.ts', 'scenarios.ts', 'illustrative.ts']) {
    const source = readFileSync(new URL(`../src/sim/${file}`, import.meta.url), 'utf8').replace(/\/\/.*$/gm, '');
    for (const banned of [/\bDate\b/, /Math\.random/, /\bfetch\b/, /\bdocument\./, /\bwindow\./, /\bglobalThis\b/, /XMLHttpRequest/, /performance\.now/]) {
      assert.doesNotMatch(source, banned, `${file}: ${banned}`);
    }
  }
});

test('givenEngineSource_whenScanned_thenNoPolicyNumberIsTyped', () => {
  // The UUID layout (8-4-4-4-12 hex digits) is formatting, not policy.
  // Comments and error messages explain numbers; only code may not type one.
  const source = readFileSync(new URL('../src/sim/engine.ts', import.meta.url), 'utf8').replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/.*$/gm, '')
    .replace(/new Error\(`[^`]*`\)|new Error\('[^']*'\)/g, '')
    .replace(/function uuid[\s\S]*?\n\}\n/, '')
    // Milliseconds per second is a unit, defined once.
    .replace('const MS_PER_SECOND = 1000;', '');
  const policyNumbers = new Set([...policy.retry.scheduleSeconds, policy.retry.maxAttempts, policy.retry.cycleHorizonSeconds, policy.retry.maxRetryAfterSeconds,
    policy.retry.deadlineMarginSeconds, policy.transport.responseTimeoutSeconds, policy.transport.totalTimeoutSeconds, policy.ingest.idempotencyWindowSeconds,
    policy.replay.quotaRequests, policy.replay.quotaWindowSeconds, policy.replay.reasonMaxLength, policy.receiver.timestampToleranceSeconds,
    policy.ingest.maxNumberDigits, policy.ingest.maxDataBytes, policy.ingest.eventType.maxLength, 24, 30, 86400, 3600]);
  const literals = [...source.matchAll(/(?<![\w.])(\d+)(?![\w.])/g)].map((match) => Number(match[1]));
  // HTTP status classes are the classification itself, not policy (408 and 429 are named codes).
  const allowed = new Set([0, 1, 2, 3, 4, 12, 15, 16, 20, 32, 100, 200, 300, 400, 408, 429, 500, 599]);
  assert.deepEqual(literals.filter((value) => policyNumbers.has(value) && !allowed.has(value)), []);
});

// ==================== EVENT DATA REFUSALS (AUTHORISATION SECTION 11) ====================

function refusal(data: string, rules = policy): EventDataRefusal {
  try {
    canonicalJson(data, rules);
  } catch (error) {
    assert.ok(error instanceof EventDataRefusal, String(error));
    return error;
  }
  assert.fail(`${data} was accepted`);
}

test('givenLoneSurrogateInAMemberName_whenCanonicalised_thenRefusedBecauseTheBackendAnswers400', () => {
  // The backend's JSON reader refuses a broken surrogate pair in a property name (400).
  for (const data of ['{"\\ud800":1}', '{"a":{"\\udc00":true}}']) {
    const error = refusal(data);
    assert.equal(error.reason, 'surrogate-name', data);
    assert.match(error.message, /member name/);
    assert.match(error.message, /400/);
  }
});

test('givenLoneSurrogateInAStringValue_whenCanonicalised_thenRefusedBecauseTheFingerprintTurnsItIntoAQuestionMark', () => {
  // The backend accepts it, but its UTF-8 fingerprint replaces the unpaired surrogate with "?".
  for (const data of ['{"v":"\\ud800"}', '{"v":["\\udc00x"]}']) {
    const error = refusal(data);
    assert.equal(error.reason, 'surrogate-value', data);
    assert.match(error.message, /string value/);
    assert.match(error.message, /"\?"/);
    assert.doesNotMatch(error.message, /400/);
  }
});

test('givenEachRefusedInput_whenCanonicalised_thenTheRefusalNamesItsReason', () => {
  const cases: [string, EventDataRefusal['reason']][] = [
    ['{"a":', 'not-json'], ['{"a":1e2}', 'exponent'], ['{"a":-0.0}', 'negative-zero'], ['{"a":1,"a":2}', 'duplicate-name'],
    ['{"v":"\\u0000"}', 'nul'], ['{"\\u0000":1}', 'nul'], [`{"v":${'9'.repeat(1001)}}`, 'number-digits'],
  ];
  for (const [data, reason] of cases) assert.equal(refusal(data).reason, reason, data);
});

test('givenPolicyWithAnotherDigitLimit_whenCanonicalised_thenTheLimitComesFromThePolicy', () => {
  // The 1,000 is the contract's (createEvent's 400), not a number typed in the engine.
  const rules = { ...policy, ingest: { ...policy.ingest, maxNumberDigits: 5 } };
  assert.equal(canonicalJson('{"v":12345}', rules), '{"v":12345}');
  assert.equal(canonicalJson('{"v":-1.2345}', rules), '{"v":-1.2345}');
  assert.equal(refusal('{"v":123456}', rules).reason, 'number-digits');
  assert.match(refusal('{"v":1.23456}', rules).message, /over 5 digits/);
});

test('givenReplayOfAnEndpointWithDeliveriesOfSeveralEvents_whenUnnamed_thenTheRefusalExplainsWhy', () => {
  const scenario: Scenario = { endpoints: [{ id: 'A', responses: [{ kind: 'status', status: 410 }] }],
    submissions: [{ at: 0, idempotencyKey: 'k1', ...order }, { at: 1, idempotencyKey: 'k2', eventType: 'order.created', data: '{"orderId":"ord_2"}' }],
    replays: [{ endpoint: 'A', at: 100, idempotencyKey: 'r1', reason: 'fixed' }] };
  assert.throws(() => simulate({ seed: 1, scenario }), /deliveries of several events.*one delivery/);
});

test('givenBooleansAndNull_whenCanonicalised_thenKeptAsLiterals', () => {
  // Regression: the exponent refusal looked for an "e" in every literal, so true and false were refused.
  assert.equal(canonicalJson('{"b":false,"a":[true,null]}'), '{"a":[true,null],"b":false}');
  assert.doesNotThrow(() => simulate({ seed: 1, scenario: { endpoints: [], submissions: [{ at: 0, eventType: 'order.created', data: '{"paid":true,"void":false}' }] } }));
});

test('givenAnyRetry_whenScheduled_thenItReportsTheBoundsItWasDrawnFrom', () => {
  // The playground shows the range of the draw; it comes from the ported rule, not from the page.
  for (const seed of SEEDS.slice(0, 50)) {
    for (const event of only(simulate({ seed, scenario: oneEndpoint(always503) }), 'retry-scheduled')) {
      assert.equal(event.drawLowSeconds, Math.floor(event.stepSeconds / 2));
      assert.equal(event.drawHighSeconds, event.stepSeconds + Math.floor(event.stepSeconds / 2));
      assert.ok(event.drawnSeconds >= event.drawLowSeconds && event.drawnSeconds <= event.drawHighSeconds);
    }
  }
});
