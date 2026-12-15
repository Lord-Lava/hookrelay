// The delivery playground's model (authorisation section 11): its twelve scenarios, the answers a
// synthetic endpoint can give, the actions you take, and the step-by-step reading of a run. Pure
// TypeScript over the one engine (src/sim/engine.ts): no second delivery model, no policy number.
// A run is always the whole scenario simulated from the start with the scenario's seed, so the same
// scenario, answers and actions give the same run, and an action changes nothing before its moment.
import { simulate, type EndpointSpec, type EventOf, type ReplayRefusal, type ReplaySpec, type Response, type SimEvent, type Status, type Submission } from './engine.ts';
import { illustrative } from './illustrative.ts';
import { policy as defaultPolicy, type Policy } from './policy.ts';

/** The answers a synthetic endpoint gives, attempt by attempt; the last repeats. */
export const answerPatterns = {
  ok: [{ kind: 'status', status: 200 }],
  retryThenOk: [{ kind: 'status', status: 503 }, { kind: 'status', status: 200 }],
  failTwiceThenOk: [{ kind: 'status', status: 503 }, { kind: 'timeout' }, { kind: 'status', status: 200 }],
  lostThenOk: [{ kind: 'lost' }, { kind: 'status', status: 200 }],
  hoursThenOk: [{ kind: 'status', status: 503 }, { kind: 'status', status: 503 }, { kind: 'status', status: 503 }, { kind: 'status', status: 503 },
    { kind: 'status', status: 503 }, { kind: 'status', status: 200 }],
  always503: [{ kind: 'status', status: 503 }],
  always429: [{ kind: 'status', status: 429, retryAfterSeconds: 3600 }],
  gone: [{ kind: 'status', status: 410 }],
  goneThenOk: [{ kind: 'status', status: 410 }, { kind: 'status', status: 200 }],
  goneThen503: [{ kind: 'status', status: 410 }, { kind: 'status', status: 503 }],
  badRequest: [{ kind: 'status', status: 400 }],
  redirect: [{ kind: 'status', status: 301 }],
} as const satisfies Record<string, readonly Response[]>;

export type AnswerPattern = keyof typeof answerPatterns;

export const answerPatternIds = Object.keys(answerPatterns) as AnswerPattern[];

export interface PlaygroundEvent {
  eventType: string;
  /** Empty: no Idempotency-Key. */
  idempotencyKey: string;
  data: string;
}

export interface ScriptedReplay {
  endpoint: string;
  /** Requested this many seconds after the delivery's latest dead letter, or at this time. */
  afterDeadLetterSeconds?: number;
  at?: number;
  idempotencyKey: string;
  reason: string;
}

export interface Preset {
  id: string;
  seed: number;
  endpoints: readonly { id: string; answers: AnswerPattern }[];
  /** The events sent, at their times; the first at 0. */
  sends: readonly { at: number; event: PlaygroundEvent }[];
  /** Replays the scenario's story requests (always a request someone makes, never automatic). */
  replays?: readonly ScriptedReplay[];
}

const order = (orderId: string, amount: string): PlaygroundEvent => ({
  eventType: 'order.created', idempotencyKey: `order-${orderId.slice(4)}`, data: `{"orderId":"${orderId}","amount":"${amount}","currency":"EUR"}`,
});
const first = order('ord_1001', '10.00');
const fixed = 'receiver fixed';

