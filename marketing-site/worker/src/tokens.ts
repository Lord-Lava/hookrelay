// Tokens (ADR-042 decision 6, plan 11.3). Confirmation and follow-up tokens are 32 random bytes,
// stored only as SHA-256, single use. Manage and one-click links are purpose-bound MACs over the
// entry id and an epoch; the label ("manage|" or "unsubscribe|") separates their purposes, so a
// one-click token can never pass as a manage token (exception B). MACs are checked in constant time.
import type { Config } from './config.ts';
import { fromBase64Url, hmac, randomBytes, sha256, toBase64Url, verifyHmac } from './crypto.ts';
import { TOKEN, UUID } from './validate.ts';

export interface RandomToken {
  /** base64url, 43 characters: only ever in a link fragment, a mail or a response body. */
  raw: string;
  hash: Uint8Array;
}

export async function newRandomToken(): Promise<RandomToken> {
  const value = randomBytes(32);
  return { raw: toBase64Url(value), hash: await sha256(value) };
}

/** The SHA-256 of a presented random token, or null when it is not a 43-character base64url value. */
export async function hashPresented(raw: string): Promise<Uint8Array | null> {
  if (!TOKEN.test(raw)) return null;
  const value = fromBase64Url(raw);
  return value === null || value.length !== 32 ? null : sha256(value);
}

export type LinkPurpose = 'manage' | 'unsubscribe';

const PREFIX: Record<LinkPurpose, string> = { manage: 'm1', unsubscribe: 'u1' };
const LINK = /^(m1|u1)\.([1-9][0-9]{0,5})\.([0-9a-f-]{36})\.([1-9][0-9]{0,8})\.([A-Za-z0-9_-]{43})$/;

function message(purpose: LinkPurpose, entryId: string, epoch: number): string {
  return `${purpose}|${entryId}|${epoch}`;
}

/** `m1.<keyVersion>.<entryId>.<epoch>.<mac>` or `u1.…`, with the current key version. */
export async function mintLink(config: Config, purpose: LinkPurpose, entryId: string, epoch: number): Promise<string> {
  const version = config.manageLinkKeys.current;
  const key = config.manageLinkKeys.keys.get(version)!;
  const mac = await hmac(key, message(purpose, entryId, epoch));
  return `${PREFIX[purpose]}.${version}.${entryId}.${epoch}.${toBase64Url(mac)}`;
}

export interface VerifiedLink {
  entryId: string;
  epoch: number;
}

/**
 * Verifies a presented link token for `purpose`: its prefix, a key version still in the ring and the
 * MAC (constant time). Returns null for anything else; the caller answers invalid-link.
 */
export async function verifyLink(config: Config, purpose: LinkPurpose, token: string): Promise<VerifiedLink | null> {
  const match = LINK.exec(token);
  if (match === null || match[1] !== PREFIX[purpose]) return null;
  const entryId = match[3]!;
  if (!UUID.test(entryId)) return null;
  const key = config.manageLinkKeys.keys.get(Number(match[2]));
  const mac = fromBase64Url(match[5]!);
  if (key === undefined || mac === null || mac.length !== 32) return null;
  const epoch = Number(match[4]);
  return (await verifyHmac(key, mac, message(purpose, entryId, epoch))) ? { entryId, epoch } : null;
}
