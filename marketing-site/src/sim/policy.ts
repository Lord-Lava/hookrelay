// The delivery policy the engine runs: src/sim/policy.generated.json, generated from the contract
// snapshot by scripts/gen-sim-policy.ts (every number agrees with application.yml and with the
// published claim that states it). Nothing here may add or change a number.
import generated from './policy.generated.json' with { type: 'json' };

export type Retried = 'yes' | 'no' | 'status' | 'final';

export interface Policy {
  ref: string;
  retry: {
    scheduleSeconds: readonly number[];
    maxAttempts: number;
    cycleHorizonSeconds: number;
    maxRetryAfterSeconds: number;
    deadlineMarginSeconds: number;
    nominalLastAttemptSeconds: number;
  };
  transport: { connectTimeoutSeconds: number; handshakeTimeoutSeconds: number; responseTimeoutSeconds: number; totalTimeoutSeconds: number };
  ingest: {
    idempotencyWindowSeconds: number;
    eventType: { maxLength: number; pattern: string };
    idempotencyKey: { minLength: number; maxLength: number; pattern: string };
    /** Serialised UTF-8 bytes of event data the API accepts (413 above). */
    maxDataBytes: number;
    /** Digits of a number in plain notation the API accepts (400 above; the backend's JSON reader limit). */
    maxNumberDigits: number;
  };
  replay: {
    windowSeconds: number;
    cycleHorizonSeconds: number;
    quotaRequests: number;
    quotaWindowSeconds: number;
    reasonMaxLength: number;
    idempotencyKey: { minLength: number; maxLength: number; pattern: string };
  };
  receiver: { timestampToleranceSeconds: number; dedupSeconds: number; dedupReplaySeconds: number };
  statuses: Readonly<Record<string, readonly string[]>>;
  terminalStatuses: readonly string[];
  errorCodes: Readonly<Record<string, Retried>>;
  attemptOutcomes: readonly string[];
}

export const policy: Policy = generated as Policy;
