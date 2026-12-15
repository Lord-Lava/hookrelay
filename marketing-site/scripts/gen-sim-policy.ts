// Generates src/sim/policy.generated.json, the delivery policy the simulation engine runs (plan
// 10.1, MW-D13), from the contract snapshot only (contract/, MARKETING_CONTRACT_REF): the retry,
// transport and replay settings of backend/src/main/resources/application.yml, the delivery state
// machine, error-code classification and event input limits of docs/openapi.yaml, and the published claims of
// docs-site/claims.json. Every number is read from the configuration AND from the claim that
// publishes it, and the two must agree, so the simulator can never run a number the released
// contract does not state. No number of the policy is typed anywhere in the site.
//
// Usage (from marketing-site/):
//   node scripts/gen-sim-policy.ts           write src/sim/policy.generated.json
//   node scripts/gen-sim-policy.ts --check   fail when the committed file differs from a fresh generation
import { readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';

export const SITE_ROOT = path.resolve(import.meta.dirname, '..');
export const POLICY_FILE = path.join(SITE_ROOT, 'src', 'sim', 'policy.generated.json');

export interface Policy {
  $comment: string;
  ref: string;
  retry: {
    scheduleSeconds: number[];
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
    maxDataBytes: number;
    maxNumberDigits: number;
  };
  replay: { windowSeconds: number; cycleHorizonSeconds: number; quotaRequests: number; quotaWindowSeconds: number; reasonMaxLength: number;
    idempotencyKey: { minLength: number; maxLength: number; pattern: string } };
  receiver: { timestampToleranceSeconds: number; dedupSeconds: number; dedupReplaySeconds: number };
  statuses: Record<string, string[]>;
  terminalStatuses: string[];
  errorCodes: Record<string, 'yes' | 'no' | 'status' | 'final'>;
  attemptOutcomes: string[];
  claims: Record<string, string[]>;
}

const DAY = 86_400;
const UNIT_SECONDS: Record<string, number> = { s: 1, m: 60, min: 60, h: 3600, d: DAY };

/** Seconds of a duration such as 10s, 1m, 2h or 30d (the Spring Boot spelling application.yml uses). */
export function durationSeconds(text: string): number {
  const match = /^(\d+)(s|m|h|d)$/.exec(text.trim());
  if (!match) throw new Error(`gen-sim-policy: "${text}" is not a whole-unit duration`);
  return Number(match[1]) * UNIT_SECONDS[match[2]!]!;
}

/**
 * The scalar at a dotted key path of a YAML document of nested mappings (the subset
 * application.yml uses). `${ENV:default}` yields its default. Comments and blank lines are skipped.
 * A first segment `*` stands for the one top-level key under which the rest of the path exists
 * (the application's configuration namespace, which carries the provisional product name), and
 * fails when none or several do.
 */
export function yamlScalar(yaml: string, keyPath: string): string {
  if (keyPath.startsWith('*.')) {
    const rest = keyPath.slice(2);
    const roots = [...yaml.matchAll(/^([\w-]+):/gm)].map((match) => match[1]!);
    const found = roots.flatMap((root) => {
      try {
        return [yamlScalar(yaml, `${root}.${rest}`)];
      } catch {
        return [];
      }
    });
    if (found.length !== 1) throw new Error(`gen-sim-policy: application.yml has ${found.length} top-level keys with ${rest}`);
    return found[0]!;
  }
  const keys = keyPath.split('.');
  const lines = yaml.split('\n');
  let depth = 0;
  // Indentation of the mapping being searched (-1: the document) and of its direct children.
  let indent = -1;
  let childIndent: number | null = null;
  for (const line of lines) {
    if (/^\s*(#|$)/.test(line)) continue;
    const match = /^(\s*)([\w-]+):\s?(.*)$/.exec(line);
    const lineIndent = /^\s*/.exec(line)![0].length;
    if (lineIndent <= indent) {
      // Left the mapping we were inside before finding the next key: the path does not exist.
      throw new Error(`gen-sim-policy: application.yml has no ${keyPath}`);
    }
    childIndent ??= lineIndent;
    // Only a direct child of the current mapping can match, never a deeper key of the same name.
    if (!match || lineIndent !== childIndent || match[2] !== keys[depth]) continue;
    if (depth === keys.length - 1) {
      const raw = match[3]!.replace(/\s+#.*$/, '').trim();
      const placeholder = /^\$\{[A-Z0-9_]+:([^}]*)\}$/.exec(raw);
      const value = (placeholder ? placeholder[1]! : raw).replace(/^"(.*)"$/, '$1');
      if (value === '') throw new Error(`gen-sim-policy: application.yml ${keyPath} is not a scalar`);
      return value;
    }
    depth += 1;
    indent = lineIndent;
    childIndent = null;
  }
  throw new Error(`gen-sim-policy: application.yml has no ${keyPath}`);
}

function claimText(claims: { id: string; status: string; text: string }[], id: string): string {
  const entry = claims.find((candidate) => candidate.id === id);
  if (!entry) throw new Error(`gen-sim-policy: claim ${id} is missing from claims.json`);
  if (entry.status !== 'published') throw new Error(`gen-sim-policy: claim ${id} is ${entry.status}, not published`);
  return entry.text;
}

function capture(text: string, pattern: RegExp, what: string): string[] {
  const match = pattern.exec(text);
  if (!match) throw new Error(`gen-sim-policy: ${what} not found`);
  return match.slice(1).map((value) => value ?? '');
}

function agree(what: string, ...values: number[]): number {
  if (values.some((value) => !Number.isFinite(value) || value !== values[0])) {
    throw new Error(`gen-sim-policy: ${what} disagree between the configuration and the published claims: ${values.join(' vs ')}`);
  }
  return values[0]!;
}

/** "10 s", "1 min", "2 h", "24 hours", "300 seconds", "30 days" as seconds. */
function spokenSeconds(amount: string, unit: string): number {
  const units: Record<string, number> = { s: 1, second: 1, seconds: 1, min: 60, minute: 60, minutes: 60, h: 3600, hour: 3600, hours: 3600, day: DAY, days: DAY };
  const factor = units[unit];
  if (factor === undefined) throw new Error(`gen-sim-policy: unknown unit "${unit}"`);
  return Number(amount) * factor;
}

/** The YAML block of an OpenAPI schema (components.schemas.<name>), up to the next schema. */
function schemaBlock(openapi: string, name: string): string {
  const start = openapi.indexOf(`\n    ${name}:\n`);
  if (start < 0) throw new Error(`gen-sim-policy: docs/openapi.yaml has no schema ${name}`);
  const rest = openapi.slice(start + 1);
  const end = rest.slice(1).search(/\n {4}[A-Za-z][\w]*:\n/);
  return end < 0 ? rest : rest.slice(0, end + 1);
}

/** The YAML block of an OpenAPI path (paths.<path>), up to the next path. */
function pathBlock(openapi: string, name: string): string {
  const start = openapi.indexOf(`\n  ${name}:\n`);
  if (start < 0) throw new Error(`gen-sim-policy: docs/openapi.yaml has no path ${name}`);
  const rest = openapi.slice(start + 1);
  const end = rest.slice(1).search(/\n {2}\/[\w/{}.-]*:\n/);
  return end < 0 ? rest : rest.slice(0, end + 1);
}

export interface ContractInputs {
  ref: string;
  claimsJson: string;
  openapi: string;
  applicationYml: string;
  receivingWebhooks: string;
}

export function readInputs(contractDir = path.join(SITE_ROOT, 'contract')): ContractInputs {
  const read = (repositoryPath: string) => readFileSync(path.join(contractDir, repositoryPath.replaceAll('/', '__')), 'utf8');
  const manifest = JSON.parse(readFileSync(path.join(contractDir, 'manifest.json'), 'utf8')) as { ref: string };
  return {
    ref: manifest.ref,
    claimsJson: read('docs-site/claims.json'),
    openapi: read('docs/openapi.yaml'),
    applicationYml: read('backend/src/main/resources/application.yml'),
    receivingWebhooks: read('docs/receiving-webhooks.md'),
  };
}

export function generatePolicy(inputs: ContractInputs): Policy {
  const claims = (JSON.parse(inputs.claimsJson) as { claims: { id: string; status: string; text: string }[] }).claims;
  const yml = (key: string) => yamlScalar(inputs.applicationYml, key);
  const claim = (id: string) => claimText(claims, id);

  // Retry policy v2: the delivery retry block and the claims retry-intervals, retry-schedule, retry-after.
  const scheduleYml = yml('*.delivery.retry.schedule').split(',').map(durationSeconds);
  const intervals = claim('retry-intervals');
  const [spoken, jitter, nominalHours] = capture(intervals, /retries come about (.+?) after the attempt before them, each within ±(\d+) % jitter, so the last attempt of a cycle comes about ([\d.]+) hours after the first/, 'the schedule of retry-intervals');
  const scheduleClaim = spoken!.split(/, | and /).map((part) => {
    const [amount, unit] = capture(part, /^(\d+) (s|min|h)$/, `the interval "${part}" of retry-intervals`);
    return spokenSeconds(amount!, unit!);
  });
  if (JSON.stringify(scheduleYml) !== JSON.stringify(scheduleClaim)) {
    throw new Error(`gen-sim-policy: the retry schedule disagrees between the configuration and the published claims: ${scheduleYml.join(',')} vs ${scheduleClaim.join(',')}`);
  }
  // RetryScheduler hard-codes equal jitter, [step / 2, step + step / 2]; the claim must say so.
  agree('the jitter (percent of a step)', 50, Number(jitter));
  const nominal = scheduleYml.reduce((sum, step) => sum + step, 0);
  agree('the nominal time to the last attempt (tenths of an hour)', Math.round(nominal / 360), Math.round(Number(nominalHours) * 10));

  const schedule = claim('retry-schedule');
  const [attempts, horizonHours] = capture(schedule, /up to (\d+) attempts with jitter, and the last one is sent within (\d+) hours of the cycle's start/, 'retry-schedule');
  const maxAttempts = agree('the attempts per cycle', scheduleYml.length + 1, Number(attempts));
  const cycleHorizon = agree('the cycle horizon', durationSeconds(yml('*.delivery.retry.cycle-horizon')), spokenSeconds(horizonHours!, 'hours'));

  const [retryAfterHours, longerHours] = capture(claim('retry-after'), /by default up to (\d+) hour.*a longer Retry-After counts as (\d+) hour/, 'retry-after');
  const maxRetryAfter = agree('the longest Retry-After', durationSeconds(yml('*.delivery.retry.max-retry-after')),
    spokenSeconds(retryAfterHours!, 'hours'), spokenSeconds(longerHours!, 'hours'));
  // The deadline margin is not displayed and has no claim: it only keeps the last retry before the
  // deadline that retry-schedule publishes ("within 24 hours of the cycle's start").
  const deadlineMargin = durationSeconds(yml('*.delivery.retry.deadline-margin'));
  if (!(deadlineMargin >= 0 && deadlineMargin < cycleHorizon)) throw new Error('gen-sim-policy: the deadline margin is outside [0, cycle-horizon)');

  // Transport: the delivery transport block and attempt-timeouts.
  const [handshake, response, total] = capture(claim('attempt-timeouts'), /at most (\d+) seconds for the TLS handshake and (\d+) seconds for the response, and at most (\d+) seconds for one attempt in total/, 'attempt-timeouts');
  const transport = {
    connectTimeoutSeconds: durationSeconds(yml('*.delivery.transport.connect-timeout')),
    handshakeTimeoutSeconds: agree('the TLS handshake timeout', durationSeconds(yml('*.delivery.transport.handshake-timeout')), Number(handshake)),
    responseTimeoutSeconds: agree('the response timeout', durationSeconds(yml('*.delivery.transport.response-timeout')), Number(response)),
    totalTimeoutSeconds: agree('the total attempt timeout', durationSeconds(yml('*.delivery.transport.total-timeout')), Number(total)),
  };

  // Ingestion idempotency: idempotency-window, and the retention that bounds it (application.yml).
  const [idempotencyDays] = capture(claim('idempotency-window'), /honoured for at least (\d+) days after the event was first accepted: a repeat with the same event type and data returns the original event with Idempotent-Replayed: true, and different content returns 409/, 'idempotency-window');
  const idempotencyWindow = agree('the idempotency window', spokenSeconds(idempotencyDays!, 'days'), durationSeconds(yml('*.retention.event-retention')));

  // Event input (the playground's event editor): the createEvent operation of docs/openapi.yaml, the
  // events block of application.yml and the claims event-type-format and request-body-limit.
  const createEvent = pathBlock(inputs.openapi, '/v1/events');
  const [typeMax, typePattern] = capture(createEvent, /\n {16}eventType:\n {18}type: string\n {18}maxLength: (\d+)\n {18}pattern: '([^']+)'\n/, 'createEvent eventType');
  const [typeClaimMax] = capture(claim('event-type-format'), /^An event type is at most (\d+) characters/, 'event-type-format');
  capture(createEvent, /\n {16}data:\n {18}type: object\n/, 'createEvent data, an object');
  const [keyMin, keyMax, keyPattern] = capture(createEvent, /name: Idempotency-Key[\s\S]*?schema:\n {12}type: string\n {12}minLength: (\d+)\n {12}maxLength: (\d+)\n {12}pattern: '([^']+)'\n/, 'createEvent Idempotency-Key');
  const [dataBytesApi] = capture(inputs.openapi, /event data is separately limited to (\d+)\s+serialized UTF-8 bytes/, 'the API description of the event data limit');
  const [dataBytesClaim] = capture(claim('request-body-limit'), /the serialised event data at most (\d+) bytes/, 'request-body-limit');
  // The backend takes this limit from its JSON mapper (StreamReadConstraints.getMaxNumberLength(),
  // Jackson's default of 1,000, not overridden), because fan-out reads numbers back through it.
  const [digits] = capture(createEvent, /a number with more than (\d+) digits in plain notation/, 'the createEvent 400 for long numbers');
  const ingest = {
    idempotencyWindowSeconds: idempotencyWindow,
    eventType: { maxLength: agree('the event type length', Number(typeMax), Number(typeClaimMax)), pattern: typePattern! },
    idempotencyKey: { minLength: Number(keyMin), maxLength: Number(keyMax), pattern: keyPattern! },
    maxDataBytes: agree('the event data limit', Number(yml('*.events.max-payload-bytes')), Number(dataBytesApi), Number(dataBytesClaim)),
    maxNumberDigits: Number(digits),
  };

  // Replay: replay-new-cycle, replay-conditions, replay-quota, replay-idempotent and ReplayRequest.
  const [replayHorizonHours, replayCapDays] = capture(claim('replay-new-cycle'), /by default, a deadline (\d+) hours ahead, but never later than (\d+) days after the event was accepted/, 'replay-new-cycle');
  const [conditionsDays] = capture(claim('replay-conditions'), /^Only a DEAD_LETTERED delivery can be replayed, while its endpoint exists and is enabled and within (\d+) days of the event's acceptance: .*refused with 409, and one whose endpoint was deleted, or that no longer exists, with 404\.$/, 'replay-conditions');
  const [quota, quotaWindow] = capture(claim('replay-quota'), /(\d+) per (\d+) seconds per project by default/, 'replay-quota');
  capture(claim('replay-idempotent'), /the same key and reason again returns 200 with the cycle the first request opened, and counts against the replay quota like the first; the same key with another reason returns 409/, 'replay-idempotent');
  const [reasonMax] = capture(schemaBlock(inputs.openapi, 'ReplayRequest'), /reason:[\s\S]*?maxLength: (\d+)/, 'ReplayRequest.reason maxLength');
  const [replayKeyMin, replayKeyMax, replayKeyPattern] = capture(pathBlock(inputs.openapi, '/v1/deliveries/{deliveryId}/replay'),
    /name: Idempotency-Key[\s\S]*?schema:\n {12}type: string\n {12}minLength: (\d+)\n {12}maxLength: (\d+)\n {12}pattern: '([^']+)'\n/, 'the replay Idempotency-Key');
  const replay = {
    windowSeconds: agree('the replay window', spokenSeconds(replayCapDays!, 'days'), spokenSeconds(conditionsDays!, 'days')),
    cycleHorizonSeconds: agree('the replay cycle horizon', spokenSeconds(replayHorizonHours!, 'hours'), cycleHorizon),
    quotaRequests: agree('the replay quota', Number(yml('*.replay.requests')), Number(quota)),
    quotaWindowSeconds: agree('the replay quota window', Number(yml('*.replay.window-seconds')), Number(quotaWindow)),
    reasonMaxLength: Number(reasonMax),
    idempotencyKey: { minLength: Number(replayKeyMin), maxLength: Number(replayKeyMax), pattern: replayKeyPattern! },
  };

  // Receiver side: timestamp-tolerance (and section 6 of the receiver contract), deduplicate-24-hours.
  const [tolerance] = capture(claim('timestamp-tolerance'), /by more than (\d+) seconds/, 'timestamp-tolerance');
  const [sectionTolerance] = capture(inputs.receivingWebhooks, /Reject a request when `\|now - webhook-timestamp\| > (\d+)` seconds/, 'receiving-webhooks.md section 6 tolerance');
  const [dedupHours, dedupDays] = capture(claim('deduplicate-24-hours'), /for at least (\d+) hours, the longest a delivery cycle's retries run by default, and for (\d+) days if you also want to recognise manual replays/, 'deduplicate-24-hours');
  const receiver = {
    timestampToleranceSeconds: agree('the timestamp tolerance', Number(tolerance), Number(sectionTolerance)),
    dedupSeconds: agree('the deduplication window', spokenSeconds(dedupHours!, 'hours'), cycleHorizon),
    dedupReplaySeconds: agree('the replay deduplication window', spokenSeconds(dedupDays!, 'days'), replay.windowSeconds),
  };

  // The state machine (DeliveryStatus, kept equal to the backend by OpenApiContractTest) and the
  // classification of every error code (DeliveryErrorCode, "Retried" column).
  const statusBlock = schemaBlock(inputs.openapi, 'DeliveryStatus');
  const enumValues = capture(statusBlock, /enum: \[([A-Z_, ]+)\]/, 'the DeliveryStatus enum')[0]!.split(',').map((value) => value.trim());
  const statuses: Record<string, string[]> = {};
  for (const match of statusBlock.matchAll(/^ {8}- ([A-Z_]+): (.+)$/gm)) {
    statuses[match[1]!] = match[2]!.trim() === 'none' ? [] : match[2]!.split(',').map((value) => value.trim());
  }
  if (JSON.stringify(Object.keys(statuses).sort()) !== JSON.stringify([...enumValues].sort())) {
    throw new Error('gen-sim-policy: the DeliveryStatus transitions do not list every state of the enum');
  }
  const terminalStatuses = capture(schemaBlock(inputs.openapi, 'DeliveryCycle'), /terminalStatus:[\s\S]*?enum: \[([A-Z_, ]+)\]/, 'DeliveryCycle.terminalStatus')[0]!
    .split(',').map((value) => value.trim());
  const errorCodes: Policy['errorCodes'] = {};
  for (const match of schemaBlock(inputs.openapi, 'DeliveryErrorCode').matchAll(/^ {8}\| `([A-Z0-9_]+)` \| [a-z, ]+ \| (yes|no|status|final) \|/gm)) {
    errorCodes[match[1]!] = match[2] as Policy['errorCodes'][string];
  }
  if (Object.keys(errorCodes).length < 10) throw new Error('gen-sim-policy: the DeliveryErrorCode table was not found');
  const attemptOutcomes = capture(schemaBlock(inputs.openapi, 'DeliveryAttempt'), /outcome:\s+type: string\s+enum: \[([A-Z_, ]+)\]/, 'DeliveryAttempt.outcome')[0]!
    .split(',').map((value) => value.trim());

  return {
    // No repository path in the comment: the file is bundled into the simulator's script.
    $comment: `Generated from the contract snapshot (${inputs.ref}) by the site's policy generator; do not edit. CI and npm run gates regenerate it and fail on any difference.`,
    ref: inputs.ref,
    retry: {
      scheduleSeconds: scheduleYml,
      maxAttempts,
      cycleHorizonSeconds: cycleHorizon,
      maxRetryAfterSeconds: maxRetryAfter,
      deadlineMarginSeconds: deadlineMargin,
      nominalLastAttemptSeconds: nominal,
    },
    transport,
    ingest,
    replay,
    receiver,
    statuses,
    terminalStatuses,
    errorCodes,
    attemptOutcomes,
    // The published claims each group of numbers was checked against.
    claims: {
      retry: ['retry-intervals', 'retry-schedule', 'retry-after'],
      transport: ['attempt-timeouts'],
      ingest: ['idempotency-window', 'event-type-format', 'request-body-limit'],
      replay: ['replay-new-cycle', 'replay-conditions', 'replay-quota', 'replay-idempotent'],
      receiver: ['timestamp-tolerance', 'deduplicate-24-hours'],
    },
  };
}

export function policyText(policy: Policy): string {
  return `${JSON.stringify(policy, null, 2)}\n`;
}

export const PORTED_FILE = path.join(SITE_ROOT, 'src', 'sim', 'ported-sources.json');

/**
 * Differences between the backend sources the engine was reviewed against (src/sim/ported-sources.json)
 * and the tripwire hashes of the contract manifest (review M1): any difference fails the gate.
 */
export function portedSourceProblems(manifestText: string, portedText: string): string[] {
  const manifest = JSON.parse(manifestText) as { ref: string; tripwires?: Record<string, { sha256: string }> };
  const ported = JSON.parse(portedText) as { ref: string; files: Record<string, string> };
  const problems: string[] = [];
  // The record names each source by its file name (the tripwires' names are distinct).
  const tripwires = new Map(Object.entries(manifest.tripwires ?? {}).map(([file, entry]) => [path.posix.basename(file), entry.sha256]));
  if (tripwires.size === 0) problems.push('contract/manifest.json records no tripwires');
  if (tripwires.size !== Object.keys(manifest.tripwires ?? {}).length) problems.push('two tripwires share a file name');
  for (const [name, sha256] of tripwires) {
    if (ported.files[name] === undefined) problems.push(`${name}: a tripwire the engine was not reviewed against`);
    else if (ported.files[name] !== sha256) problems.push(`${name}: changed at ${manifest.ref}; re-port its rules and update src/sim/ported-sources.json`);
  }
  for (const name of Object.keys(ported.files)) if (!tripwires.has(name)) problems.push(`${name}: reviewed but no longer a tripwire`);
  return problems;
}

function main(): number {
  const { values } = parseArgs({ options: { check: { type: 'boolean', default: false } } });
  const text = policyText(generatePolicy(readInputs()));
  if (values.check) {
    // Read without a separate existence check (no check-then-read race; CodeQL js/file-system-race).
    let committed = '';
    try {
      committed = readFileSync(POLICY_FILE, 'utf8');
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code !== 'ENOENT') throw error;
    }
    if (committed !== text) {
      console.error('gen-sim-policy: src/sim/policy.generated.json differs from the contract snapshot; run node scripts/gen-sim-policy.ts');
      return 1;
    }
    const ported = portedSourceProblems(readFileSync(path.join(SITE_ROOT, 'contract', 'manifest.json'), 'utf8'), readFileSync(PORTED_FILE, 'utf8'));
    if (ported.length > 0) {
      console.error(ported.map((problem) => `gen-sim-policy: ${problem}`).join('\n'));
      return 1;
    }
    console.log('gen-sim-policy: OK (the simulator policy equals the contract snapshot; the ported backend sources are unchanged)');
    return 0;
  }
  writeFileSync(POLICY_FILE, text);
  console.log(`gen-sim-policy: wrote ${path.relative(SITE_ROOT, POLICY_FILE)}`);
  return 0;
}

if (import.meta.main) process.exitCode = main();