/** The twelve scenarios, in the order of the page's list. Event data is synthetic. */
export const presets: readonly Preset[] = [
  { id: 'success', seed: 101, endpoints: [{ id: 'A', answers: 'ok' }], sends: [{ at: 0, event: first }] },
  { id: 'mixed', seed: 20261215, endpoints: [{ id: 'A', answers: 'ok' }, { id: 'B', answers: 'failTwiceThenOk' }, { id: 'C', answers: 'goneThenOk' }],
    sends: [{ at: 0, event: first }], replays: [{ endpoint: 'C', afterDeadLetterSeconds: illustrative.replayAfterSeconds, idempotencyKey: 'replay-c-1', reason: fixed }] },
  { id: 'persistent', seed: 303, endpoints: [{ id: 'A', answers: 'hoursThenOk' }], sends: [{ at: 0, event: first }] },
  { id: 'permanent', seed: 404, endpoints: [{ id: 'A', answers: 'badRequest' }, { id: 'B', answers: 'redirect' }], sends: [{ at: 0, event: first }] },
  { id: 'retry', seed: 505, endpoints: [{ id: 'A', answers: 'retryThenOk' }, { id: 'B', answers: 'lostThenOk' }], sends: [{ at: 0, event: first }] },
  { id: 'exhausted', seed: 606, endpoints: [{ id: 'A', answers: 'always503' }], sends: [{ at: 0, event: first }] },
  // With the default schedule a cycle uses its attempt budget before its 24 hours, so the horizon
  // ends a cycle when its deadline is nearer: a replay late in the replay window gets a cycle that
  // ends at the window's end (min(now + 24 h, accepted + 30 d)), and its retries run out of time.
  { id: 'horizon', seed: 707, endpoints: [{ id: 'A', answers: 'goneThen503' }], sends: [{ at: 0, event: first }],
    replays: [{ endpoint: 'A', at: defaultPolicy.replay.windowSeconds - illustrative.lateReplayLeadSeconds, idempotencyKey: 'replay-a-1', reason: fixed }] },
  { id: 'duplicate', seed: 808, endpoints: [{ id: 'A', answers: 'ok' }], sends: [{ at: 0, event: first }, { at: 30, event: first }] },
  { id: 'conflict', seed: 909, endpoints: [{ id: 'A', answers: 'ok' }],
    sends: [{ at: 0, event: first }, { at: 30, event: { ...first, data: '{"orderId":"ord_1001","amount":"12.00","currency":"EUR"}' } }] },
  { id: 'replay', seed: 1010, endpoints: [{ id: 'A', answers: 'goneThenOk' }], sends: [{ at: 0, event: first }],
    replays: [{ endpoint: 'A', afterDeadLetterSeconds: illustrative.replayAfterSeconds, idempotencyKey: 'replay-a-1', reason: fixed }] },
  { id: 'replay-fails', seed: 1111, endpoints: [{ id: 'A', answers: 'gone' }], sends: [{ at: 0, event: first }],
    replays: [{ endpoint: 'A', afterDeadLetterSeconds: illustrative.replayAfterSeconds, idempotencyKey: 'replay-a-1', reason: 'retry after deploy' }] },
  { id: 'refusals', seed: 1212, endpoints: [{ id: 'A', answers: 'ok' }, { id: 'B', answers: 'gone' }], sends: [{ at: 0, event: first }],
    replays: [
      // A was delivered: not dead-lettered (409).
      { endpoint: 'A', at: 60, idempotencyKey: 'replay-a-1', reason: fixed },
      // B was dead-lettered: a new cycle (202), which fails again.
      { endpoint: 'B', at: 61, idempotencyKey: 'replay-b-1', reason: fixed },
      // The same key and reason: the cycle the first request opened (200).
      { endpoint: 'B', at: 70, idempotencyKey: 'replay-b-1', reason: fixed },
      // The same key with another reason (409).
      { endpoint: 'B', at: 71, idempotencyKey: 'replay-b-1', reason: 'another reason' },
      // Repeats until the replay quota of the window is used (429 with Retry-After).
      ...Array.from({ length: defaultPolicy.replay.quotaRequests - 3 }, (_, index) => ({ endpoint: 'B', at: 72 + index, idempotencyKey: 'replay-b-1', reason: fixed })),
      // After the replay window (one cycle horizon later): refused (409), not 404, because the
      // event still exists: retention is off by default at v0.3.2, and even when it runs it keeps an
      // event while a replay audit row of it is younger than the audit age (90 days by default),
      // and B was replayed at 61 s. Replaying a delivery that was never replayed here could make
      // the true answer 404 once retention runs; keep this request on B.
      { endpoint: 'B', at: defaultPolicy.replay.windowSeconds + defaultPolicy.replay.cycleHorizonSeconds, idempotencyKey: 'replay-b-2', reason: fixed },
    ] },
];

/** What you do in the playground, at a moment of the run. */
export type Action =
  | { kind: 'send'; at: number; event: PlaygroundEvent }
  | { kind: 'replay'; at: number; endpoint: string; submission: number; idempotencyKey: string; reason: string };

export interface RunInput {
  preset: Preset;
  /** The answers of each endpoint, by id (the scenario's by default). */
  answers?: Readonly<Record<string, AnswerPattern>>;
  actions?: readonly Action[];
  policy?: Policy;
}

function submission(at: number, event: PlaygroundEvent): Submission {
  return { at, eventType: event.eventType, data: event.data, ...(event.idempotencyKey === '' ? {} : { idempotencyKey: event.idempotencyKey }) };
}

/** The events sent in a run, by submission number (the scenario's, then yours). */
export function sendsOf({ preset, actions = [] }: RunInput): PlaygroundEvent[] {
  return [...preset.sends.map((send) => send.event), ...actions.flatMap((action) => (action.kind === 'send' ? [action.event] : []))];
}

