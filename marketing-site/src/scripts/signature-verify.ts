// The check the signature lab runs (plan 10.3), as the receiver contract at MARKETING_CONTRACT_REF
// describes it (docs/receiving-webhooks.md sections 4 to 6 and its Node.js sample): the signed
// content is the webhook-id, ".", the webhook-timestamp, "." and the raw body, as UTF-8 bytes; the
// key is the 32 bytes the secret's base64 decodes to after its prefix (the standard alphabet, or the
// legacy URL-safe one without padding); the MAC, in standard base64, is compared with every v1 item
// of the space-separated header; the timestamp is ASCII digits within the tolerance of a clock that
// the caller passes in. Pure and offline: no DOM, no network, no storage, no clock of its own and no
// logging; the MAC comes from WebCrypto. The unit tests run this module, so the published vectors
// and the contract's verification cases are checked on the code path the page uses.

export const SECRET_PREFIX = 'whsec_';
export const KEY_BYTES = 32;
const VERSION = 'v1,';

export interface LabRequest {
  secret: string;
  id: string;
  timestamp: string;
  body: string;
  signatureHeader: string;
}

export interface LabClock {
  /** Unix seconds of the clock the timestamp is checked against. */
  now: number;
  /** The contract's tolerance in seconds. */
  tolerance: number;
}

export type TimestampState = 'within' | 'outside' | 'malformed';
export type SecretState = 'valid' | 'malformed';
export type SignatureState = 'match' | 'mismatch' | 'no-v1-item' | 'not-computed';

export interface Verification {
  accepted: boolean;
  timestamp: TimestampState;
  /** webhook-timestamp minus the clock, in seconds; null when the timestamp is not ASCII digits. */
  skewSeconds: number | null;
  secret: SecretState;
  signature: SignatureState;
  /** The computed header item (v1,<base64>); null when the secret is malformed. */
  computed: string | null;
  v1Items: number;
  signedBytes: number;
  bodyBytes: number;
}

const encoder = new TextEncoder();
const STANDARD = /^[A-Za-z0-9+/]*={0,2}$/;
const URL_SAFE = /^[A-Za-z0-9_-]*$/;
const DIGITS = /^[0-9]+$/;

function toBase64(bytes: Uint8Array): string {
  let binary = '';
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary);
}

/** The signed content as bytes: webhook-id + "." + webhook-timestamp + "." + raw body, in UTF-8. */
export function signedContent(id: string, timestamp: string, body: string): Uint8Array<ArrayBuffer> {
  return encoder.encode(`${id}.${timestamp}.${body}`);
}

/** The 32 key bytes of a signing secret, or null when it is not a signing secret of that form. */
export function decodeSecret(secret: string): Uint8Array<ArrayBuffer> | null {
  if (!secret.startsWith(SECRET_PREFIX)) return null;
  const encoded = secret.slice(SECRET_PREFIX.length);
  let standard: string;
  if (STANDARD.test(encoded)) {
    if (encoded.includes('=') && encoded.length % 4 !== 0) return null;
    standard = encoded.replace(/=+$/, '');
  } else if (URL_SAFE.test(encoded)) {
    standard = encoded.replaceAll('-', '+').replaceAll('_', '/');
  } else {
    return null;
  }
  if (standard.length % 4 === 1) return null;
  const binary = atob(standard.padEnd(standard.length + ((4 - (standard.length % 4)) % 4), '='));
  if (binary.length !== KEY_BYTES) return null;
  return Uint8Array.from(binary, (character) => character.charCodeAt(0));
}

