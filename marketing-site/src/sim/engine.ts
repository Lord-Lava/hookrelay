// The delivery simulation engine (plan 10.1), shared by the hero (Figure 1), the retry figure and
// the delivery playground. Pure TypeScript: no DOM, no network, no clock (time is a number of
// simulated seconds from the start of the run), no Math.random (a seeded sfc32). It models what the
// released contract publishes, with the numbers of src/sim/policy.generated.json, and follows the
// v0.3.2 backend code it ports (src/sim/ported-sources.json pins those files by SHA-256):
// - ingestion: the event and its publish intent are committed in one transaction, and only then is
//   202 sent; a repeat with the same Idempotency-Key and content returns the original event with
//   Idempotent-Replayed: true; the same key with other content returns 409 (idempotency-window).
//   Content is the request fingerprint of EventIngestionService: the event type and the data as
//   canonical JSON (object keys sorted recursively, no insignificant whitespace);
// - fan-out, later and apart from the request: one delivery per subscribed endpoint, each with its
//   own webhook-id; deliveries run independently, so nothing orders one endpoint against another;
// - attempts, each signed afresh with a new webhook-timestamp (attempt-resigned), classified as the
//   contract classifies them (DeliveryErrorCode); a delivery never has two attempts in flight;
// - retries: RetryScheduler.nextAttemptAt (retry policy v2) ported line by line: the delay before
//   retry n is drawn from the whole seconds of [step / 2, step + step / 2] of step n, with Java's
//   integer division (the claim's ±50 % is checked against that, never its source); a valid
//   Retry-After of any retried response raises it, a longer one counts as the maximum; the result is
//   clamped to the cycle deadline minus the deadline margin; after the attempt budget,
//   RETRY_EXHAUSTED; when no retry fits, RETRY_HORIZON_EXPIRED; and an attempt never starts at or
//   after its cycle deadline (DeliveryStore.startAttempt's fence): the delivery is dead-lettered
//   with RETRY_HORIZON_EXPIRED instead;
// - permanent failures dead-letter at once with their code (dead-letter-when);
// - manual replay of one dead-lettered delivery, only when asked: a new cycle with a fresh budget, a
//   deadline of min(now + 24 h, accepted + 30 d) that must lie after now (else 409), the same
//   webhook-id, attempt numbers continuing; refused when the delivery is not dead-lettered (409),
//   over the replay quota (429: ReplayAdmissionLimiter's window opens at the first request after
//   the previous window ended, idempotent repeats count, a refused request does not), unknown
//   (404); the replay's own Idempotency-Key (replay-idempotent). A replay can fail again.
// What the engine does not model (and the site does not show): endpoint disabling and deletion,
// URL changes, batch replay, rate limits other than the replay quota, latency and throughput.
import { illustrative } from './illustrative.ts';
import { policy as defaultPolicy, type Policy } from './policy.ts';
import { sfc32, type Random } from './random.ts';

/** A unit, not policy: attempt durations are reported in milliseconds, simulated time in seconds. */
const MS_PER_SECOND = 1000;

export type Status = 'PENDING' | 'IN_PROGRESS' | 'RETRY_SCHEDULED' | 'DELIVERED' | 'DEAD_LETTERED' | 'CANCELLED';
export type Outcome = 'SUCCEEDED' | 'RETRYABLE_FAILURE' | 'PERMANENT_FAILURE';

/** How a synthetic receiver answers one attempt. */
export type Response =
  /** A status line arrives (with a Retry-After header in seconds, when given). */
  | { kind: 'status'; status: number; retryAfterSeconds?: number }
  /** No response within the response timeout. */
  | { kind: 'timeout' }
  /** The receiver processes the request but answers after the attempt's total deadline. */
  | { kind: 'too-slow' }
  /** The receiver processes the request and answers 200, but the response is lost on the way. */
  | { kind: 'lost' };

export interface EndpointSpec {
  /** A short name, for example "A". */
  id: string;
  /** The answer to attempt n of the delivery (attempt numbers continue across cycles); the last repeats. */
  responses: readonly Response[];
}

