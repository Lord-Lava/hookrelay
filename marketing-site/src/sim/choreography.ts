// The hero's choreography (plan 8.2): turns the engine's run of S1 into timed cues for Figure 1.
// Pure (no DOM). The figure's elements carry the cue keys as data-k attributes, in both
// compositions; the director (src/scripts/hero-lifecycle.ts) turns each cue into Web Animations.
//
// Time: the ingestion steps have fixed motion durations (plan 5.6: 600 ms travel, 900 ms dwell).
// From fan-out on, every cue follows the engine's simulated time through one log-scaled,
// monotonic compression, so a 10-second retry wait looks shorter than a one-minute wait and much
// shorter than the later replay, and lanes that run at the same time animate at the same time:
// nothing orders one endpoint against another but the run itself.
import type { EventOf, SimEvent } from './engine.ts';

// emerge: a route of the frame that is drawn faintly from the start and comes up with its step.
export type CueKind = 'reveal' | 'travel' | 'pulse' | 'draw' | 'emerge';

export interface Cue {
  /** The data-k key of the figure element the cue animates (data-path for a travel). */
  key: string;
  kind: CueKind;
  /** Start, in milliseconds from the start of playback. */
  at: number;
  duration: number;
  /** The transcript step (1 to 6) the cue belongs to. */
  step: number;
}

export interface Choreography {
  cues: Cue[];
  /** Start and end of each transcript step, in milliseconds. */
  steps: { start: number; end: number }[];
  /** Length of the whole playback; the rest frame follows. */
  total: number;
}

export const MOTION = {
  travel: 600,
  reveal: 320,
  pulse: 600,
  dwell: 900,
  /** Milliseconds per unit of ln(1 + simulated seconds) after fan-out. */
  compression: 600,
} as const;

/** Simulated seconds after fan-out as playback milliseconds: monotonic, log-scaled. */
export function compress(seconds: number, motion: typeof MOTION = MOTION): number {
  if (!(seconds >= 0)) throw new Error('choreography: negative time');
  return motion.compression * Math.log1p(seconds);
}

const LANES = ['A', 'B', 'C'] as const;

function only<K extends SimEvent['kind']>(events: readonly SimEvent[], kind: K): EventOf<K>[] {
  return events.filter((event): event is EventOf<K> => event.kind === kind);
}

