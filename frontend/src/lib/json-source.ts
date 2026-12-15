/**
 * Event data as text with every number's digits (docs/FRONTEND_PLAN.md F.6 H.3; README "Numbers in
 * event data", R5.5): the backend keeps numbers beyond IEEE-754 precision end to end, so the dashboard
 * must not turn them into JavaScript numbers. `JSON.parse` with a reviver that returns
 * `JSON.rawJSON(context.source)` for every number keeps each literal's exact text (TC39 "JSON.parse
 * source text access"), and `JSON.stringify` emits a raw value unquoted with those digits: `0.10`
 * stays `0.10`, `1E+400` stays `1E+400`, `-0` stays `-0`. Verified on Node.js 26.13.0 (2026-12-09)
 * and on the pinned 26.15.0 (2026-12-10). The parse runs on the server only; browsers receive the
 * formatted text: the event page a preview of at most 64 KiB ({@link PREVIEW_BYTES}), "Show all"
 * and "Download JSON" the whole text from the event's data route, and only within
 * {@link FORMAT_BUDGET_BYTES}.
 *
 * There is no lossy fallback: a runtime without source text access fails the parse, which the
 * backend client reports as an answer it cannot use, never as data with changed digits. Pure; safe
 * for any module.
 */

/** The reviver's third argument: `source` is the literal's text for a primitive value. */
interface ReviverContext {
  readonly source?: string;
}

/** The parts of the global `JSON` that TypeScript 5.9's libraries do not declare yet. */
interface SourceTextJson {
  parse(text: string, reviver: (this: unknown, key: string, value: unknown, context?: ReviverContext) => unknown): unknown;
  rawJSON?: (text: string) => unknown;
  isRawJSON?: (value: unknown) => boolean;
}

const sourceJson = JSON as unknown as SourceTextJson;

/** Thrown when the runtime lacks `JSON.rawJSON` or the reviver's source text. */
export class SourceTextUnavailableError extends Error {
  constructor() {
    super('JSON.parse source text access is unavailable');
    this.name = 'SourceTextUnavailableError';
  }
}

/**
 * Parses JSON text and keeps every number as a raw JSON value of its original literal. A malformed
 * text throws the `SyntaxError` of `JSON.parse`.
 */
export function parsePreservingNumbers(text: string): unknown {
  const rawJSON = sourceJson.rawJSON;
  if (typeof rawJSON !== 'function') {
    throw new SourceTextUnavailableError();
  }
  return sourceJson.parse(text, (_key, value, context) => {
    if (typeof value !== 'number') {
      return value;
    }
    if (typeof context?.source !== 'string') {
      throw new SourceTextUnavailableError();
    }
    return rawJSON(context.source);
  });
}

/** Whether a parsed value is a raw JSON value of {@link parsePreservingNumbers} (a number's literal). */
export function isRawJson(value: unknown): boolean {
  const isRawJSON = sourceJson.isRawJSON;
  if (typeof isRawJSON !== 'function') {
    throw new SourceTextUnavailableError();
  }
  return isRawJSON(value);
}

/**
 * The largest indented text {@link formatJsonWithin} builds: 4 MiB of UTF-8. Indentation grows with
 * the depth of every value, so the backend's 256 KiB of deeply nested compact JSON (Jackson allows
 * a depth of 500) would indent to more than 100 MB, in the process that also holds every session.
 */
export const FORMAT_BUDGET_BYTES = 4 * 1024 * 1024;

export interface FormattedJson {
  /** The text a page shows and a download holds; every number keeps its original digits. */
  readonly text: string;
  /**
   * True for two-space indentation (`JSON.stringify(value, null, 2)`); false when indenting would
   * pass the budget and the text is the compact form (`JSON.stringify(value)`), which is never
   * longer than the backend's answer (at most 1 MiB, `MAX_RESPONSE_BYTES`).
   */
  readonly indented: boolean;
}

/** Thrown inside {@link formatJsonWithin} when the next chunk would pass the budget. */
const OVER_BUDGET = Symbol('over budget');

