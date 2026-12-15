// The simulator's policy comes from the contract snapshot only (plan 10.1, MW.3 acceptance 1): the
// committed file equals a fresh generation, and any divergence between the configuration and the
// published claims, or between the snapshot and the committed file, fails.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { generatePolicy, policyText, POLICY_FILE, readInputs, yamlScalar, type ContractInputs } from '../scripts/gen-sim-policy.ts';

const inputs = readInputs();

function edited(change: (copy: ContractInputs) => void): ContractInputs {
  const copy = { ...inputs };
  change(copy);
  return copy;
}

function editClaim(copy: ContractInputs, id: string, from: string, to: string): void {
  const parsed = JSON.parse(copy.claimsJson) as { claims: { id: string; text: string; status: string }[] };
  const claim = parsed.claims.find((entry) => entry.id === id)!;
  assert.ok(claim.text.includes(from), `${id} contains "${from}"`);
  claim.text = claim.text.replace(from, to);
  copy.claimsJson = JSON.stringify(parsed);
}

// ==================== GENERATION ====================

test('givenCommittedPolicy_whenRegenerated_thenEqualsTheContractSnapshot', () => {
  assert.equal(readFileSync(POLICY_FILE, 'utf8'), policyText(generatePolicy(inputs)));
});

test('givenContractSnapshot_whenGenerated_thenThePublishedDefaults', () => {
  const policy = generatePolicy(inputs);
  assert.equal(policy.ref, 'v0.3.2');
  assert.deepEqual(policy.retry.scheduleSeconds, [10, 60, 300, 1800, 7200, 18000, 36000]);
  assert.equal(policy.retry.maxAttempts, 8);
  assert.equal(policy.retry.cycleHorizonSeconds, 24 * 3600);
  assert.equal(policy.retry.maxRetryAfterSeconds, 3600);
  assert.equal(policy.retry.nominalLastAttemptSeconds, 63_370);
  assert.equal(policy.receiver.timestampToleranceSeconds, 300);
  assert.equal(policy.replay.windowSeconds, 30 * 86_400);
  assert.equal(policy.replay.quotaRequests, 10);
  assert.deepEqual(policy.statuses.DEAD_LETTERED, ['PENDING']);
  assert.equal(policy.errorCodes.HTTP_429, 'yes');
  assert.equal(policy.errorCodes.HTTP_4XX, 'no');
});

// ==================== DIVERGENCE ====================

test('givenBackendScheduleChanged_whenGenerated_thenRefusedBecauseTheClaimDisagrees', () => {
  const changed = edited((copy) => { copy.applicationYml = copy.applicationYml.replace('schedule: 10s,1m,5m,30m,2h,5h,10h', 'schedule: 15s,1m,5m,30m,2h,5h,10h'); });
  assert.throws(() => generatePolicy(changed), /retry schedule disagrees/);
});

test('givenBackendScheduleChanged_whenGenerated_thenCommittedPolicyDiffersAndCheckFails', () => {
  // A release that changes the schedule and its claim together: the committed policy no longer
  // equals the generation, so `gen-sim-policy --check` (npm run gates, CI) fails until it is regenerated.
  const changed = edited((copy) => {
    copy.applicationYml = copy.applicationYml.replace('schedule: 10s,1m,5m,30m,2h,5h,10h', 'schedule: 20s,1m,5m,30m,2h,5h,10h');
    editClaim(copy, 'retry-intervals', 'about 10 s, 1 min', 'about 20 s, 1 min');
  });
  assert.notEqual(readFileSync(POLICY_FILE, 'utf8'), policyText(generatePolicy(changed)));
});

test('givenRetryAfterClaimChanged_whenGenerated_thenRefused', () => {
  assert.throws(() => generatePolicy(edited((copy) => editClaim(copy, 'retry-after', 'by default up to 1 hour', 'by default up to 2 hour'))), /longest Retry-After/);
});

test('givenAttemptBudgetClaimChanged_whenGenerated_thenRefused', () => {
  assert.throws(() => generatePolicy(edited((copy) => editClaim(copy, 'retry-schedule', 'up to 8 attempts', 'up to 9 attempts'))), /attempts per cycle/);
});

test('givenReplayQuotaChanged_whenGenerated_thenRefused', () => {
  assert.throws(() => generatePolicy(edited((copy) => { copy.applicationYml = copy.applicationYml.replace(/(\n {2}replay:[\s\S]*?\n {4}requests: )10/, '$120'); })), /replay quota/);
});