/** The choreography of Figure 1 for one engine run of S1. */
export function figure1Choreography(events: readonly SimEvent[], motion: typeof MOTION = MOTION): Choreography {
  const cues: Cue[] = [];
  const cue = (key: string, kind: CueKind, at: number, step: number, duration: number = motion[kind === 'draw' ? 'travel' : kind === 'emerge' ? 'reveal' : kind]) =>
    cues.push({ key, kind, at: Math.round(at), duration, step });

  const committed = only(events, 'committed');
  const accepted = only(events, 'accepted').filter((event) => !event.replayed);
  const fanned = only(events, 'fanned-out');
  if (committed.length !== 1 || accepted.length !== 1 || fanned.length !== 1) throw new Error('choreography: Figure 1 shows one event');
  if (!(committed[0]!.t < accepted[0]!.t && committed[0]!.t < fanned[0]!.t)) throw new Error('choreography: the run answers or fans out before the commit');

  // Steps 1 to 3: the request, the one transaction (event and publish intent together), the 202.
  const steps: { start: number; end: number }[] = [];
  let t = 0;
  steps.push({ start: t, end: t + motion.travel + motion.dwell });
  cue('step-1', 'reveal', t, 1);
  cue('request', 'travel', t, 1);
  cue('accept', 'pulse', t + motion.travel, 1);
  t = steps[0]!.end;
  steps.push({ start: t, end: t + motion.travel + motion.dwell });
  cue('step-2', 'reveal', t, 2);
  cue('commit', 'travel', t, 2);
  for (const key of ['store-tx', 'store-event', 'store-intent']) cue(key, 'reveal', t + motion.travel, 2);
  cue('store-pulse', 'pulse', t + motion.travel, 2);
  t = steps[1]!.end;
  steps.push({ start: t, end: t + motion.travel + motion.dwell });
  cue('step-3', 'reveal', t, 3);
  cue('answer-route', 'emerge', t, 3);
  cue('answer', 'travel', t, 3);
  cue('answer-label', 'reveal', t + motion.travel, 3);
  cue('answer-note', 'reveal', t + motion.travel, 3);
  t = steps[2]!.end;

  // Step 4: fan-out, later and apart from the request: the delivery records, one route per endpoint.
  const step4 = t;
  cue('step-4', 'reveal', t, 4);
  cue('store-later', 'reveal', t, 4);
  cue('fanout-routes', 'emerge', t, 4);
  cue('fanout', 'travel', t + motion.reveal, 4);
  for (const lane of LANES) {
    cue(`fanout-${lane.toLowerCase()}`, 'travel', t + motion.reveal + motion.travel, 4);
    cue(`lane-${lane.toLowerCase()}`, 'reveal', t + motion.reveal + motion.travel, 4);
  }
  cue('signed', 'reveal', t + motion.reveal + 2 * motion.travel, 4);
  steps.push({ start: step4, end: t + motion.reveal + 2 * motion.travel + motion.dwell / 2 });

  // Steps 5 and 6: every attempt from the engine. Each lane keeps its own clock: the playback gap
  // between two of its cues is the compressed simulated gap (at least one travel), so a one-minute
  // wait plays longer than a ten-second one, and lanes run side by side without an order. Step 6,
  // the replay, starts only after every outcome of cycle 0 has been shown.
  const start5 = Math.round(steps[3]!.end);
  cue('step-5', 'reveal', start5, 5);
  const replayAnswer = only(events, 'replay-answered').find((event) => event.status === 202);
  const replayAt = replayAnswer === undefined ? Infinity : replayAnswer.t;
  const lanes = LANES.map((lane) => ({
    lane,
    key: lane.toLowerCase(),
    own: events.filter((event) => 'endpoint' in event && event.endpoint === lane),
    // The lane's last playback instant and the simulated time it shows.
    shownAt: start5,
    simulated: fanned[0]!.t,
    attempts: 0,
  }));
  const after = (lane: (typeof lanes)[number], simulated: number, minimum: number) =>
    Math.round(lane.shownAt + Math.max(minimum, compress(simulated - lane.simulated, motion)));
  let end5 = start5;
  for (const lane of lanes) {
    for (const event of lane.own.filter((entry) => entry.t < replayAt)) {
      if (event.kind === 'attempt-finished') {
        lane.attempts += 1;
        const arrive = after(lane, event.t, motion.travel);
        cue(`${lane.key}-hop-${lane.attempts}`, 'travel', arrive - motion.travel, 5);
        cue(`${lane.key}-${lane.attempts}`, 'reveal', arrive, 5);
        cue(`${lane.key}-${lane.attempts}-pulse`, 'pulse', arrive, 5);
        lane.shownAt = arrive;
        lane.simulated = event.t;
      }
      if (event.kind === 'retry-scheduled') cue(`${lane.key}-wait-${lane.attempts}`, 'reveal', lane.shownAt, 5);
      if (event.kind === 'delivered' || event.kind === 'dead-lettered') {
        const at = lane.shownAt + motion.reveal / 2;
        cue(`${lane.key}-pill`, 'reveal', at, 5);
        // Retries of a delivery carry the same webhook-id: labelled once, on its last attempt.
        if (lane.attempts >= 2) cue(`${lane.key}-same-id`, 'reveal', lane.shownAt, 5);
        end5 = Math.max(end5, at + motion.reveal);
      }
    }
  }
  end5 += motion.dwell;
  let total = end5;
  steps.push({ start: start5, end: end5 });
  const replayed = lanes.find((lane) => lane.own.some((event) => event.kind === 'replay-answered' && event.status === 202));
  if (replayed !== undefined) {
    // "Later, you replay": the request is someone's decision, so its wait is not to scale; it
    // starts after cycle 0 is complete on every lane.
    const lane = replayed;
    const start6 = Math.max(end5, after(lane, replayAt, motion.travel));
    lane.shownAt = start6;
    lane.simulated = replayAt;
    cue('step-6', 'reveal', start6, 6);
    cue(`${lane.key}-replay-route`, 'draw', start6, 6);
    cue(`${lane.key}-replay`, 'reveal', start6 + motion.travel / 2, 6);
    lane.shownAt = start6 + motion.travel;
    for (const event of lane.own.filter((entry) => entry.t >= replayAt)) {
      if (event.kind === 'attempt-finished') {
        lane.attempts += 1;
        const arrive = after(lane, event.t, motion.travel);
        cue(`${lane.key}-hop-${lane.attempts}`, 'travel', arrive - motion.travel, 6);
        cue(`${lane.key}-${lane.attempts}`, 'reveal', arrive, 6);
        cue(`${lane.key}-${lane.attempts}-pulse`, 'pulse', arrive, 6);
        lane.shownAt = arrive;
        lane.simulated = event.t;
      }
      if (event.kind === 'retry-scheduled') cue(`${lane.key}-wait-${lane.attempts}`, 'reveal', lane.shownAt, 6);
      if (event.kind === 'delivered' || event.kind === 'dead-lettered') {
        const at = lane.shownAt + motion.reveal / 2;
        cue(`${lane.key}-final`, 'reveal', at, 6);
        total = Math.max(total, at + motion.reveal + motion.dwell);
      }
    }
    steps.push({ start: start6, end: total });
  }
  cues.sort((left, right) => left.at - right.at || left.key.localeCompare(right.key));
  return { cues, steps, total };
}
