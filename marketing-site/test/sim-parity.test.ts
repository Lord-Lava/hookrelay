// Parity of the engine with the v0.3.2 backend (review M1, plan 10.1 MW-Q10): every vector that the
// backend's own RetryScheduler produced (tools/sim-parity/generate.sh) is replayed through the
// engine, and the backend sources the engine ports are pinned by their SHA-256.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { portedSourceProblems } from '../scripts/gen-sim-policy.ts';
import { nextAttemptAt } from '../src/sim/engine.ts';
import { policy } from '../src/sim/policy.ts';
import type { Random } from '../src/sim/random.ts';

const read = (file: string) => readFileSync(new URL(file, import.meta.url), 'utf8');
const parity = JSON.parse(read('../src/sim/parity/retry-scheduler-vectors.json')) as {
  ref: string;
  sources: Record<string, string>;
  policies: Record<string, { scheduleSeconds: number[]; cycleHorizonSeconds: number; maxRetryAfterSeconds: number; deadlineMarginSeconds: number; maxAttempts: number }>;
  vectors: [string, number, number | null, number, number, 'low' | 'high', number | null][];
};
const manifest = read('../contract/manifest.json');
const ported = read('../src/sim/ported-sources.json');

/** The draw the backend's vector forced: the lowest or the highest whole second of the range. */
const extreme = (draw: 'low' | 'high'): Random => ({ next: () => 0, integer: (low, high) => (draw === 'low' ? low : high) });

// ==================== RETRYSCHEDULER VECTORS ====================

test('givenBackendVectors_whenReplayedThroughTheEngine_thenEveryNextAttemptMatches', () => {
  assert.ok(parity.vectors.length > 2000);
  const mismatches: string[] = [];
  for (const [name, cycleAttempt, retryAfter, now, deadline, draw, expected] of parity.vectors) {
    const backend = parity.policies[name]!;
    const rules = { ...policy, retry: { ...policy.retry, ...backend } };
    const result = nextAttemptAt(cycleAttempt, retryAfter ?? undefined, now, deadline, extreme(draw), rules);
    const actual = result === null ? null : result.at;
    if (actual === null || expected === null ? actual !== expected : Math.abs(actual - expected) > 1e-6) {
      mismatches.push(`${name} attempt ${cycleAttempt} retry-after ${retryAfter} now ${now} deadline ${deadline} ${draw}: ${actual} vs ${expected}`);
    }
  }
  assert.deepEqual(mismatches.slice(0, 10), []);
});

test('givenBackendDefaultPolicy_whenComparedWithTheGeneratedPolicy_thenTheSame', () => {
  const backend = parity.policies.default!;
  assert.deepEqual(backend.scheduleSeconds, policy.retry.scheduleSeconds);
  assert.equal(backend.cycleHorizonSeconds, policy.retry.cycleHorizonSeconds);
  assert.equal(backend.maxRetryAfterSeconds, policy.retry.maxRetryAfterSeconds);
  assert.equal(backend.deadlineMarginSeconds, policy.retry.deadlineMarginSeconds);
  assert.equal(backend.maxAttempts, policy.retry.maxAttempts);
});

test('givenVectors_whenTheirSourcesAreCompared_thenTheyCameFromThePinnedBackendFiles', () => {
  const tripwires = (JSON.parse(manifest) as { ref: string; tripwires: Record<string, { sha256: string }> });
  assert.equal(parity.ref, tripwires.ref);
  for (const [name, sha256] of Object.entries(parity.sources)) {
    const entry = Object.entries(tripwires.tripwires).find(([file]) => file.endsWith(`/${name}`));
    assert.equal(entry?.[1].sha256, sha256, name);
  }
});

// ==================== PORTED SOURCES (TRIPWIRES) ====================

test('givenCommittedTripwires_whenCompared_thenTheEngineWasReviewedAgainstEveryOne', () => {
  assert.deepEqual(portedSourceProblems(manifest, ported), []);
});

test('givenBackendSourceChangedAtANewTag_whenChecked_thenTheGateAsksForAReport', () => {
  const changed = JSON.parse(manifest) as { tripwires: Record<string, { sha256: string }> };
  const file = Object.keys(changed.tripwires).find((candidate) => candidate.endsWith('/ReplayAdmissionLimiter.java'))!;
  changed.tripwires[file] = { sha256: '0'.repeat(64) };
  assert.deepEqual(portedSourceProblems(JSON.stringify(changed), ported), ['ReplayAdmissionLimiter.java: changed at v0.3.2; re-port its rules and update src/sim/ported-sources.json']);
});

test('givenNewTripwireNotReviewed_whenChecked_thenFails', () => {
  const changed = JSON.parse(manifest) as { tripwires: Record<string, { sha256: string }> };
  changed.tripwires['backend/src/main/java/example/Other.java'] = { sha256: '1'.repeat(64) };
  assert.equal(portedSourceProblems(JSON.stringify(changed), ported).length, 1);
});