test('givenToleranceClaimChanged_whenGenerated_thenRefused', () => {
  assert.throws(() => generatePolicy(edited((copy) => editClaim(copy, 'timestamp-tolerance', '300 seconds', '600 seconds'))), /timestamp tolerance/);
});

test('givenPendingClaim_whenGenerated_thenRefused', () => {
  const changed = edited((copy) => {
    const parsed = JSON.parse(copy.claimsJson) as { claims: { id: string; status: string }[] };
    parsed.claims.find((entry) => entry.id === 'retry-schedule')!.status = 'pending';
    copy.claimsJson = JSON.stringify(parsed);
  });
  assert.throws(() => generatePolicy(changed), /retry-schedule is pending/);
});

test('givenStateMachineChanged_whenGenerated_thenTheTransitionsFollow', () => {
  const changed = edited((copy) => { copy.openapi = copy.openapi.replace('        - DEAD_LETTERED: PENDING', '        - DEAD_LETTERED: PENDING, CANCELLED'); });
  assert.deepEqual(generatePolicy(changed).statuses.DEAD_LETTERED, ['PENDING', 'CANCELLED']);
});

// ==================== YAML READER ====================

test('givenNestedKeyOfTheSameName_whenReadingAPath_thenOnlyTheDirectChildMatches', () => {
  const yaml = 'a:\n  deep:\n    b: wrong\n  b:\n    c: ${X:right} # comment\n';
  assert.equal(yamlScalar(yaml, 'a.b.c'), 'right');
  assert.throws(() => yamlScalar(yaml, 'a.c'), /has no a\.c/);
});

test('givenWildcardRoot_whenReadingAPath_thenTheOneTopLevelKeyThatHasItMatches', () => {
  const yaml = 'spring:\n  x: 1\nproduct:\n  delivery:\n    retry: 9s\n';
  assert.equal(yamlScalar(yaml, '*.delivery.retry'), '9s');
  assert.throws(() => yamlScalar(`${yaml}other:\n  delivery:\n    retry: 8s\n`, '*.delivery.retry'), /2 top-level keys/);
  assert.throws(() => yamlScalar(yaml, '*.delivery.missing'), /0 top-level keys/);
});

test('givenJitterClaimChanged_whenGenerated_thenRefusedBecauseTheBackendHardCodesHalfAStep', () => {
  // H4: RetryScheduler draws from [step/2, step + step/2]; the claim is checked against that, never its source.
  assert.throws(() => generatePolicy(edited((copy) => editClaim(copy, 'retry-intervals', '±50 %', '±40 %'))), /jitter/);
});

// ==================== EVENT INPUT LIMITS (PLAYGROUND, AUTHORISATION SECTION 11) ====================

test('givenContractSnapshot_whenGenerated_thenTheEventInputLimitsOfCreateEvent', () => {
  const { ingest } = generatePolicy(inputs);
  assert.deepEqual(ingest.eventType, { maxLength: 128, pattern: '^[a-z0-9]+([._-][a-z0-9]+)*$' });
  assert.deepEqual(ingest.idempotencyKey, { minLength: 1, maxLength: 128, pattern: '^[A-Za-z0-9._:-]+$' });
  assert.equal(ingest.maxDataBytes, 262_144);
  // The 400 of createEvent; the backend reads it from its JSON mapper (Jackson's StreamReadConstraints default).
  assert.equal(ingest.maxNumberDigits, 1000);
  assert.deepEqual(generatePolicy(inputs).replay.idempotencyKey, { minLength: 1, maxLength: 128, pattern: '^[A-Za-z0-9._:-]+$' });
});

test('givenEventTypeClaimChanged_whenGenerated_thenRefusedBecauseTheSchemaDisagrees', () => {
  assert.throws(() => generatePolicy(edited((copy) => editClaim(copy, 'event-type-format', 'at most 128 characters', 'at most 64 characters'))), /event type length/);
});

test('givenDataLimitChanged_whenGenerated_thenRefusedBecauseTheClaimDisagrees', () => {
  const changed = edited((copy) => { copy.applicationYml = copy.applicationYml.replace('max-payload-bytes: 262144', 'max-payload-bytes: 131072'); });
  assert.throws(() => generatePolicy(changed), /event data limit/);
});

test('givenDigitLimitChanged_whenGenerated_thenTheLimitFollowsTheContract', () => {
  const changed = edited((copy) => { copy.openapi = copy.openapi.replace('a number with more than 1000 digits in plain notation', 'a number with more than 900 digits in plain notation'); });
  assert.equal(generatePolicy(changed).ingest.maxNumberDigits, 900);
});