/** The run: the scenario with your answers and actions, simulated from the start. */
export function run({ preset, answers = {}, actions = [], policy }: RunInput): SimEvent[] {
  const endpoints: EndpointSpec[] = preset.endpoints.map((endpoint) => ({ id: endpoint.id, responses: answerPatterns[answers[endpoint.id] ?? endpoint.answers] }));
  const submissions = [...preset.sends.map((send) => submission(send.at, send.event))];
  const replays: ReplaySpec[] = (preset.replays ?? []).map((replay) => ({ ...replay, submission: 0 }));
  for (const action of actions) {
    if (action.kind === 'send') submissions.push(submission(action.at, action.event));
    else replays.push({ endpoint: action.endpoint, submission: action.submission, at: action.at, idempotencyKey: action.idempotencyKey, reason: action.reason });
  }
  return simulate({ seed: preset.seed, scenario: { endpoints, submissions, replays }, ...(policy === undefined ? {} : { policy }) });
}

// ==================== STEPS ====================

export type StepKind = 'sent' | 'committed' | 'accepted' | 'conflict' | 'fanned-out' | 'attempt' | 'replay';

/** One step of the step-by-step reading: the events from `from` to `to` (inclusive), at time `t`. */
export interface Step {
  kind: StepKind;
  t: number;
  from: number;
  to: number;
}

/**
 * The steps of a run. An attempt is one step with what follows it at the same moment (a retry
 * scheduled, delivered or dead-lettered); a replay request is one step with its answer and, when it
 * opens a cycle, the delivery becoming pending again.
 */
export function steps(events: readonly SimEvent[]): Step[] {
  const result: Step[] = [];
  for (let index = 0; index < events.length; index += 1) {
    const event = events[index]!;
    const kind: StepKind | null = event.kind === 'submitted' ? 'sent' : event.kind === 'committed' ? 'committed' : event.kind === 'accepted' ? 'accepted'
      : event.kind === 'conflict' ? 'conflict' : event.kind === 'fanned-out' ? 'fanned-out' : event.kind === 'attempt-finished' ? 'attempt'
        : event.kind === 'replay-requested' ? 'replay' : null;
    if (kind === null) continue;
    let to = index;
    if (kind === 'attempt' || kind === 'replay' || kind === 'fanned-out') {
      const delivery = 'deliveryId' in event ? event.deliveryId : null;
      while (to + 1 < events.length) {
        const next = events[to + 1]!;
        const follows = kind === 'fanned-out'
          ? next.kind === 'delivery-created' || (next.kind === 'transition' && next.from === null)
          : next.t === event.t && 'deliveryId' in next && next.deliveryId === delivery
            && ['retry-scheduled', 'delivered', 'dead-lettered', 'transition', 'replay-answered'].includes(next.kind);
        if (!follows) break;
        to += 1;
      }
    }
    result.push({ kind, t: event.t, from: index, to });
  }
  return result;
}

// ==================== STATE AT A STEP ====================

export interface AttemptView {
  attempt: number;
  cycle: number;
  cycleAttempt: number;
  startedAt: number;
  finishedAt?: number;
  outcome?: EventOf<'attempt-finished'>['outcome'];
  httpStatus?: number;
  errorCode?: string;
  durationMs?: number;
  duplicate?: boolean;
  possibleDuplicate?: boolean;
  retryAfterSeconds?: number;
}

export interface CycleView {
  cycle: number;
  deadline: number;
  attempts: AttemptView[];
  /** The scheduled retry, while one is due. */
  retry?: EventOf<'retry-scheduled'>;
  end?: { status: 'DELIVERED' } | { status: 'DEAD_LETTERED'; reason: string };
}

export interface DeliveryView {
  id: string;
  webhookId: string;
  endpoint: string;
  eventId: string;
  submission: number;
  status: Status;
  cycles: CycleView[];
}

export interface RequestView {
  submission: number;
  sentAt: number;
  idempotencyKey?: string;
  eventId?: string;
  committed: boolean;
  answer?: { status: 202; replayed: boolean } | { status: 409 };
}

export interface ReplayView {
  t: number;
  endpoint: string;
  deliveryId: string | null;
  idempotencyKey: string;
  reason: string;
  answer?: { status: 200 | 202 | 404 | 409 | 429; cycle?: number; refusal?: ReplayRefusal; retryAfterSeconds?: number };
}

export interface State {
  t: number;
  requests: RequestView[];
  deliveries: DeliveryView[];
  replays: ReplayView[];
}

