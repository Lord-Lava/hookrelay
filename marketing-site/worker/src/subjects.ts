// Keyed derivations of personal or network values: the address hash (the lookup key of an entry and
// of the withdrawal ledger) and the counter buckets. Only these HMACs are stored, never the inputs.
import type { Config } from './config.ts';
import { hmac, toHex, uuidFromBytes } from './crypto.ts';
import { networkPrefix } from './validate.ts';

export interface EmailHash {
  hash: Uint8Array;
  version: number;
}

export async function emailHash(config: Config, normalised: string): Promise<EmailHash> {
  const version = config.emailHashKeys.current;
  return { hash: await hmac(config.emailHashKeys.keys.get(version)!, `email|${normalised}`), version };
}

/** The hash under every version of the key ring: an entry keeps the version it was written with. */
export function emailHashes(config: Config, normalised: string): Promise<EmailHash[]> {
  return Promise.all([...config.emailHashKeys.keys].map(async ([version, key]) => ({ hash: await hmac(key, `email|${normalised}`), version })));
}

/** A counter bucket or other keyed value under the rate-bucket key, separated by its label. */
export function keyed(config: Config, label: string): Promise<Uint8Array> {
  return hmac(config.rateBucketKey, label);
}

export const ipBucket = (config: Config, ip: string) => keyed(config, `ip|${ip}`);
export const manageIpBucket = (config: Config, ip: string) => keyed(config, `ip_manage|${ip}`);
export const prefixBucket = (config: Config, ip: string) => keyed(config, `prefix|${networkPrefix(ip)}`);
export const globalBucket = (config: Config) => keyed(config, 'global');
/** Derived from the address hash, so an erasure can find and delete it (plan 11.9). */
export const emailSendBucket = (config: Config, hash: Uint8Array) => keyed(config, `email_send_day|${toHex(hash)}`);
export const idempotencyKeyHash = (config: Config, key: string) => keyed(config, `idempotency|${key.toLowerCase()}`);
export const fingerprint = (config: Config, canonical: string) => keyed(config, `fingerprint|${canonical}`);
/** The rate-limit binding's key: an HMAC of the client address, so not even the binding sees it. */
export async function limiterKey(config: Config, ip: string): Promise<string> {
  return toHex(await keyed(config, `limiter|${ip}`));
}

export async function challengeIdempotencyKey(config: Config, key: string, print: Uint8Array): Promise<string> {
  return uuidFromBytes(await keyed(config, `turnstile|${key.toLowerCase()}|${toHex(print)}`));
}
