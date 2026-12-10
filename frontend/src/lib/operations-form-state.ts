import type { FormState } from '#lib/form-state.ts';

/**
 * What the Server Actions of the endpoint and delivery pages return to their forms
 * (docs/FRONTEND_PLAN.md F.6 H.4 and H.5; design E.14, E.15 and E.17). Plain data only. A signing
 * secret travels only in the result of the action that created or rotated it: the forms never send
 * a previous result back to the server (each action takes the form data only), so the secret is in
 * exactly one HTTP response, and it lives in the form's component state until Done or `pagehide`.
 */

/** The endpoint creation form's result: on success, the new endpoint and its signing secret, shown once. */
export interface CreateEndpointFormState extends FormState {
  readonly created?: {
    readonly id: string;
    readonly url: string;
    readonly signingSecret: string;
  };
}

/** A rotation's result: on success, the new signing secret, shown once. */
export interface RotateSecretFormState extends FormState {
  readonly rotated?: {
    readonly url: string;
    readonly signingSecret: string;
  };
}

/** The outcomes of a replay (design E.17): each is shown in the delivery page's status region. */
export type ReplayOutcome =
  | { readonly kind: 'idle' }
  /** 202: a new cycle. */
  | { readonly kind: 'started'; readonly cycleNumber: number }
  /** 200: an idempotent repeat of the same key and reason. */
  | { readonly kind: 'already-started'; readonly cycleNumber: number }
  /** The reason field is invalid; nothing was sent. */
  | { readonly kind: 'invalid'; readonly message: string; readonly reason: string }
  /** 409, 429, 503 and other refusals: the sentence; the page offers the endpoint when it is disabled. */
  | { readonly kind: 'refused'; readonly tone: 'danger' | 'warning'; readonly message: string; readonly endpointDisabled?: true };

export const IDLE_REPLAY: ReplayOutcome = { kind: 'idle' };

/** The replay form's state on the page: the latest outcome and the reason that was sent with it. */
export interface ReplayState {
  readonly outcome: ReplayOutcome;
  readonly reason: string;
}

export const IDLE_REPLAY_STATE: ReplayState = { outcome: IDLE_REPLAY, reason: '' };

/**
 * The reason field's text after an outcome (F.6 UI review U1): the reason that was sent, after
 * every outcome but a new cycle, so a retry after a refusal, a timeout or a failure sends the same
 * idempotency key with the same reason (the backend answers 409 to a key reused with another reason).
 */
export function reasonToKeep(state: ReplayState): string {
  return state.outcome.kind === 'started' ? '' : state.reason;
}