/** The state of the run after event `to` (inclusive): what the inspector and the timeline show at a step. */
export function stateAt(events: readonly SimEvent[], to: number): State {
  const requests = new Map<number, RequestView>();
  const deliveries = new Map<string, DeliveryView>();
  const submissionOfEvent = new Map<string, number>();
  const replays: ReplayView[] = [];
  const cycleOf = (delivery: DeliveryView, cycle: number): CycleView => delivery.cycles.find((entry) => entry.cycle === cycle)!;
  for (let index = 0; index <= to && index < events.length; index += 1) {
    const event = events[index]!;
    switch (event.kind) {
      case 'submitted':
        requests.set(event.submission, { submission: event.submission, sentAt: event.t, committed: false,
          ...(event.idempotencyKey === undefined ? {} : { idempotencyKey: event.idempotencyKey }) });
        break;
      case 'committed':
        Object.assign(requests.get(event.submission)!, { committed: true, eventId: event.eventId });
        submissionOfEvent.set(event.eventId, event.submission);
        break;
      case 'accepted':
        Object.assign(requests.get(event.submission)!, { eventId: event.eventId, answer: { status: 202, replayed: event.replayed } });
        break;
      case 'conflict':
        requests.get(event.submission)!.answer = { status: 409 };
        break;
      case 'delivery-created':
        deliveries.set(event.deliveryId, { id: event.deliveryId, webhookId: event.webhookId, endpoint: event.endpoint, eventId: event.eventId,
          submission: submissionOfEvent.get(event.eventId)!, status: 'PENDING', cycles: [{ cycle: 0, deadline: event.deadline, attempts: [] }] });
        break;
      case 'transition':
        deliveries.get(event.deliveryId)!.status = event.to;
        break;
      case 'attempt-started': {
        const cycle = cycleOf(deliveries.get(event.deliveryId)!, event.cycle);
        delete cycle.retry;
        cycle.attempts.push({ attempt: event.attempt, cycle: event.cycle, cycleAttempt: event.cycleAttempt, startedAt: event.t });
        break;
      }
      case 'attempt-finished': {
        const attempt = cycleOf(deliveries.get(event.deliveryId)!, event.cycle).attempts.find((entry) => entry.attempt === event.attempt)!;
        Object.assign(attempt, { finishedAt: event.t, outcome: event.outcome, durationMs: event.durationMs, duplicate: event.duplicate, possibleDuplicate: event.possibleDuplicate,
          ...(event.httpStatus === undefined ? {} : { httpStatus: event.httpStatus }), ...(event.errorCode === undefined ? {} : { errorCode: event.errorCode }),
          ...(event.retryAfterSeconds === undefined ? {} : { retryAfterSeconds: event.retryAfterSeconds }) });
        break;
      }
      case 'retry-scheduled':
        cycleOf(deliveries.get(event.deliveryId)!, event.cycle).retry = event;
        break;
      case 'delivered':
        cycleOf(deliveries.get(event.deliveryId)!, event.cycle).end = { status: 'DELIVERED' };
        break;
      case 'dead-lettered': {
        const cycle = cycleOf(deliveries.get(event.deliveryId)!, event.cycle);
        delete cycle.retry;
        cycle.end = { status: 'DEAD_LETTERED', reason: event.reason };
        break;
      }
      case 'replay-requested':
        replays.push({ t: event.t, endpoint: event.endpoint, deliveryId: event.deliveryId, idempotencyKey: event.idempotencyKey, reason: event.reason });
        break;
      case 'replay-answered': {
        const replay = replays.at(-1)!;
        replay.answer = { status: event.status, ...(event.cycle === undefined ? {} : { cycle: event.cycle }),
          ...(event.refusal === undefined ? {} : { refusal: event.refusal }), ...(event.retryAfterSeconds === undefined ? {} : { retryAfterSeconds: event.retryAfterSeconds }) };
        if (event.status === 202 && event.deliveryId !== null) deliveries.get(event.deliveryId)!.cycles.push({ cycle: event.cycle!, deadline: event.deadline!, attempts: [] });
        break;
      }
      case 'fanned-out':
        break;
    }
  }
  return { t: events[Math.min(to, events.length - 1)]?.t ?? 0, requests: [...requests.values()], deliveries: [...deliveries.values()], replays };
}

/** The moment an action taken while step `index` is inspected happens. */
export function actionTime(stepList: readonly Step[], index: number): number {
  return (stepList[index]?.t ?? 0) + illustrative.actionDelaySeconds;
}