export interface Submission {
  at: number;
  idempotencyKey?: string;
  eventType: string;
  /**
   * The event data as sent, JSON text. Repeats are compared by the backend's request fingerprint:
   * event type and canonical JSON (keys sorted, whitespace removed). Numbers are compared as
   * written: for plain integers and decimals, equal text means an equal exact-decimal value in the
   * backend. What the engine cannot compare or accept as the backend does is refused as not
   * simulated (EventDataRefusal): exponents, negative zero, numbers over the contract's digit limit
   * (1,000 at v0.3.2), duplicate member names, NUL, and unpaired surrogates in member names and in
   * string values. Payload size limits are not simulated (the playground bounds its input far below
   * them; src/sim/event-input.ts).
   */
  data: string;
}

export interface ReplaySpec {
  endpoint: string;
  /** Which submission's delivery to the endpoint is replayed; required when there are several. */
  submission?: number;
  /** When the replay is requested: an absolute time, or a delay after the delivery is dead-lettered. */
  at?: number;
  afterDeadLetterSeconds?: number;
  idempotencyKey: string;
  reason: string;
}

export interface Scenario {
  endpoints: readonly EndpointSpec[];
  submissions: readonly Submission[];
  replays?: readonly ReplaySpec[];
}

export interface SimulateOptions {
  seed: number;
  scenario: Scenario;
  policy?: Policy;
}

interface Base {
  /** Simulated seconds since the start of the run. */
  t: number;
  /** Order of events with the same t. */
  seq: number;
}

export type ReplayRefusal = 'not-dead-lettered' | 'outside-window' | 'reason-conflict' | 'quota' | 'unknown-delivery';

export type SimEvent = Base & (
  | { kind: 'submitted'; submission: number; idempotencyKey?: string }
  | { kind: 'committed'; submission: number; eventId: string }
  | { kind: 'accepted'; submission: number; eventId: string; status: 202; replayed: boolean }
  | { kind: 'conflict'; submission: number; status: 409 }
  | { kind: 'fanned-out'; eventId: string; deliveryIds: string[] }
  | { kind: 'delivery-created'; deliveryId: string; webhookId: string; endpoint: string; eventId: string; cycle: number; deadline: number }
  | { kind: 'transition'; deliveryId: string; endpoint: string; from: Status | null; to: Status; cycle: number }
  | { kind: 'attempt-started'; deliveryId: string; endpoint: string; webhookId: string; attempt: number; cycle: number; cycleAttempt: number; webhookTimestamp: number }
  | { kind: 'attempt-finished'; deliveryId: string; endpoint: string; webhookId: string; attempt: number; cycle: number; cycleAttempt: number;
      outcome: Outcome; httpStatus?: number; errorCode?: string; durationMs: number;
      /** The receiver had done the work of this webhook-id: a duplicate it should skip. */
      duplicate: boolean;
      /** An earlier attempt of this webhook-id timed out, so the receiver may have done the work: perhaps a duplicate. */
      possibleDuplicate: boolean;
      retryAfterSeconds?: number }
  | { kind: 'retry-scheduled'; deliveryId: string; endpoint: string; cycle: number; afterAttempt: number; nextAttemptAt: number; stepSeconds: number;
      /** The whole seconds the delay was drawn from (inclusive). */
      drawLowSeconds: number; drawHighSeconds: number;
      drawnSeconds: number; retryAfterSeconds?: number; raisedByRetryAfter: boolean; clampedToDeadline: boolean }
  | { kind: 'delivered'; deliveryId: string; endpoint: string; cycle: number }
  | { kind: 'dead-lettered'; deliveryId: string; endpoint: string; cycle: number; reason: string }
  | { kind: 'replay-requested'; deliveryId: string | null; endpoint: string; idempotencyKey: string; reason: string }
  | { kind: 'replay-answered'; deliveryId: string | null; endpoint: string; status: 200 | 202 | 404 | 409 | 429; cycle?: number; deadline?: number;
      refusal?: ReplayRefusal; retryAfterSeconds?: number }
);

export type EventOf<K extends SimEvent['kind']> = Extract<SimEvent, { kind: K }>;

type WithoutTime<E> = E extends unknown ? Omit<E, 't' | 'seq'> : never;

interface Delivery {
  id: string;
  submission: number;
  webhookId: string;
  endpoint: EndpointSpec;
  eventId: string;
  acceptedAt: number;
  status: Status;
  attempts: number;
  cycle: number;
  cycleAttempts: number;
  maxAttempts: number;
  deadline: number;
  replayKeys: Map<string, { reason: string; cycle: number }>;
}

