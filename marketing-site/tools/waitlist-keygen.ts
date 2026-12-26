// The key-ring generator for the preview Worker's secrets (MW.5; plan 11.10; the format of decision
// row 329: a JSON object {"<prefix>-<n>": base64url(32 random bytes)}). It runs on the maintainer's
// machine with Node's standard library only, writes every secret to its own file in a NEW directory
// outside the git work tree (the directory 0700, each file 0600, never overwritten, no trailing
// newline so `wrangler secret put NAME < DIR/NAME` uploads the value whole), plus keys.json, the same
// values in the one file the maintainer's tools read with --keys. It prints file names and key ids,
// never a value. Only the preview's `prev-` rings are generated here; production's `prod-` rings come
// with the production Worker (MW.6, MW-D24).
// Usage: node tools/waitlist-keygen.ts --environment preview --out DIR [--version N] [--turnstile-test-secret]
//   --turnstile-test-secret  also writes TURNSTILE_SECRET as Cloudflare's always-pass test secret, a
//                            public documented value (preview only, until a preview widget exists).
import { chmodSync, mkdirSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { randomBytes, toBase64Url } from '../worker/src/crypto.ts';
import { main, refuseInsideWorkTree, ToolError } from './waitlist/lib.ts';

const RINGS = ['EMAIL_HASH_KEYS', 'EMAIL_ENC_KEYS', 'MANAGE_LINK_KEYS', 'CAPTURE_KEYS'] as const;
const KEY_IDS: Record<(typeof RINGS)[number], string> = {
  EMAIL_HASH_KEYS: 'EMAIL_HASH_KEY_ID', EMAIL_ENC_KEYS: 'EMAIL_ENC_KEY_ID', MANAGE_LINK_KEYS: 'MANAGE_LINK_KEY_ID', CAPTURE_KEYS: 'CAPTURE_KEY_ID',
};
/** Cloudflare's documented always-pass Turnstile test secret (developers.cloudflare.com/turnstile/troubleshooting/testing/). */
const TURNSTILE_ALWAYS_PASS_SECRET = '1x0000000000000000000000000000000AA';

await main(async () => {
  const { values } = parseArgs({
    options: { environment: { type: 'string' }, out: { type: 'string' }, version: { type: 'string', default: '1' }, 'turnstile-test-secret': { type: 'boolean', default: false } },
  });
  if (values.environment !== 'preview') throw new ToolError('--environment preview is the only environment this tool generates (prod- rings come with MW.6)');
  if (values.out === undefined) throw new ToolError('--out DIR is required');
  if (!/^[1-9][0-9]{0,5}$/.test(values.version)) throw new ToolError('--version must be a positive integer');
  const out = refuseInsideWorkTree(values.out, 'the key directory');
  // A new directory only: mkdir fails on an existing one, so nothing is ever overwritten or mixed.
  try {
    mkdirSync(out, { mode: 0o700 });
  } catch {
    throw new ToolError('the key directory must not exist yet (it is created with mode 0700)');
  }
  chmodSync(out, 0o700);
  const id = `prev-${values.version}`;
  const keys: Record<string, unknown> = {};
  const write = (name: string, text: string) => writeFileSync(path.join(out, name), text, { flag: 'wx', mode: 0o600 });
  for (const ring of RINGS) {
    const value = { [id]: toBase64Url(randomBytes(32)) };
    keys[ring] = value;
    write(ring, JSON.stringify(value));
  }
  const bucket = toBase64Url(randomBytes(32));
  keys.RATE_BUCKET_KEY = bucket;
  write('RATE_BUCKET_KEY', bucket);
  if (values['turnstile-test-secret']) {
    keys.TURNSTILE_SECRET = TURNSTILE_ALWAYS_PASS_SECRET;
    write('TURNSTILE_SECRET', TURNSTILE_ALWAYS_PASS_SECRET);
  }
  write('keys.json', JSON.stringify(keys));
  console.log(JSON.stringify({ directory: out, files: [...Object.keys(keys), 'keys.json'] }));
  for (const ring of RINGS) console.log(`${KEY_IDS[ring]}=${id}`);
});
