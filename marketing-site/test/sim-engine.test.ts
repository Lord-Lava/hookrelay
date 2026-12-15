// The simulation engine (plan 10.1 and 10.4): unit tests of the ported retry rule and the
// classification, scenario tests of the documented behaviours, and property tests over many seeds.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { classify, nextAttemptAt, simulate, type EventOf, type Response, type Scenario, type SimEvent } from '../src/sim/engine.ts';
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
  assert.equal(only(events, 'dead-lettered').at(-1)!.cycle, 1);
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
  const source = readFileSync(new URL('../src/sim/engine.ts', import.meta.url), 'utf8').replace(/\/\/.*$/gm, '')
    .replace(/function uuid[\s\S]*?\n\}\n/, '');
  const policyNumbers = new Set([...policy.retry.scheduleSeconds, policy.retry.maxAttempts, policy.retry.cycleHorizonSeconds, policy.retry.maxRetryAfterSeconds,
    policy.retry.deadlineMarginSeconds, policy.transport.responseTimeoutSeconds, policy.transport.totalTimeoutSeconds, policy.ingest.idempotencyWindowSeconds,
    policy.replay.quotaRequests, policy.replay.quotaWindowSeconds, policy.replay.reasonMaxLength, policy.receiver.timestampToleranceSeconds, 24, 30, 86400, 3600]);
  const literals = [...source.matchAll(/(?<![\w.])(\d+)(?![\w.])/g)].map((match) => Number(match[1]));
  // HTTP status classes are the classification itself, not policy (408 and 429 are named codes).
  const allowed = new Set([0, 1, 2, 3, 4, 12, 15, 16, 20, 32, 100, 200, 300, 400, 408, 429, 500, 599, 1000]);
  assert.deepEqual(literals.filter((value) => policyNumbers.has(value) && !allowed.has(value)), []);
});
