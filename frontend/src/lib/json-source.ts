/**
 * Event data as text with every number's digits (docs/FRONTEND_PLAN.md F.6 H.3; README "Numbers in
 * event data", R5.5): HookRelay keeps numbers beyond IEEE-754 precision end to end, so the dashboard
 * must not turn them into JavaScript numbers. `JSON.parse` with a reviver that returns
 * `JSON.rawJSON(context.source)` for every number keeps each literal's exact text (TC39 "JSON.parse
 * source text access"), and `JSON.stringify` emits a raw value unquoted with those digits: `0.10`
 * stays `0.10`, `1E+400` stays `1E+400`, `-0` stays `-0`. Verified on the pinned Node.js 26.13.0
 * (2026-12-09). The parse runs on the server only; browsers receive the formatted text.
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

/** The text a page shows: two-space indentation, raw numbers with their original digits. */
export function formatJson(value: unknown): string {
  return JSON.stringify(value, null, 2);
}

/** The UTF-8 length of a string without encoding it all (lone surrogates count as U+FFFD, 3 bytes). */
function utf8Length(codePoint: number): number {
  if (codePoint < 0x80) {
    return 1;
  }
  if (codePoint < 0x800) {
    return 2;
  }
  return codePoint < 0x10000 ? 3 : 4;
}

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