/** The header item a key gives the signed content: "v1," and the MAC in standard base64. */
export async function computeSignature(key: Uint8Array<ArrayBuffer>, content: Uint8Array<ArrayBuffer>,
  subtle: SubtleCrypto = globalThis.crypto.subtle): Promise<string> {
  const cryptoKey = await subtle.importKey('raw', key, { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
  return `${VERSION}${toBase64(new Uint8Array(await subtle.sign('HMAC', cryptoKey, content)))}`;
}

/** The signatures of the header's v1 items; the header is split on single spaces, other versions are ignored. */
export function v1Signatures(header: string): string[] {
  return header.split(' ').filter((item) => item.startsWith(VERSION)).map((item) => item.slice(VERSION.length));
}

/** Compares two strings without returning at the first difference. */
export function constantTimeEqual(left: string, right: string): boolean {
  let difference = left.length ^ right.length;
  const length = Math.max(left.length, right.length);
  for (let index = 0; index < length; index += 1) {
    difference |= (left.charCodeAt(index) || 0) ^ (right.charCodeAt(index) || 0);
  }
  return difference === 0;
}

/** Verifies one request against a clock; every check is reported, so the lab can say why it fails. */
export async function verifyRequest(request: LabRequest, clock: LabClock, subtle?: SubtleCrypto): Promise<Verification> {
  const digits = DIGITS.test(request.timestamp);
  const skewSeconds = digits ? Number(request.timestamp) - clock.now : null;
  const timestamp: TimestampState = skewSeconds === null ? 'malformed' : Math.abs(skewSeconds) > clock.tolerance ? 'outside' : 'within';
  const content = signedContent(request.id, request.timestamp, request.body);
  const key = decodeSecret(request.secret);
  const items = v1Signatures(request.signatureHeader);
  const computed = key === null ? null : await computeSignature(key, content, subtle);
  let signature: SignatureState = 'not-computed';
  if (computed !== null) {
    const expected = computed.slice(VERSION.length);
    signature = items.length === 0 ? 'no-v1-item' : items.some((item) => constantTimeEqual(item, expected)) ? 'match' : 'mismatch';
  }
  return {
    accepted: timestamp === 'within' && signature === 'match',
    timestamp,
    skewSeconds,
    secret: key === null ? 'malformed' : 'valid',
    signature,
    computed,
    v1Items: items.length,
    signedBytes: content.length,
    bodyBytes: encoder.encode(request.body).length,
  };
}

function nextCharacter(character: string): string {
  for (const [first, last] of [['a', 'z'], ['A', 'Z'], ['0', '9']] as const) {
    if (character >= first && character <= last) {
      return character === last ? first : String.fromCharCode(character.charCodeAt(0) + 1);
    }
  }
  return character;
}

/** Replaces the last ASCII letter or digit of `text` by the next one, or returns null when there is none. */
function changeLastAlphanumeric(text: string, from = 0): string | null {
  for (let index = text.length - 1; index >= from; index -= 1) {
    const character = text[index] ?? '';
    if (/[A-Za-z0-9]/.test(character)) return `${text.slice(0, index)}${nextCharacter(character)}${text.slice(index + 1)}`;
  }
  return null;
}

/** The lab's changes to a request: deterministic, so a recording or a test sees the same result each time. */
export const tamper = {
  /**
   * One byte of the body: its last ASCII letter or digit becomes the next one; without one, the last
   * character becomes a space (or an underscore when it is a space), and an empty body becomes a space.
   */
  oneByte(body: string): string {
    if (body === '') return ' ';
    return changeLastAlphanumeric(body) ?? `${body.slice(0, -1)}${body.endsWith(' ') ? '_' : ' '}`;
  },
  /** The body re-serialised with indentation, as a framework might; text that is not JSON gets a line break. */
  prettyPrint(body: string): string {
    try {
      const pretty = JSON.stringify(JSON.parse(body), null, 2);
      return pretty === body ? `${body}\n` : pretty;
    } catch {
      return `${body}\n`;
    }
  },
  /** One character of the first v1 item's signature; a header without a v1 item is left as it is. */
  signature(header: string): string {
    const items = header.split(' ');
    const index = items.findIndex((item) => item.startsWith(VERSION));
    const changed = index < 0 ? null : changeLastAlphanumeric(items[index] ?? '', VERSION.length);
    if (changed === null) return header;
    items[index] = changed;
    return items.join(' ');
  },
  /** One character of the webhook-id. */
  webhookId(id: string): string {
    return changeLastAlphanumeric(id) ?? `${id}a`;
  },
  /** The timestamp one second past the tolerance later; a timestamp that is not ASCII digits is left as it is. */
  laterTimestamp(timestamp: string, tolerance: number): string {
    return DIGITS.test(timestamp) ? String(Number(timestamp) + tolerance + 1) : timestamp;
  },
};

function canonical(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(canonical);
  if (value !== null && typeof value === 'object') {
    return Object.fromEntries(Object.entries(value).sort(([left], [right]) => (left < right ? -1 : left > right ? 1 : 0))
      .map(([key, member]) => [key, canonical(member)]));
  }
  return value;
}

/** Whether two texts parse to the same JSON value, whatever their spacing and member order. */
export function sameJson(left: string, right: string): boolean {
  try {
    return JSON.stringify(canonical(JSON.parse(left))) === JSON.stringify(canonical(JSON.parse(right)));
  } catch {
    return false;
  }
}
