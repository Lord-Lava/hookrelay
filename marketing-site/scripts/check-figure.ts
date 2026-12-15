// Fails when Figure 1 as built does not draw what the engine's run of S1 does (MW.3 review M3).
// For each composition of the built homepage (wide and narrow), every endpoint lane's marks in
// document order (attempt groups `<lane>-<n>` with their data-cycle, the replay marker
// `<lane>-replay`) and its outcome pills (`<lane>-pill` for cycle 0, `<lane>-final` for cycle 1)
// are read from the status glyphs they contain, and compared with the run: a succeeded attempt is a
// delivered mark, a retried failure a retry mark, a failure that ends the cycle a dead mark, an
// accepted replay a replay marker; a cycle that ends delivered or dead-lettered has that pill.
// Usage (from marketing-site/, after the build): node scripts/check-figure.ts [--dist dist]
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { report } from './lib/dist.ts';
import { simulate, type SimEvent } from '../src/sim/engine.ts';
import { heroScenario, heroSeed } from '../src/sim/scenarios.ts';

export interface LaneMarks {
  marks: string[];
  ends: string[];
}

const LANES = ['A', 'B', 'C'];

/** What the run says each lane must draw. */
export function expectedMarks(events: readonly SimEvent[]): Record<string, LaneMarks> {
  const lanes: Record<string, LaneMarks> = Object.fromEntries(LANES.map((lane) => [lane, { marks: [], ends: [] }]));
  events.forEach((event, index) => {
    if (!('endpoint' in event) || lanes[event.endpoint] === undefined) return;
    const lane = lanes[event.endpoint]!;
    if (event.kind === 'attempt-finished') {
      const next = events.slice(index + 1).find((later) => 'deliveryId' in later && later.deliveryId === event.deliveryId
        && (later.kind === 'retry-scheduled' || later.kind === 'dead-lettered' || later.kind === 'delivered'));
      const mark = event.outcome === 'SUCCEEDED' ? 'delivered' : next?.kind === 'retry-scheduled' ? 'retry' : 'dead';
      lane.marks.push(`${event.cycle}:${mark}`);
    }
    if (event.kind === 'replay-answered' && event.status === 202) lane.marks.push('replay');
    if (event.kind === 'delivered') lane.ends.push(`${event.cycle}:delivered`);
    if (event.kind === 'dead-lettered') lane.ends.push(`${event.cycle}:dead`);
  });
  return lanes;
}

/** The SVG of one composition, by its class (fig--wide or fig--narrow). */
function composition(html: string, name: string): string | null {
  const start = html.indexOf(`<svg class="fig fig--${name}"`);
  if (start < 0) return null;
  const end = html.indexOf('</svg>', start);
  return end < 0 ? null : html.slice(start, end);
}

/** The groups with a data-k attribute, in document order, with their attributes and inner markup. */
function groups(svg: string): { key: string; attributes: string; inner: string }[] {
  const found: { key: string; attributes: string; inner: string }[] = [];
  const pattern = /<(\/?)g\b([^>]*)>/g;
  const stack: { key: string | null; attributes: string; start: number }[] = [];
  for (const match of svg.matchAll(pattern)) {
    if (match[1] === '/') {
      const open = stack.pop();
      if (open?.key) found.push({ key: open.key, attributes: open.attributes, inner: svg.slice(open.start, match.index) });
      continue;
    }
    const key = /\sdata-k="([^"]+)"/.exec(match[2] ?? '')?.[1] ?? null;
    stack.push({ key, attributes: match[2] ?? '', start: (match.index ?? 0) + match[0].length });
  }
  // Document order of the opening tags.
  return found.sort((left, right) => svg.indexOf(`data-k="${left.key}"`) - svg.indexOf(`data-k="${right.key}"`));
}

/** What one composition draws for each lane. */
export function drawnMarks(svg: string): Record<string, LaneMarks> {
  const lanes: Record<string, LaneMarks> = Object.fromEntries(LANES.map((lane) => [lane, { marks: [], ends: [] }]));
  for (const group of groups(svg)) {
    const match = /^([abc])-(\d+|replay|pill|final)$/.exec(group.key);
    if (match === null) continue;
    const lane = lanes[match[1]!.toUpperCase()]!;
    const glyphs = [...group.inner.matchAll(/class="glyph glyph--(\w+)"/g)].map((glyph) => glyph[1]!);
    const glyph = glyphs.length === 1 ? glyphs[0]! : `${glyphs.length} glyphs`;
    if (match[2] === 'replay') lane.marks.push(glyph);
    else if (match[2] === 'pill') lane.ends.push(`0:${glyph}`);
    else if (match[2] === 'final') lane.ends.push(`1:${glyph}`);
    else lane.marks.push(`${/\sdata-cycle="(\d+)"/.exec(group.attributes)?.[1] ?? '?'}:${glyph}`);
  }
  return lanes;
}

export function figureProblems(html: string, events: readonly SimEvent[]): string[] {
  const expected = expectedMarks(events);
  const problems: string[] = [];
  for (const name of ['wide', 'narrow']) {
    const svg = composition(html, name);
    if (svg === null) {
      problems.push(`Figure 1 ${name}: not found`);
      continue;
    }
    const drawn = drawnMarks(svg);
    for (const lane of LANES) {
      for (const part of ['marks', 'ends'] as const) {
        const want = expected[lane]![part].join(' ');
        const have = drawn[lane]![part].join(' ');
        if (want !== have) problems.push(`Figure 1 ${name}, endpoint ${lane}: draws ${part} "${have}", the engine's run gives "${want}"`);
      }
    }
  }
  return problems;
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' } } });
  const html = readFileSync(path.join(path.resolve(values.dist), 'index.html'), 'utf8');
  process.exitCode = report('check-figure', figureProblems(html, simulate({ seed: heroSeed, scenario: heroScenario })));
}