interface Classified {
  outcome: Outcome;
  errorCode?: string;
  httpStatus?: number;
  durationMs: number;
  /** Whether the receiver did the work of the request (it answered 2xx, perhaps too late or lost). */
  processed: boolean;
  retryAfterSeconds?: number;
}

/** Why event data is refused: what the backend answers otherwise, or compares in a way the engine does not. */
export type DataRefusalReason = 'not-json' | 'exponent' | 'negative-zero' | 'duplicate-name' | 'nul' | 'number-digits' | 'surrogate-name' | 'surrogate-value' | 'nesting';

/** Event data the engine does not simulate; `reason` tells the playground which explanation to show. */
export class EventDataRefusal extends Error {
  readonly reason: DataRefusalReason;

  constructor(reason: DataRefusalReason, message: string) {
    super(message);
    this.name = 'EventDataRefusal';
    this.reason = reason;
  }
}

/**
 * Canonical JSON of EventIngestionService.canonicalize and writeJson: object keys sorted by their
 * UTF-16 code units (Java's natural String order) at every level, arrays in order, no whitespace.
 * Strings are re-encoded; numbers keep the text they were written with. The backend reads numbers
 * as exact decimals and renders some differently (1e2 as 1E+2, -0.0 as 0.0, -0 as 0, 0.0000001 as
 * 1E-7; CanonicalNumberFormTest). For plain integers and decimals, equal text still means an equal
 * value, so comparing text is exact; exponents and negative zero, where it is not, are refused as
 * not simulated. So are the inputs the backend treats otherwise: duplicate member names (it keeps
 * the last); NUL in a member name or a string, numbers with more digits than the contract's limit
 * (createEvent's 400, policy ingest.maxNumberDigits: the backend takes it from its JSON reader's
 * StreamReadConstraints, Jackson's default of 1,000), and an unpaired UTF-16 surrogate in a member
 * name (its JSON reader refuses a broken surrogate pair), all of which it answers with 400; and an
 * unpaired surrogate in a string value, which it accepts but fingerprints as "?" (the fingerprint
 * hashes the UTF-8 bytes, and Java's encoder replaces the surrogate).
 */
