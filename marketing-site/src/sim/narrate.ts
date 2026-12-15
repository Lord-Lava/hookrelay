// What the delivery simulator says about a step (MW.3 workstream C): pure functions from a run,
// one of its steps and the simulator's copy (src/content/simulator.ts, as plain strings) to the
// sentences of the step and the formatted times. No DOM, so the narration is unit-tested and the
// same for every visitor. Values come from the run; the sentences come from the registry.
import type { EventOf, SimEvent } from './engine.ts';
import type { PlaygroundEvent, Step } from './playground.ts';

/** The copy the narration uses, as strings (Copy.text), in the shape of src/content/simulator.ts. */
export interface NarrationText {
  steps: Record<'sentWithKey' | 'sentWithoutKey' | 'committed' | 'accepted' | 'acceptedReplayed' | 'conflict' | 'fannedOut' | 'resigned' | 'attemptDelivered'
    | 'attemptRetried' | 'attemptFinalRetryable' | 'attemptPermanent' | 'retry' | 'retryRaised' | 'retryClamped' | 'deadPermanent' | 'deadExhausted' | 'deadHorizon' | 'duplicate'
    | 'possibleDuplicate' | 'replayRequested' | 'replay202' | 'replay200' | 'replayNotDeadLettered' | 'replayReasonConflict' | 'replayOutsideWindow'
    | 'replayQuota' | 'replayUnknown', string>;
  answers: Record<'status' | 'retryAfter' | 'timeout' | 'tooSlow' | 'lost', string>;
  units: Record<'ms' | 's' | 'min' | 'h' | 'd', string>;
}

/** Fills the {name} placeholders of a template. */
export function fill(template: string, values: Readonly<Record<string, string | number>>): string {
  return template.replace(/\{(\w+)\}/g, (whole, name: string) => (name in values ? String(values[name]) : whole));
}

const MINUTE = 60;
const HOUR = 60 * MINUTE;
const DAY = 24 * HOUR;

/** A simulated duration, for example "270 ms", "47 s", "1 min 7 s", "2 h 5 min" or "30 d 1 h". */
export function duration(seconds: number, units: NarrationText['units']): string {
  const unit = (key: keyof NarrationText['units'], n: number) => fill(units[key], { n });
  if (seconds < 1) return unit('ms', Math.round(seconds * 1000));
  const whole = Math.round(seconds);
  if (whole < MINUTE) return unit('s', whole);
  const pair = (bigKey: keyof NarrationText['units'], big: number, smallKey: keyof NarrationText['units'], small: number) =>
    (small === 0 ? unit(bigKey, big) : `${unit(bigKey, big)} ${unit(smallKey, small)}`);
  if (whole < HOUR) return pair('min', Math.floor(whole / MINUTE), 's', whole % MINUTE);
  if (whole < DAY) return pair('h', Math.floor(whole / HOUR), 'min', Math.floor((whole % HOUR) / MINUTE));
  return pair('d', Math.floor(whole / DAY), 'h', Math.floor((whole % DAY) / HOUR));
}

/** How a receiver answered an attempt, in words. */
export function answerText(attempt: EventOf<'attempt-finished'>, text: NarrationText): string {
  if (attempt.errorCode === 'TIMEOUT') return text.answers.timeout;
  if (attempt.errorCode === 'TOTAL_DEADLINE_EXCEEDED') return text.answers.tooSlow;
  if (attempt.errorCode === 'TRANSPORT_FAILURE') return text.answers.lost;
  const status = String(attempt.httpStatus ?? '');
  return attempt.retryAfterSeconds === undefined ? fill(text.answers.status, { status })
    : fill(text.answers.retryAfter, { status, after: duration(attempt.retryAfterSeconds, text.units) });
}

/** The sentences of one step, in order. */
export function narrate(events: readonly SimEvent[], step: Step, sends: readonly PlaygroundEvent[], text: NarrationText): string[] {
  const s = text.steps;
  const time = (seconds: number) => duration(seconds, text.units);
  const lines: string[] = [];
  for (let index = step.from; index <= step.to; index += 1) {
    const event = events[index]!;
    switch (event.kind) {
      case 'submitted': {
        const sent = sends[event.submission];
        const type = sent?.eventType ?? '';
        lines.push(event.idempotencyKey === undefined ? fill(s.sentWithoutKey, { type }) : fill(s.sentWithKey, { type, key: event.idempotencyKey }));
        break;
      }
      case 'committed':
        lines.push(s.committed);
        break;
      case 'accepted':
        lines.push(event.replayed ? s.acceptedReplayed : s.accepted);
        break;
      case 'conflict':
        lines.push(s.conflict);
        break;
      case 'fanned-out':
        lines.push(s.fannedOut);
        break;
      case 'attempt-finished': {
        const values = { n: event.attempt, endpoint: event.endpoint, answer: answerText(event, text) };
        // A retryable failure is retried only when a retry follows in the same step; the last
        // attempt of a cycle is followed by its dead letter instead.
        const retried = events.slice(step.from, step.to + 1).some((next) => next.kind === 'retry-scheduled');
        lines.push(fill(event.outcome === 'SUCCEEDED' ? s.attemptDelivered : event.outcome === 'PERMANENT_FAILURE' ? s.attemptPermanent
          : retried ? s.attemptRetried : s.attemptFinalRetryable, values));
        if (event.duplicate) lines.push(s.duplicate);
        else if (event.possibleDuplicate) lines.push(s.possibleDuplicate);
        if (event.attempt > 1) lines.push(s.resigned);
        break;
      }
      case 'retry-scheduled': {
        const delay = time(event.nextAttemptAt - event.t);
        lines.push(fill(s.retry, { drawn: time(event.drawnSeconds), low: time(event.drawLowSeconds), high: time(event.drawHighSeconds), step: time(event.stepSeconds) }));
        if (event.raisedByRetryAfter && event.retryAfterSeconds !== undefined) lines.push(fill(s.retryRaised, { after: time(event.retryAfterSeconds), delay }));
        if (event.clampedToDeadline) lines.push(s.retryClamped);
        break;
      }
      case 'dead-lettered':
        lines.push(fill(event.reason === 'RETRY_EXHAUSTED' ? s.deadExhausted : event.reason === 'RETRY_HORIZON_EXPIRED' ? s.deadHorizon : s.deadPermanent,
          { cycle: event.cycle, code: event.reason }));
        break;
      case 'replay-requested':
        lines.push(fill(s.replayRequested, { endpoint: event.endpoint, key: event.idempotencyKey, reason: event.reason }));
        break;
      case 'replay-answered': {
        const refusal = event.refusal;
        const sentence = event.status === 202 ? s.replay202 : event.status === 200 ? s.replay200 : event.status === 429 ? s.replayQuota
          : refusal === 'not-dead-lettered' ? s.replayNotDeadLettered : refusal === 'reason-conflict' ? s.replayReasonConflict
            : refusal === 'outside-window' ? s.replayOutsideWindow : s.replayUnknown;
        lines.push(fill(sentence, { cycle: event.cycle ?? '' }));
        break;
      }
      default:
        break;
    }
  }
  return lines;
}
