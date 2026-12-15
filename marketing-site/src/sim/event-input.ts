// The playground's event editor (authorisation section 11, "Free-form event input"): what it does
// with typed input before the engine sees it. Pure TypeScript, like the engine.
//
// Every verdict is one of three, and the playground says which:
// - simulated: the engine runs the event. That says nothing about whether the live API would accept
//   this exact payload: the playground checks only the rules below.
// - api-400: the released contract refuses the input with 400 (createEvent in docs/openapi.yaml):
//   an event type or Idempotency-Key outside its schema, data that is not JSON or not an object, a
//   NUL character, a number with more digits than the contract allows, or an unpaired surrogate in a
//   member name.
// - not-simulated: the backend accepts the input but compares it in a way the engine does not
//   reproduce (exponents, negative zero, duplicate member names, an unpaired surrogate in a string
//   value), or it is larger than the playground takes.
//
// Size: the playground takes at most illustrative.playgroundMaxDataBytes of UTF-8 event data, far
// below the API's limit (policy ingest.maxDataBytes). Within that bound the API's size rules (the
// request body cap, the data limit, the delivered-body limit and the cap on the plain-notation
// rendering of numbers) cannot be reached, because exponents, the only numbers whose rendering
// grows, are refused. Nothing is normalised: the engine compares exactly what was typed.
import { canonicalJson, EventDataRefusal, type DataRefusalReason } from './engine.ts';
import { illustrative } from './illustrative.ts';
import { policy as defaultPolicy, type Policy } from './policy.ts';

export interface EventInput {
  eventType: string;
  /** Empty: the request carries no Idempotency-Key. */
  idempotencyKey: string;
  data: string;
}

export type ApiRefusal = 'event-type' | 'idempotency-key' | 'not-json' | 'data-not-object' | 'nul' | 'number-digits' | 'surrogate-name';
export type NotSimulated = 'exponent' | 'negative-zero' | 'duplicate-name' | 'surrogate-value' | 'over-playground-limit';

export type InputVerdict =
  | { verdict: 'simulated'; canonical: string; bytes: number }
  | { verdict: 'api-400'; reason: ApiRefusal }
  | { verdict: 'not-simulated'; reason: NotSimulated };

const API_REFUSALS: ReadonlySet<DataRefusalReason> = new Set(['not-json', 'nul', 'number-digits', 'surrogate-name']);

/** UTF-8 bytes of a string (an unpaired surrogate counts as the 3 bytes of its replacement). */
export function utf8Bytes(text: string): number {
  return new TextEncoder().encode(text).length;
}

export function checkEventInput(input: EventInput, rules: Policy = defaultPolicy): InputVerdict {
  const bytes = utf8Bytes(input.data);
  if (bytes > illustrative.playgroundMaxDataBytes) return { verdict: 'not-simulated', reason: 'over-playground-limit' };
  const type = rules.ingest.eventType;
  if (input.eventType.length > type.maxLength || !new RegExp(type.pattern).test(input.eventType)) return { verdict: 'api-400', reason: 'event-type' };
  const key = rules.ingest.idempotencyKey;
  if (input.idempotencyKey !== ''
    && (input.idempotencyKey.length < key.minLength || input.idempotencyKey.length > key.maxLength || !new RegExp(key.pattern).test(input.idempotencyKey))) {
    return { verdict: 'api-400', reason: 'idempotency-key' };
  }
  let canonical: string;
  try {
    canonical = canonicalJson(input.data, rules);
  } catch (error) {
    if (!(error instanceof EventDataRefusal)) throw error;
    return API_REFUSALS.has(error.reason)
      ? { verdict: 'api-400', reason: error.reason as ApiRefusal }
      : { verdict: 'not-simulated', reason: error.reason as NotSimulated };
  }
  if (!canonical.startsWith('{')) return { verdict: 'api-400', reason: 'data-not-object' };
  return { verdict: 'simulated', canonical, bytes };
}

export interface ReplayInput {
  idempotencyKey: string;
  reason: string;
}

/**
 * The replay request's own checks (POST /v1/deliveries/{id}/replay in docs/openapi.yaml): its
 * Idempotency-Key schema and the reason. The API trims the reason before it compares it; the engine
 * compares it as sent, so a reason with leading or trailing white space is not simulated.
 */
export type ReplayInputProblem = 'replay-key' | 'reason-length' | 'reason-control' | 'reason-spaces';

export function checkReplayInput(input: ReplayInput, rules: Policy = defaultPolicy): ReplayInputProblem | null {
  const key = rules.replay.idempotencyKey;
  if (input.idempotencyKey.length < key.minLength || input.idempotencyKey.length > key.maxLength || !new RegExp(key.pattern).test(input.idempotencyKey)) return 'replay-key';
  if (input.reason.length < 1 || input.reason.length > rules.replay.reasonMaxLength) return 'reason-length';
  // Control characters (C0, DEL and C1) are refused by the API.
  if ([...input.reason].some((character) => {
    const code = character.charCodeAt(0);
    return code < 0x20 || (code >= 0x7f && code <= 0x9f);
  })) return 'reason-control';
  if (input.reason.trim() !== input.reason) return 'reason-spaces';
  return null;
}
