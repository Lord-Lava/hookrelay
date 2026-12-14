// The delivery lifecycle and the delivery error codes, read from the public projection only
// (docs/DEVELOPER_DOCS_PLAN.md Sections 5.4 and 5.5): the states and legal transitions of the
// DeliveryStatus schema (its enum and the transition list of its description, which
// OpenApiContractTest keeps equal to the backend's DeliveryStatus.canTransitionTo), and the rows of
// the DeliveryErrorCode table (which DeliveryErrorCodeContractTest keeps equal to the backend's
// codes). The lifecycle page, the troubleshooting guide and the completeness check use these, so
// neither the diagram nor the table is drawn or typed by hand. A shape the parser does not expect
// throws, which fails the build.
import type { JsonObject } from '../../scripts/public-openapi.ts';
import { blocks, type Run } from './format.ts';

export interface DeliveryState {
  name: string;
  /** The states it can move to, in the contract's order; empty for a final state. */
  next: string[];
}

export interface ErrorCodeRow {
  code: string;
  /** `attempt, delivery` or `delivery`. */
  fields: string;
  /** `yes`, `no`, `status` or `final`. */
  retried: string;
  meaning: Run[];
}

function plain(runs: Run[]): string {
  return runs.map((run) => run.text).join('').trim();
}

/** The states of the DeliveryStatus schema with their legal transitions. */
export function deliveryStates(schemas: Record<string, JsonObject>): DeliveryState[] {
  const schema = schemas.DeliveryStatus;
  if (schema === undefined || !Array.isArray(schema.enum) || typeof schema.description !== 'string') {
    throw new Error('lifecycle: the projection has no DeliveryStatus schema with an enum and a description');
  }
  const names = schema.enum.map(String);
  const transitions = new Map<string, string[]>();
  for (const block of blocks(schema.description)) {
    if (block.kind !== 'list') continue;
    for (const item of block.items) {
      const match = /^([A-Z_]+): (.+)$/.exec(plain(item));
      if (!match) continue;
      const targets = match[2] === 'none' ? [] : match[2]!.split(/,\s*/);
      transitions.set(match[1]!, targets);
    }
  }
  const states = names.map((name) => {
    const next = transitions.get(name);
    if (next === undefined) {
      throw new Error(`lifecycle: the DeliveryStatus description lists no transitions for ${name}`);
    }
    for (const target of next) {
      if (!names.includes(target)) throw new Error(`lifecycle: ${name} moves to ${target}, which is not a DeliveryStatus value`);
    }
    return { name, next };
  });
  for (const listed of transitions.keys()) {
    if (!names.includes(listed)) throw new Error(`lifecycle: the transition list names ${listed}, which is not a DeliveryStatus value`);
  }
  return states;
}

/** The rows of the DeliveryErrorCode table, in the contract's order. */
export function errorCodeRows(schemas: Record<string, JsonObject>): ErrorCodeRow[] {
  const schema = schemas.DeliveryErrorCode;
  if (schema === undefined || typeof schema.description !== 'string') {
    throw new Error('error codes: the projection has no DeliveryErrorCode schema with a description');
  }
  const table = blocks(schema.description).find((block) => block.kind === 'table');
  if (table === undefined || table.kind !== 'table') {
    throw new Error('error codes: the DeliveryErrorCode description has no table');
  }
  const header = table.header.map(plain);
  if (JSON.stringify(header) !== JSON.stringify(['Code', 'Fields', 'Retried', 'Meaning'])) {
    throw new Error(`error codes: unexpected table header ${header.join(' | ')}`);
  }
  return table.rows.map((row) => {
    const code = plain(row[0] ?? []);
    if (!/^[A-Z0-9_]{1,80}$/.test(code)) throw new Error(`error codes: unexpected code cell "${code}"`);
    return { code, fields: plain(row[1] ?? []), retried: plain(row[2] ?? []), meaning: row[3] ?? [] };
  });
}

/** Lay out states on a circle, in the order given, for the lifecycle diagram (SVG units). */
export interface DiagramNode {
  name: string;
  x: number;
  y: number;
}

export interface DiagramEdge {
  from: string;
  to: string;
  /** An SVG path from the edge of one node's box to the other's, curved when the pair is two-way. */
  path: string;
}

export const DIAGRAM = { width: 640, height: 420, radius: 160, boxWidth: 150, boxHeight: 34 } as const;

function round(value: number): number {
  return Math.round(value * 10) / 10;
}

/** Where the segment from the centre (x, y) towards (tx, ty) leaves the node's box. */
function boxExit(x: number, y: number, tx: number, ty: number): [number, number] {
  const dx = tx - x;
  const dy = ty - y;
  const halfWidth = DIAGRAM.boxWidth / 2 + 4;
  const halfHeight = DIAGRAM.boxHeight / 2 + 4;
  const scale = Math.min(dx === 0 ? Infinity : halfWidth / Math.abs(dx), dy === 0 ? Infinity : halfHeight / Math.abs(dy));
  return [x + dx * scale, y + dy * scale];
}

export function diagram(states: DeliveryState[]): { nodes: DiagramNode[]; edges: DiagramEdge[] } {
  const centreX = DIAGRAM.width / 2;
  const centreY = DIAGRAM.height / 2;
  const nodes = states.map((state, index) => {
    const angle = -Math.PI / 2 + (2 * Math.PI * index) / states.length;
    return { name: state.name, x: round(centreX + DIAGRAM.radius * 1.45 * Math.cos(angle)), y: round(centreY + DIAGRAM.radius * Math.sin(angle)) };
  });
  const at = new Map(nodes.map((node) => [node.name, node]));
  const pairs = new Set(states.flatMap((state) => state.next.map((target) => `${state.name}>${target}`)));
  const edges = states.flatMap((state) => state.next.map((target) => {
    const from = at.get(state.name)!;
    const to = at.get(target)!;
    // A two-way pair is drawn as two arcs, one on each side of the straight line.
    const bend = pairs.has(`${target}>${state.name}`) ? 28 : 0;
    const midX = (from.x + to.x) / 2;
    const midY = (from.y + to.y) / 2;
    const length = Math.hypot(to.x - from.x, to.y - from.y) || 1;
    const controlX = midX + (bend * (to.y - from.y)) / length;
    const controlY = midY - (bend * (to.x - from.x)) / length;
    const [startX, startY] = boxExit(from.x, from.y, controlX, controlY);
    const [endX, endY] = boxExit(to.x, to.y, controlX, controlY);
    return {
      from: state.name,
      to: target,
      path: `M ${round(startX)} ${round(startY)} Q ${round(controlX)} ${round(controlY)} ${round(endX)} ${round(endY)}`,
    };
  }));
  return { nodes, edges };
}
