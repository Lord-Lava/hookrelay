// Validation of untrusted values at the boundary: the email address (normalised before it is hashed),
// the client address and its network prefix, and identifiers.

/** RFC 5322 atext for an unquoted local part, ASCII only in v1 (plan 11.3). */
const LOCAL = /^[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+(?:\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+)*$/;
const LABEL = /^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)$/;

export type EmailResult = { ok: true; address: string } | { ok: false };

/**
 * Normalises an address for hashing: trim, NFC, lower-case; at most 254 bytes and a 64-byte local
 * part; exactly one "@"; no whitespace, control character or quoted local part; an ASCII dotted
 * domain (internationalised domains are refused in v1). No provider-specific rule (Gmail dots,
 * +tags): two spellings are two addresses.
 */
export function normaliseEmail(raw: string): EmailResult {
  const address = raw.trim().normalize('NFC').toLowerCase();
  if (new TextEncoder().encode(address).length > 254) return { ok: false };
  if (/[\s\p{Cc}]/u.test(address)) return { ok: false };
  const parts = address.split('@');
  if (parts.length !== 2) return { ok: false };
  const [local, domain] = parts as [string, string];
  if (local.length === 0 || local.length > 64 || !LOCAL.test(local)) return { ok: false };
  const labels = domain.split('.');
  if (labels.length < 2 || !labels.every((label) => LABEL.test(label))) return { ok: false };
  if (!/^[a-z]{2,63}$/.test(labels.at(-1)!)) return { ok: false };
  return { ok: true, address };
}

/** Whether an address is on a reserved test domain (MW-D23: the local and preview Workers accept no other). */
export function isTestDomain(address: string, domains: readonly string[]): boolean {
  const domain = address.slice(address.indexOf('@') + 1);
  return domains.some((suffix) => domain.endsWith(suffix));
}

function ipv4(text: string): number[] | null {
  const parts = text.split('.');
  if (parts.length !== 4) return null;
  const out = parts.map((part) => (/^(?:0|[1-9]\d{0,2})$/.test(part) ? Number(part) : -1));
  return out.every((byte) => byte >= 0 && byte <= 255) ? out : null;
}

function ipv6(text: string): number[] | null {
  let value = text;
  // An embedded IPv4 tail (::ffff:192.0.2.1) becomes its two 16-bit groups.
  const last = value.lastIndexOf(':');
  if (value.includes('.') && last >= 0) {
    const v4 = ipv4(value.slice(last + 1));
    if (v4 === null) return null;
    value = `${value.slice(0, last + 1)}${((v4[0]! << 8) | v4[1]!).toString(16)}:${((v4[2]! << 8) | v4[3]!).toString(16)}`;
  }
  const halves = value.split('::');
  if (halves.length > 2) return null;
  const parse = (part: string): number[] | null => {
    if (part === '') return [];
    const out = part.split(':').map((group) => (/^[0-9a-f]{1,4}$/i.test(group) ? Number.parseInt(group, 16) : -1));
    return out.every((group) => group >= 0) ? out : null;
  };
  const head = parse(halves[0]!);
  const rest = halves.length === 2 ? parse(halves[1]!) : [];
  if (head === null || rest === null) return null;
  const known = head.length + rest.length;
  if (halves.length === 1 ? known !== 8 : known > 7) return null;
  return [...head, ...new Array<number>(8 - known).fill(0), ...rest];
}

/**
 * The network prefix of a client address for the per-network budget (plan 11.5): an IPv4 /24 or an
 * IPv6 /48 (an IPv4-mapped IPv6 address counts as its IPv4 /24). Unparseable input is one bucket.
 */
export function networkPrefix(address: string): string {
  const v4 = ipv4(address);
  if (v4 !== null) return `4:${v4.slice(0, 3).join('.')}`;
  const v6 = ipv6(address);
  if (v6 === null) return 'unknown';
  if (v6.slice(0, 5).every((group) => group === 0) && v6[5] === 0xffff) return `4:${v6[6]! >> 8}.${v6[6]! & 0xff}.${v6[7]! >> 8}`;
  return `6:${v6.slice(0, 3).map((group) => group.toString(16)).join(':')}`;
}

export const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
export const IDEMPOTENCY_KEY = /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;
/** A 32-byte token in base64url without padding. */
export const TOKEN = /^[A-Za-z0-9_-]{43}$/;
