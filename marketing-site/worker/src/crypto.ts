// Cryptographic primitives of the waitlist, on WebCrypto only (no dependency): HMAC-SHA256 for
// keyed hashes and link MACs, AES-256-GCM with a purpose-bound AAD for stored addresses, SHA-256 for
// tokens at rest, and SecureRandom-quality randomness (crypto.getRandomValues). MACs are verified
// with crypto.subtle.verify, which compares in constant time (AGENTS.md section 7.1).

const encoder = new TextEncoder();

/** A view WebCrypto accepts (backed by an ArrayBuffer, never a SharedArrayBuffer). */
export function buf(data: Uint8Array): Uint8Array<ArrayBuffer> {
  return data.buffer instanceof ArrayBuffer ? (data as Uint8Array<ArrayBuffer>) : new Uint8Array(data);
}

export function utf8(text: string): Uint8Array {
  return encoder.encode(text);
}

export function concat(...parts: Uint8Array[]): Uint8Array {
  const out = new Uint8Array(parts.reduce((total, part) => total + part.length, 0));
  let offset = 0;
  for (const part of parts) {
    out.set(part, offset);
    offset += part.length;
  }
  return out;
}

export function randomBytes(length: number): Uint8Array {
  const out = new Uint8Array(length);
  crypto.getRandomValues(out);
  return out;
}

const B64URL = /^[A-Za-z0-9_-]*$/;

export function toBase64Url(data: Uint8Array): string {
  let binary = '';
  for (const byte of data) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

/** Strict base64url without padding; returns null for anything else (including a non-canonical tail). */
export function fromBase64Url(text: string): Uint8Array | null {
  if (!B64URL.test(text) || text.length % 4 === 1) return null;
  const padded = text.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - (text.length % 4)) % 4);
  let binary: string;
  try {
    binary = atob(padded);
  } catch {
    return null;
  }
  const out = Uint8Array.from(binary, (character) => character.charCodeAt(0));
  return toBase64Url(out) === text ? out : null;
}

export function toHex(data: Uint8Array): string {
  return Array.from(data, (byte) => byte.toString(16).padStart(2, '0')).join('');
}

export async function sha256(data: Uint8Array): Promise<Uint8Array> {
  return new Uint8Array(await crypto.subtle.digest('SHA-256', buf(data)));
}

export function hmacKey(raw: Uint8Array): Promise<CryptoKey> {
  return crypto.subtle.importKey('raw', buf(raw), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign', 'verify']);
}

export async function hmac(key: CryptoKey, data: string | Uint8Array): Promise<Uint8Array> {
  return new Uint8Array(await crypto.subtle.sign('HMAC', key, buf(typeof data === 'string' ? utf8(data) : data)));
}

/** Constant-time MAC check (WebCrypto verify). */
export function verifyHmac(key: CryptoKey, mac: Uint8Array, data: string): Promise<boolean> {
  return crypto.subtle.verify('HMAC', key, buf(mac), buf(utf8(data)));
}

export function aesKey(raw: Uint8Array): Promise<CryptoKey> {
  return crypto.subtle.importKey('raw', buf(raw), { name: 'AES-GCM' }, false, ['encrypt', 'decrypt']);
}

const NONCE = 12;

/** AES-256-GCM: 12-byte random nonce ‖ ciphertext ‖ 16-byte tag, authenticated with `aad`. */
export async function encrypt(key: CryptoKey, plaintext: Uint8Array, aad: string): Promise<Uint8Array> {
  const nonce = randomBytes(NONCE);
  const sealed = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv: buf(nonce), additionalData: buf(utf8(aad)), tagLength: 128 }, key, buf(plaintext)));
  return concat(nonce, sealed);
}

/** Opens a value of encrypt(); throws when the key, the AAD or the bytes do not match. */
export async function decrypt(key: CryptoKey, value: Uint8Array, aad: string): Promise<Uint8Array> {
  if (value.length < NONCE + 16) throw new Error('crypto: ciphertext too short');
  const opened = await crypto.subtle.decrypt({ name: 'AES-GCM', iv: buf(value.slice(0, NONCE)), additionalData: buf(utf8(aad)), tagLength: 128 }, key, buf(value.slice(NONCE)));
  return new Uint8Array(opened);
}

/** Constant-time equality of two byte strings of public length. */
export function equalBytes(a: Uint8Array, b: Uint8Array): boolean {
  if (a.length !== b.length) return false;
  let difference = 0;
  for (let index = 0; index < a.length; index += 1) difference |= a[index]! ^ b[index]!;
  return difference === 0;
}

/** A UUID-shaped value (version 8, RFC 9562) from the first 16 bytes of `data`. */
export function uuidFromBytes(data: Uint8Array): string {
  const b = data.slice(0, 16);
  b[6] = (b[6]! & 0x0f) | 0x80;
  b[8] = (b[8]! & 0x3f) | 0x80;
  const hex = toHex(b);
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}