/**
 * The text of a parsed value with two-space indentation, exactly as `JSON.stringify(value, null, 2)`
 * writes it, built chunk by chunk and abandoned as soon as it would pass `budgetBytes` of UTF-8, in
 * which case the compact form is returned instead. Raw JSON values (numbers) keep their literals in
 * both forms.
 */
export function formatJsonWithin(value: unknown, budgetBytes: number = FORMAT_BUDGET_BYTES): FormattedJson {
  const chunks: string[] = [];
  let bytes = 0;
  const push = (chunk: string): void => {
    bytes += utf8Bytes(chunk);
    if (bytes > budgetBytes) {
      throw OVER_BUDGET;
    }
    chunks.push(chunk);
  };
  const write = (current: unknown, indent: string): void => {
    if (current === null || typeof current !== 'object' || isRawJson(current)) {
      push(JSON.stringify(current));
      return;
    }
    const inner = `${indent}  `;
    if (Array.isArray(current)) {
      if (current.length === 0) {
        push('[]');
        return;
      }
      push('[\n');
      current.forEach((item: unknown, index) => {
        push(inner);
        write(item, inner);
        push(index === current.length - 1 ? '\n' : ',\n');
      });
      push(`${indent}]`);
      return;
    }
    const entries = Object.entries(current);
    if (entries.length === 0) {
      push('{}');
      return;
    }
    push('{\n');
    entries.forEach(([key, item], index) => {
      push(`${inner}${JSON.stringify(key)}: `);
      write(item, inner);
      push(index === entries.length - 1 ? '\n' : ',\n');
    });
    push(`${indent}}`);
  };
  try {
    write(value, '');
  } catch (error) {
    if (error === OVER_BUDGET) {
      return { text: JSON.stringify(value), indented: false };
    }
    throw error;
  }
  return { text: chunks.join(''), indented: true };
}

/** The UTF-8 length of a string (a lone surrogate counts as U+FFFD, 3 bytes). */
export function utf8Bytes(text: string): number {
  let total = 0;
  for (let index = 0; index < text.length; index += 1) {
    const unit = text.charCodeAt(index);
    if (unit < 0x80) {
      total += 1;
    } else if (unit < 0x800) {
      total += 2;
    } else if (unit >= 0xd800 && unit <= 0xdbff && index + 1 < text.length && (text.charCodeAt(index + 1) & 0xfc00) === 0xdc00) {
      total += 4;
      index += 1;
    } else {
      total += 3;
    }
  }
  return total;
}

/** The UTF-8 length of one code point (lone surrogates count as U+FFFD, 3 bytes). */
function utf8Length(codePoint: number): number {
  if (codePoint < 0x80) {
    return 1;
  }
  if (codePoint < 0x800) {
    return 2;
  }
  return codePoint < 0x10000 ? 3 : 4;
}

/** Data above this many UTF-8 bytes shows its first part only (docs/design/dashboard.md D.14). */
export const PREVIEW_BYTES = 64 * 1024;

export interface TextPreview {
  /** The text itself, or its first `limitBytes` of UTF-8, cut at a code-point boundary. */
  readonly preview: string;
  readonly truncated: boolean;
  /** The UTF-8 length of the whole text. */
  readonly totalBytes: number;
}

/**
 * The first `limitBytes` of a text's UTF-8 form (docs/design/dashboard.md D.14: 64 KiB), never
 * splitting a code point, and the whole text's UTF-8 length.
 */
export function previewUtf8(text: string, limitBytes: number): TextPreview {
  let total = 0;
  let cut = -1;
  let index = 0;
  for (const character of text) {
    const bytes = utf8Length(character.codePointAt(0) ?? 0);
    if (cut === -1 && total + bytes > limitBytes) {
      cut = index;
    }
    total += bytes;
    index += character.length;
  }
  return cut === -1 ? { preview: text, truncated: false, totalBytes: total } : { preview: text.slice(0, cut), truncated: true, totalBytes: total };
}
