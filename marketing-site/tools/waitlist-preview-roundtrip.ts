// The capture-transport round trip (MW.4 criterion 4; MW.5 acceptance 1 on the preview): through the
// public API of a local or preview Worker, submit a test-domain address, read its mail from the
// capture sink, confirm, answer the follow-up, unsubscribe with the one-click path, erase with the
// manage link, and check that the database holds no entry and only the hash-only ledger row. It
// prints PASS or FAIL per step, never a token or an address, and exits non-zero on any failure.
// Usage: node tools/waitlist-preview-roundtrip.ts --keys FILE --origin URL [--challenge-token T] [--config …] [--remote] [--persist-to DIR]
import { parseArgs } from 'node:util';
import { decrypt, randomBytes, toHex } from '../worker/src/crypto.ts';
import { bytes, q } from '../worker/src/sql.ts';
import { emailHash } from '../worker/src/subjects.ts';
import { COMMON_OPTIONS, main, open, ToolError } from './waitlist/lib.ts';

interface Mail {
  to: string;
  text: string;
  headers: Record<string, string>;
}

await main(async () => {
  const { values } = parseArgs({ options: { ...COMMON_OPTIONS, origin: { type: 'string' }, 'challenge-token': { type: 'string' } } });
  if (values.keys === undefined || values.origin === undefined) throw new ToolError('--keys FILE and --origin URL are required');
  const origin = new URL(values.origin).origin;
  const tool = await open({ config: values.config, keys: values.keys, remote: values.remote, persistTo: values['persist-to'] ?? null });
  if (tool.config.environment === 'production') throw new ToolError('the round trip runs against the local or preview Worker only');
  const ring = tool.config.captureKeys!;
  const address = `roundtrip-${toHex(randomBytes(6))}@roundtrip.test`;
  let failed = false;
  const step = (name: string, ok: boolean) => {
    console.log(JSON.stringify({ step: name, result: ok ? 'PASS' : 'FAIL' }));
    if (!ok) failed = true;
    return ok;
  };
  const post = (path: string, body: unknown, headers: Record<string, string> = {}) => fetch(`${origin}${path}`, {
    method: 'POST', redirect: 'error', body: JSON.stringify(body),
    headers: { 'Content-Type': 'application/json', Origin: origin, 'Sec-Fetch-Site': 'same-origin', ...headers },
  });

  const health = await fetch(`${origin}/api/v1/health`, { redirect: 'error' });
  if (!step('health', health.status === 200)) throw new ToolError('the Worker is not serving');
  const submitted = await post('/api/v1/waitlist', {
    email: address, challengeToken: values['challenge-token'] ?? `stub-pass-${toHex(randomBytes(8))}`, noticeVersion: 'n0-placeholder', formVersion: 'f1',
  }, { 'Idempotency-Key': crypto.randomUUID() });
  if (!step('submit', submitted.status === 202)) throw new ToolError('the submission was not accepted');

  // The mail is dispatched after the 202; the cron is the fallback. Poll the capture sink for 90 s.
  let mail: Mail | null = null;
  for (let attempt = 0; attempt < 90 && mail === null; attempt += 1) {
    for (const row of (await q(tool.db, 'SELECT id, body_ciphertext, body_key_version FROM captured_mail ORDER BY captured_at DESC LIMIT 20').all()).results) {
      const key = ring.keys.get(Number(row.body_key_version));
      if (key === undefined) continue;
      const body = JSON.parse(new TextDecoder().decode(await decrypt(key, bytes(row.body_ciphertext)!, `captured_mail.body|${String(row.id)}`))) as Mail;
      if (body.to === address) mail = body;
    }
    if (mail === null) await new Promise((resolve) => setTimeout(resolve, 1000));
  }
  if (!step('mail captured', mail !== null)) throw new ToolError('no mail was captured');
  const confirmToken = /\/confirm\/#token=([A-Za-z0-9_-]{43})/.exec(mail!.text)?.[1];
  const manageToken = /\/manage\/#token=(m1\.[A-Za-z0-9._-]+)/.exec(mail!.text)?.[1];
  const oneClickPath = /^<[^>]*?(\/api\/v1\/waitlist\/unsubscribe\/u1\.[A-Za-z0-9._-]+)>$/.exec(mail!.headers['List-Unsubscribe'] ?? '')?.[1];
  step('mail headers', mail!.headers['List-Unsubscribe-Post'] === 'List-Unsubscribe=One-Click' && oneClickPath !== undefined);
  if (!step('mail links', confirmToken !== undefined && manageToken !== undefined)) throw new ToolError('the mail has no links');

  const confirmed = await post('/api/v1/waitlist/confirmations', { token: confirmToken });
  const confirmation = confirmed.status === 200 ? (await confirmed.json()) as { followUpToken?: string } : {};
  step('confirm', confirmed.status === 200 && typeof confirmation.followUpToken === 'string');
  const followUp = await post('/api/v1/waitlist/follow-up', { followUpToken: confirmation.followUpToken, formVersion: 'f1', useCase: 'exploring', monthlyVolume: 'not_live', receiverRegion: 'unknown' });
  step('follow-up', followUp.status === 204);
  // RFC 8058: the mailbox provider's POST carries no Origin.
  const unsubscribed = await fetch(`${origin}${oneClickPath}`, { method: 'POST', redirect: 'error', body: 'List-Unsubscribe=One-Click', headers: { 'Content-Type': 'application/x-www-form-urlencoded' } });
  step('one-click unsubscribe', unsubscribed.status === 200);
  const erased = await post('/api/v1/waitlist/erasure', { manageToken });
  step('erase', erased.status === 200);

  const hash = await emailHash(tool.config, address);
  const remaining = await q(tool.db, 'SELECT count(*) AS n FROM waitlist_entry WHERE email_hash = :h', { h: hash.hash }).first<{ n: number }>();
  const ledger = (await q(tool.db, 'SELECT kind FROM withdrawal_ledger WHERE email_hash = :h ORDER BY kind', { h: hash.hash }).all<{ kind: string }>()).results.map((row) => row.kind);
  step('nothing but the ledger remains', Number(remaining?.n) === 0 && ledger.join(',') === 'erased,unsubscribed');
  if (failed) throw new ToolError('the round trip failed');
  console.log(JSON.stringify({ roundTrip: 'PASS' }));
});