export function canonicalJson(text: string, rules: Policy = defaultPolicy, maxDepth = Infinity): string {
  let index = 0;
  let depth = 0;
  const refuse = (reason: DataRefusalReason, message: string): never => {
    throw new EventDataRefusal(reason, `engine: ${message}`);
  };
  const fail = (): never => refuse('not-json', `event data is not JSON (at character ${index})`);
  const digitLimit = rules.ingest.maxNumberDigits;
  const literalPattern = /true|false|null|-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?/y;
  const space = () => {
    while (index < text.length && ' \t\n\r'.includes(text[index]!)) index += 1;
  };
  /** A decoded member name or string value the backend fingerprints like the engine (re-review 2, R1 and R2). */
  const simulated = (decoded: string, name: boolean): string => {
    if (decoded.includes('\u0000')) refuse('nul', 'a NUL character in event data is not simulated (the backend answers 400)');
    if (/[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/.test(decoded)) {
      if (name) refuse('surrogate-name', 'an unpaired surrogate in a member name of event data is not simulated (the backend answers 400)');
      refuse('surrogate-value', 'an unpaired surrogate in a string value of event data is not simulated (the backend accepts it but fingerprints it as "?")');
    }
    return decoded;
  };
  const stringToken = (): string => {
    // A JSON string: no raw control character, only the escapes JSON allows.
    let end = index + 1;
    while (end < text.length && text[end] !== '"') {
      if (text.charCodeAt(end) < 0x20) return fail();
      if (text[end] === '\\') {
        const escape = text[end + 1] ?? '';
        if ('"\\/bfnrt'.includes(escape) && escape !== '') end += 2;
        else if (escape === 'u' && /^[0-9a-fA-F]{4}$/.test(text.slice(end + 2, end + 6))) end += 6;
        else return fail();
      } else {
        end += 1;
      }
    }
    if (end >= text.length) return fail();
    const token = text.slice(index, end + 1);
    index = end + 1;
    return token;
  };
  const value = (): string => {
    space();
    const character = text[index];
    if (character === '{' || character === '[') {
      const object = character === '{';
      // Counted before recursing, so deeply nested input is refused rather than exhausting the stack.
      depth += 1;
      if (depth > maxDepth) refuse('nesting', `event data nested more than ${maxDepth} levels deep is not simulated`);
      index += 1;
      const parts: [string, string][] = [];
      const names = new Set<string>();
      space();
      if (text[index] === (object ? '}' : ']')) {
        index += 1;
        depth -= 1;
        return object ? '{}' : '[]';
      }
      for (;;) {
        let key = '';
        if (object) {
          space();
          if (text[index] !== '"') fail();
          key = simulated(JSON.parse(stringToken()) as string, true);
          space();
          if (text[index] !== ':') fail();
          index += 1;
        }
        if (object && names.has(key)) {
          refuse('duplicate-name', `a duplicate member name ("${key}") in event data is not simulated (the backend keeps the last value)`);
        }
        names.add(key);
        parts.push([key, value()]);
        space();
        if (text[index] === ',') index += 1;
        else if (text[index] === (object ? '}' : ']')) break;
        else fail();
      }
      index += 1;
      depth -= 1;
      if (!object) return `[${parts.map(([, item]) => item).join(',')}]`;
      parts.sort(([left], [right]) => (left < right ? -1 : left > right ? 1 : 0));
      return `{${parts.map(([name, member]) => `${JSON.stringify(name)}:${member}`).join(',')}}`;
    }
    if (character === '"') return JSON.stringify(simulated(JSON.parse(stringToken()) as string, false));
    literalPattern.lastIndex = index;
    const literal = literalPattern.exec(text);
    if (literal === null) return fail();
    index += literal[0].length;
    // true, false and null are kept as they are (their letters are no exponent).
    if (!/^[-\d]/.test(literal[0])) return literal[0];
    if (literal[0].replace(/\D/g, '').length > digitLimit) {
      refuse('number-digits', `a number over ${digitLimit} digits in event data is not simulated (the backend answers 400)`);
    }
    if (/[eE]/.test(literal[0])) refuse('exponent', `the number ${literal[0]} in event data is not simulated (the backend compares it in another form)`);
    if (/^-0(?:\.0+)?$/.test(literal[0])) refuse('negative-zero', `the number ${literal[0]} in event data is not simulated (the backend compares it in another form)`);
    return literal[0];
  };
  const result = value();
  space();
  if (index !== text.length) fail();
  return result;
}

/** A deterministic UUID-shaped identifier (version 4 layout) from the run's random source. */
function uuid(random: Random): string {
  const hex = Array.from({ length: 32 }, () => random.integer(0, 15).toString(16));
  hex[12] = '4';
  hex[16] = (0x8 | random.integer(0, 3)).toString(16);
  const text = hex.join('');
  return `${text.slice(0, 8)}-${text.slice(8, 12)}-${text.slice(12, 16)}-${text.slice(16, 20)}-${text.slice(20)}`;
}

/** The classification of one answer, as DeliveryErrorCode and the retried-outcomes claim give it. */
export function classify(response: Response, rules: Policy = defaultPolicy): Classified {
  const answered = Math.round(illustrative.answerDurationSeconds * MS_PER_SECOND);
  const code = (errorCode: string): Outcome => {
    const retried = rules.errorCodes[errorCode];
    if (retried === undefined) throw new Error(`engine: ${errorCode} is not a code of the contract`);
    if (retried !== 'yes' && retried !== 'no') throw new Error(`engine: ${errorCode} is not an attempt classification`);
    return retried === 'yes' ? 'RETRYABLE_FAILURE' : 'PERMANENT_FAILURE';
  };
  switch (response.kind) {
    case 'timeout':
      return { outcome: code('TIMEOUT'), errorCode: 'TIMEOUT', durationMs: rules.transport.responseTimeoutSeconds * MS_PER_SECOND, processed: false };
    case 'too-slow':
      return { outcome: code('TOTAL_DEADLINE_EXCEEDED'), errorCode: 'TOTAL_DEADLINE_EXCEEDED', durationMs: rules.transport.totalTimeoutSeconds * MS_PER_SECOND, processed: true };
    case 'lost':
      return { outcome: code('TRANSPORT_FAILURE'), errorCode: 'TRANSPORT_FAILURE', durationMs: answered, processed: true };
    case 'status': {
      const { status } = response;
      if (!Number.isInteger(status) || status < 100 || status > 599) throw new Error(`engine: ${status} is not an HTTP status`);
      if (status >= 200 && status < 300) return { outcome: 'SUCCEEDED', httpStatus: status, durationMs: answered, processed: true };
      const errorCode = status >= 300 && status < 400 ? 'HTTP_3XX' : status === 408 ? 'HTTP_408' : status === 429 ? 'HTTP_429'
        : status >= 500 ? 'HTTP_5XX' : 'HTTP_4XX';
      const outcome = code(errorCode);
      const retryAfter = outcome === 'RETRYABLE_FAILURE' && response.retryAfterSeconds !== undefined && response.retryAfterSeconds > 0
        ? response.retryAfterSeconds : undefined;
      return { outcome, errorCode, httpStatus: status, durationMs: answered, processed: false, ...(retryAfter === undefined ? {} : { retryAfterSeconds: retryAfter }) };
    }
  }
}

export interface NextAttempt {
  at: number;
  stepSeconds: number;
  drawLowSeconds: number;
  drawHighSeconds: number;
  drawnSeconds: number;
  raisedByRetryAfter: boolean;
  clampedToDeadline: boolean;
}

/**
 * RetryScheduler.nextAttemptAt of the backend (retry policy v2): when the next attempt of a cycle
 * is due after retryable attempt `cycleAttempt` failed at `now`, or null when no retry fits before
 * the cycle deadline minus the margin.
 */
export function nextAttemptAt(cycleAttempt: number, retryAfterSeconds: number | undefined, now: number, deadline: number,
  random: Random, rules: Policy = defaultPolicy): NextAttempt | null {
  if (!Number.isInteger(cycleAttempt) || cycleAttempt < 1) throw new Error('engine: the cycle attempt number must be positive');
  const schedule = rules.retry.scheduleSeconds;
  const step = schedule[Math.min(cycleAttempt, schedule.length) - 1]!;
  // nextLong(step / 2, step + step / 2 + 1): Java's integer division, both bounds whole seconds.
  const half = Math.floor(step / 2);
  const drawn = random.integer(half, step + half);
  let delay = drawn;
  let raised = false;
  if (retryAfterSeconds !== undefined && retryAfterSeconds > 0) {
    const bounded = Math.min(retryAfterSeconds, rules.retry.maxRetryAfterSeconds);
    if (bounded > delay) {
      delay = bounded;
      raised = true;
    }
  }
  const latest = deadline - rules.retry.deadlineMarginSeconds;
  if (!(latest > now)) return null;
  const candidate = now + delay;
  const clamped = candidate > latest;
  return { at: clamped ? latest : candidate, stepSeconds: step, drawLowSeconds: half, drawHighSeconds: step + half, drawnSeconds: drawn,
    raisedByRetryAfter: raised, clampedToDeadline: clamped };
}

export function simulate({ seed, scenario, policy: rules = defaultPolicy }: SimulateOptions): SimEvent[] {
  const random = sfc32(seed);
  const events: SimEvent[] = [];
  let seq = 0;
  const queue: { t: number; order: number; run: () => void }[] = [];
  let order = 0;
  let now = 0;
  const at = (t: number, run: () => void) => queue.push({ t, order: order++, run });
  const emit = (event: WithoutTime<SimEvent>) => {
    events.push({ ...event, t: now, seq: seq++ } as SimEvent);
  };

  const stored = new Map<string, { eventId: string; content: string; acceptedAt: number }>();
  const deliveries: Delivery[] = [];
  const processedIds = new Set<string>();
  // Webhook-ids whose attempt timed out: the receiver may or may not have processed it (at least once).
  const unknownIds = new Set<string>();
  // ReplayAdmissionLimiter: one window per project, opened by the first request after the last ended.
  let replayWindow = { end: -Infinity, requests: 0 };
  const pendingReplays = new Map<string, ReplaySpec[]>();

  const transition = (delivery: Delivery, to: Status) => {
    const from = delivery.status;
    if (!(rules.statuses[from] ?? []).includes(to)) throw new Error(`engine: illegal transition ${from} -> ${to}`);
    delivery.status = to;
    emit({ kind: 'transition', deliveryId: delivery.id, endpoint: delivery.endpoint.id, from, to, cycle: delivery.cycle });
  };

  const pickup = () => random.next() * illustrative.pickupSeconds;

  const deadLetter = (delivery: Delivery, reason: string) => {
    transition(delivery, 'DEAD_LETTERED');
    emit({ kind: 'dead-lettered', deliveryId: delivery.id, endpoint: delivery.endpoint.id, cycle: delivery.cycle, reason });
    // Replays waiting for this delivery's dead letter, requested for exactly this delivery.
    const waiting = pendingReplays.get(delivery.endpoint.id) ?? [];
    const due = waiting.filter((replay) => replay.submission === undefined || replay.submission === delivery.submission);
    pendingReplays.set(delivery.endpoint.id, waiting.filter((replay) => !due.includes(replay)));
    for (const replay of due) at(now + replay.afterDeadLetterSeconds!, () => requestReplay({ ...replay, submission: delivery.submission }));
  };

  const attempt = (delivery: Delivery) => {
    // DeliveryStore.startAttempt starts no attempt once the cycle deadline is not after now; the
    // housekeeping that follows dead-letters the delivery with RETRY_HORIZON_EXPIRED.
    if (!(delivery.deadline > now)) {
      deadLetter(delivery, 'RETRY_HORIZON_EXPIRED');
      return;
    }
    transition(delivery, 'IN_PROGRESS');
    delivery.attempts += 1;
    delivery.cycleAttempts += 1;
    const number = delivery.attempts;
    const cycleAttempt = delivery.cycleAttempts;
    const cycle = delivery.cycle;
    emit({ kind: 'attempt-started', deliveryId: delivery.id, endpoint: delivery.endpoint.id, webhookId: delivery.webhookId, attempt: number,
      cycle, cycleAttempt, webhookTimestamp: illustrative.epochSeconds + Math.floor(now) });
    const responses = delivery.endpoint.responses;
    if (responses.length === 0) throw new Error(`engine: endpoint ${delivery.endpoint.id} has no responses`);
    const response = responses[Math.min(number, responses.length) - 1]!;
    const result = classify(response, rules);
    // The receiver had already done the work of this webhook-id: a duplicate it should skip.
    const duplicate = processedIds.has(delivery.webhookId);
    const possibleDuplicate = !duplicate && unknownIds.has(delivery.webhookId);
    if (result.processed) processedIds.add(delivery.webhookId);
    if (result.errorCode === 'TIMEOUT') unknownIds.add(delivery.webhookId);
    at(now + result.durationMs / MS_PER_SECOND, () => {
      emit({ kind: 'attempt-finished', deliveryId: delivery.id, endpoint: delivery.endpoint.id, webhookId: delivery.webhookId, attempt: number, cycle,
        cycleAttempt, outcome: result.outcome, durationMs: result.durationMs, duplicate, possibleDuplicate,
        ...(result.httpStatus === undefined ? {} : { httpStatus: result.httpStatus }),
        ...(result.errorCode === undefined ? {} : { errorCode: result.errorCode }),
        ...(result.retryAfterSeconds === undefined ? {} : { retryAfterSeconds: result.retryAfterSeconds }) });
      if (result.outcome === 'SUCCEEDED') {
        transition(delivery, 'DELIVERED');
        emit({ kind: 'delivered', deliveryId: delivery.id, endpoint: delivery.endpoint.id, cycle });
        return;
      }
      if (result.outcome === 'PERMANENT_FAILURE') {
        deadLetter(delivery, result.errorCode!);
        return;
      }
      if (delivery.cycleAttempts >= delivery.maxAttempts) {
        deadLetter(delivery, 'RETRY_EXHAUSTED');
        return;
      }
      const next = nextAttemptAt(delivery.cycleAttempts, result.retryAfterSeconds, now, delivery.deadline, random, rules);
      if (next === null) {
        deadLetter(delivery, 'RETRY_HORIZON_EXPIRED');
        return;
      }
      transition(delivery, 'RETRY_SCHEDULED');
      emit({ kind: 'retry-scheduled', deliveryId: delivery.id, endpoint: delivery.endpoint.id, cycle, afterAttempt: number, nextAttemptAt: next.at,
        stepSeconds: next.stepSeconds, drawLowSeconds: next.drawLowSeconds, drawHighSeconds: next.drawHighSeconds, drawnSeconds: next.drawnSeconds,
        raisedByRetryAfter: next.raisedByRetryAfter,
        clampedToDeadline: next.clampedToDeadline, ...(result.retryAfterSeconds === undefined ? {} : { retryAfterSeconds: result.retryAfterSeconds }) });
      // The delivery engine takes the delivery when it is due; an attempt never starts before that
      // instant, and the pickup wait is shorter than the deadline margin.
      at(next.at + pickup(), () => attempt(delivery));
    });
  };

  const fanOut = (eventId: string, acceptedAt: number, submission: number) => {
    const created: Delivery[] = scenario.endpoints.map((endpoint) => ({
      id: uuid(random), submission, webhookId: '', endpoint, eventId, acceptedAt, status: 'PENDING', attempts: 0, cycle: 0, cycleAttempts: 0,
      // FanoutStore caps cycle 0 as a replay caps its cycle: min(now + horizon, accepted + retention).
      maxAttempts: rules.retry.maxAttempts, deadline: Math.min(now + rules.retry.cycleHorizonSeconds, acceptedAt + rules.replay.windowSeconds),
      replayKeys: new Map(),
    }));
    // The webhook-id is the delivery's id: one per endpoint, stable across attempts and replays.
    for (const delivery of created) delivery.webhookId = delivery.id;
    emit({ kind: 'fanned-out', eventId, deliveryIds: created.map((delivery) => delivery.id) });
    for (const delivery of created) {
      deliveries.push(delivery);
      emit({ kind: 'delivery-created', deliveryId: delivery.id, webhookId: delivery.webhookId, endpoint: delivery.endpoint.id, eventId, cycle: 0, deadline: delivery.deadline });
      emit({ kind: 'transition', deliveryId: delivery.id, endpoint: delivery.endpoint.id, from: null, to: 'PENDING', cycle: 0 });
      at(now + pickup(), () => attempt(delivery));
    }
  };

  const submit = (submission: Submission, index: number) => {
    emit({ kind: 'submitted', submission: index, ...(submission.idempotencyKey === undefined ? {} : { idempotencyKey: submission.idempotencyKey }) });
    const content = `${submission.eventType}\n${canonicalJson(submission.data, rules)}`;
    const key = submission.idempotencyKey;
    const earlier = key === undefined ? undefined : stored.get(key);
    if (earlier !== undefined) {
      if (now - earlier.acceptedAt > rules.ingest.idempotencyWindowSeconds) {
        throw new Error('engine: a repeat after the idempotency window is not simulated (the contract says "at least")');
      }
      at(now + illustrative.commitSeconds, () => {
        if (earlier.content === content) {
          emit({ kind: 'accepted', submission: index, eventId: earlier.eventId, status: 202, replayed: true });
        } else {
          emit({ kind: 'conflict', submission: index, status: 409 });
        }
      });
      return;
    }
    const eventId = uuid(random);
    if (key !== undefined) stored.set(key, { eventId, content, acceptedAt: now + illustrative.commitSeconds });
    at(now + illustrative.commitSeconds, () => {
      emit({ kind: 'committed', submission: index, eventId });
      const acceptedAt = now;
      at(now + illustrative.answerSeconds, () => emit({ kind: 'accepted', submission: index, eventId, status: 202, replayed: false }));
      at(now + illustrative.fanOutSeconds, () => fanOut(eventId, acceptedAt, index));
    });
  };

  const requestReplay = (replay: ReplaySpec) => {
    // ReplayRequest counts code points.
    const reasonLength = [...replay.reason].length;
    if (reasonLength < 1 || reasonLength > rules.replay.reasonMaxLength) {
      throw new Error(`engine: a replay reason must have 1 to ${rules.replay.reasonMaxLength} characters`);
    }
    const candidates = deliveries.filter((candidate) => candidate.endpoint.id === replay.endpoint
      && (replay.submission === undefined || candidate.submission === replay.submission));
    // The API replays one delivery, named by its id; a scenario names it by endpoint and submission.
    if (candidates.length > 1) {
      throw new Error(`engine: a replay of endpoint ${replay.endpoint} is ambiguous: it has deliveries of several events, and the API replays one delivery, so name the submission`);
    }
    const delivery = candidates[0] ?? null;
    emit({ kind: 'replay-requested', deliveryId: delivery?.id ?? null, endpoint: replay.endpoint, idempotencyKey: replay.idempotencyKey, reason: replay.reason });
    const answer = (status: 200 | 202 | 404 | 409 | 429, extra: { cycle?: number; deadline?: number; refusal?: ReplayRefusal; retryAfterSeconds?: number } = {}) =>
      emit({ kind: 'replay-answered', deliveryId: delivery?.id ?? null, endpoint: replay.endpoint, status, ...extra });
    if (delivery === null) {
      answer(404, { refusal: 'unknown-delivery' });
      return;
    }
    // The replay quota (ReplayAdmissionLimiter.acquire): a window that has ended is replaced by one
    // ending window-seconds after this request; inside a window a request is admitted while fewer
    // than the quota were, and idempotent repeats count. A refused request changes nothing and is
    // told the seconds to the window's end, at least 1.
    if (replayWindow.end <= now) {
      replayWindow = { end: now + rules.replay.quotaWindowSeconds, requests: 1 };
    } else if (replayWindow.requests < rules.replay.quotaRequests) {
      replayWindow.requests += 1;
    } else {
      answer(429, { refusal: 'quota', retryAfterSeconds: Math.max(1, Math.ceil(replayWindow.end - now)) });
      return;
    }
    const earlier = delivery.replayKeys.get(replay.idempotencyKey);
    if (earlier !== undefined) {
      if (earlier.reason === replay.reason) answer(200, { cycle: earlier.cycle });
      else answer(409, { refusal: 'reason-conflict' });
      return;
    }
    if (delivery.status !== 'DEAD_LETTERED') {
      answer(409, { refusal: 'not-dead-lettered' });
      return;
    }
    // DeliveryStore.replay: deadline = min(now + horizon, accepted + retention), refused with 409
    // (REPLAY_RETENTION_EXPIRED) unless it lies after now.
    const deadline = Math.min(now + rules.replay.cycleHorizonSeconds, delivery.acceptedAt + rules.replay.windowSeconds);
    if (!(deadline > now)) {
      answer(409, { refusal: 'outside-window' });
      return;
    }
    delivery.cycle += 1;
    delivery.cycleAttempts = 0;
    delivery.maxAttempts = rules.retry.maxAttempts;
    delivery.deadline = deadline;
    delivery.replayKeys.set(replay.idempotencyKey, { reason: replay.reason, cycle: delivery.cycle });
    answer(202, { cycle: delivery.cycle, deadline: delivery.deadline });
    transition(delivery, 'PENDING');
    // The dispatcher sends the delivery, not the replay request (replay-new-cycle).
    at(now + pickup(), () => attempt(delivery));
  };

  scenario.submissions.forEach((submission, index) => at(submission.at, () => submit(submission, index)));
  for (const replay of scenario.replays ?? []) {
    if (replay.at !== undefined) at(replay.at, () => requestReplay(replay));
    else if (replay.afterDeadLetterSeconds !== undefined) pendingReplays.set(replay.endpoint, [...(pendingReplays.get(replay.endpoint) ?? []), replay]);
    else throw new Error('engine: a replay needs `at` or `afterDeadLetterSeconds`');
  }

  // A replay waiting for a dead letter must say which delivery when the endpoint has several.
  const unnamed = (scenario.replays ?? []).filter((replay) => replay.afterDeadLetterSeconds !== undefined && replay.submission === undefined);
  const checkUnnamed = () => {
    for (const replay of unnamed) {
      if (deliveries.filter((delivery) => delivery.endpoint.id === replay.endpoint).length > 1) {
        throw new Error(`engine: a replay of endpoint ${replay.endpoint} after its dead letter is ambiguous: it has deliveries of several events, and the API replays one delivery, so name the submission`);
      }
    }
  };

  // Run the events in time order; ties keep the order they were scheduled in.
  for (;;) {
    let next = -1;
    for (let index = 0; index < queue.length; index += 1) {
      const candidate = queue[index]!;
      const best = next < 0 ? undefined : queue[next]!;
      if (best === undefined || candidate.t < best.t || (candidate.t === best.t && candidate.order < best.order)) next = index;
    }
    if (next < 0) break;
    const [item] = queue.splice(next, 1);
    now = item!.t;
    item!.run();
    checkUnnamed();
  }
  return events;
}
