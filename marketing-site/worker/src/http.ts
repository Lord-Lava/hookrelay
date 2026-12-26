// HTTP plumbing of the waitlist API: the common response headers (no cookie is ever set, plan SEC-4),
// RFC 9457 problems with `type: about:blank` and a stable `code` member (MW-D09), a body reader that
// stops at 4 KiB while streaming whatever Content-Length says (SEC-7), and a strict JSON reader that
// refuses duplicate keys, nesting deeper than three levels and unknown fields.

export const MAX_BODY_BYTES = 4096;

/** Headers on every API response. No Set-Cookie, ever; never cached; never indexed. */
const COMMON: Readonly<Record<string, string>> = {
  'Cache-Control': 'no-store',
  'X-Robots-Tag': 'noindex, nofollow',
  'X-Content-Type-Options': 'nosniff',
  'Content-Security-Policy': "default-src 'none'; frame-ancestors 'none'; base-uri 'none'",
  'Referrer-Policy': 'no-referrer',
  'Cross-Origin-Resource-Policy': 'same-origin',
  'X-Frame-Options': 'DENY',
};

const TITLES: Readonly<Record<number, string>> = {
  400: 'Bad Request', 401: 'Unauthorized', 403: 'Forbidden', 404: 'Not Found', 405: 'Method Not Allowed', 409: 'Conflict',
  410: 'Gone', 413: 'Content Too Large', 415: 'Unsupported Media Type', 429: 'Too Many Requests', 503: 'Service Unavailable',
};

export function json(status: number, body: unknown, extra: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), { status, headers: { ...COMMON, 'Content-Type': 'application/json', ...extra } });
}

export function empty(status: number): Response {
  return new Response(null, { status, headers: { ...COMMON } });
}

/** An RFC 9457 problem. `code` is the stable machine-readable reason; nothing else is disclosed. */
export function problem(status: number, code: string, requestId: string, extra: Record<string, string> = {}): Response {
  return new Response(JSON.stringify({ type: 'about:blank', title: TITLES[status] ?? 'Error', status, code, requestId }), {
    status,
    headers: { ...COMMON, 'Content-Type': 'application/problem+json', ...extra },
  });
}

export class HttpError extends Error {
  readonly status: number;
  readonly code: string;
  readonly headers: Record<string, string>;

  constructor(status: number, code: string, headers: Record<string, string> = {}) {
    super(code);
    this.status = status;
    this.code = code;
    this.headers = headers;
  }
}

/** The media type of a request without parameters, lower-cased. */
export function mediaType(request: Request): string {
  return (request.headers.get('Content-Type') ?? '').split(';')[0]!.trim().toLowerCase();
}

/**
 * Reads at most MAX_BODY_BYTES of the body and stops reading (cancelling the stream) as soon as more
 * arrive, so an oversized body costs no more than the limit (SEC-7). A declared Content-Length over
 * the limit is refused before anything is read.
 */
export async function readCapped(request: Request, limit = MAX_BODY_BYTES): Promise<Uint8Array> {
  const declared = request.headers.get('Content-Length');
  if (declared !== null && (!/^\d+$/.test(declared) || Number(declared) > limit)) throw new HttpError(413, 'body-too-large');
  if (request.body === null) return new Uint8Array(0);
  const reader = request.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    total += value.byteLength;
    if (total > limit) {
      await reader.cancel().catch(() => undefined);
      throw new HttpError(413, 'body-too-large');
    }
    chunks.push(value);
  }
  const out = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    out.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return out;
}

const decoder = new TextDecoder('utf-8', { fatal: true });

export function decodeUtf8(body: Uint8Array): string {
  try {
    return decoder.decode(body);
  } catch {
    throw new HttpError(400, 'invalid-request');
  }
}

export type JsonValue = null | boolean | number | string | JsonValue[] | { [key: string]: JsonValue };

/**
 * A strict JSON parser (RFC 8259): unlike JSON.parse it refuses duplicate keys (which JSON.parse
 * resolves silently to the last one) and nesting deeper than `maxDepth` containers.
 */
export function parseStrictJson(text: string, maxDepth = 3): JsonValue {
  let index = 0;
  const fail = (): never => {
    throw new HttpError(400, 'invalid-request');
  };
  const space = () => {
    while (index < text.length && ' \t\n\r'.includes(text[index]!)) index += 1;
  };
  const literal = (word: string, value: JsonValue): JsonValue => {
    if (text.startsWith(word, index)) {
      index += word.length;
      return value;
    }
    return fail();
  };
  const string = (): string => {
    if (text[index] !== '"') fail();
    index += 1;
    let out = '';
    for (;;) {
      if (index >= text.length) fail();
      const character = text[index]!;
      if (character === '"') {
        index += 1;
        return out;
      }
      if (character < ' ') fail();
      if (character === '\\') {
        const escape = text[index + 1];
        const simple: Record<string, string> = { '"': '"', '\\': '\\', '/': '/', b: '\b', f: '\f', n: '\n', r: '\r', t: '\t' };
        if (escape !== undefined && escape in simple) {
          out += simple[escape];
          index += 2;
        } else if (escape === 'u' && /^[0-9a-fA-F]{4}$/.test(text.slice(index + 2, index + 6))) {
          out += String.fromCharCode(Number.parseInt(text.slice(index + 2, index + 6), 16));
          index += 6;
        } else {
          fail();
        }
      } else {
        out += character;
        index += 1;
      }
    }
  };
  const number = (): number => {
    const match = /^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?/.exec(text.slice(index));
    if (match === null) return fail();
    index += match[0].length;
    const value = Number(match[0]);
    return Number.isFinite(value) ? value : fail();
  };
  const value = (depth: number): JsonValue => {
    space();
    const character = text[index];
    if (character === '{') {
      if (depth >= maxDepth) fail();
      index += 1;
      const object: Record<string, JsonValue> = Object.create(null) as Record<string, JsonValue>;
      space();
      if (text[index] === '}') {
        index += 1;
        return object;
      }
      for (;;) {
        space();
        const key = string();
        if (Object.prototype.hasOwnProperty.call(object, key)) fail();
        space();
        if (text[index] !== ':') fail();
        index += 1;
        object[key] = value(depth + 1);
        space();
        if (text[index] === ',') {
          index += 1;
          continue;
        }
        if (text[index] === '}') {
          index += 1;
          return object;
        }
        fail();
      }
    }
    if (character === '[') {
      if (depth >= maxDepth) fail();
      index += 1;
      const array: JsonValue[] = [];
      space();
      if (text[index] === ']') {
        index += 1;
        return array;
      }
      for (;;) {
        array.push(value(depth + 1));
        space();
        if (text[index] === ',') {
          index += 1;
          continue;
        }
        if (text[index] === ']') {
          index += 1;
          return array;
        }
        fail();
      }
    }
    if (character === '"') return string();
    if (character === 't') return literal('true', true);
    if (character === 'f') return literal('false', false);
    if (character === 'n') return literal('null', null);
    return number();
  };
  const result = value(0);
  space();
  if (index !== text.length) fail();
  return result;
}

/**
 * Checks that `value` is an object with only the named fields, each of its type ("string?" may be
 * absent or null); returns it typed. Unknown fields are refused (SEC-7).
 */
export function fields(value: JsonValue, spec: Readonly<Record<string, { type: 'string' | 'boolean'; required: boolean }>>): Record<string, string | boolean | null> {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) throw new HttpError(400, 'invalid-request');
  const out: Record<string, string | boolean | null> = {};
  for (const key of Object.keys(value)) if (!Object.hasOwn(spec, key)) throw new HttpError(400, 'invalid-request');
  for (const [key, rule] of Object.entries(spec)) {
    const field = (value as Record<string, JsonValue>)[key];
    if (field === undefined || field === null) {
      if (rule.required) throw new HttpError(400, 'invalid-request');
      out[key] = null;
    } else if (typeof field !== rule.type) {
      throw new HttpError(400, 'invalid-request');
    } else {
      out[key] = field as string | boolean;
    }
  }
  return out;
}
