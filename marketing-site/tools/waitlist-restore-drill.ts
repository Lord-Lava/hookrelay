// The test data of the restore rehearsal on the preview (MW.5 acceptance criterion 3; plan 11.9;
// PRIV-9), around tools/waitlist-restore.ts and the maintainer's D1 Time Travel restore:
//   seed      two example.com test entries (a local Worker: a test TLD), both confirmed through the public
//             API and the capture sink; prints the earliest restore point;
//   withdraw  after the restore point: unsubscribes the first (one-click) and erases the second (manage
//             link); prints the latest restore point;
//   verify    --expect restored: both entries confirmed again (the Time Travel restore brought them back);
//             --expect reconciled: the first unsubscribed, the second gone, no sendable mail for either.
// The two test addresses live in --state, a new 0600 file outside the work tree. It prints counts,
// instants and PASS or FAIL only, never a token or an address, and runs against the preview or a local
// Worker only (remote use: the preview database only, tools/waitlist/lib.ts).
// Usage: node tools/waitlist-restore-drill.ts seed     --keys FILE --origin URL --state FILE [--challenge-token T] [--config …] [--remote] [--persist-to DIR]
//        node tools/waitlist-restore-drill.ts withdraw --keys FILE --origin URL --state FILE [--config …] [--remote] [--persist-to DIR]
//        node tools/waitlist-restore-drill.ts verify   --keys FILE --state FILE --expect restored|reconciled [--config …] [--remote] [--persist-to DIR]
import { readFileSync, writeFileSync } from 'node:fs';
import { parseArgs } from 'node:util';
import { PREVIEW_DOMAIN } from '../worker/src/config.ts';
import { randomBytes, toHex } from '../worker/src/crypto.ts';
import { CURRENT_FORM, CURRENT_NOTICE } from '../worker/src/legal.generated.ts';
import { q } from '../worker/src/sql.ts';
import { normaliseEmail } from '../worker/src/validate.ts';
import { api, capturedMail, linksOf } from './waitlist/capture.ts';
import { COMMON_OPTIONS, entriesOf, main, open, refuseInsideWorkTree, report, ToolError, type ToolContext } from './waitlist/lib.ts';

interface DrillState { addresses: [string, string] }

function readState(file: string): DrillState {
  const state = JSON.parse(readFileSync(refuseInsideWorkTree(file, 'the drill state'), 'utf8')) as Partial<DrillState>;
  if (!Array.isArray(state.addresses) || state.addresses.length !== 2 || !state.addresses.every((address) => typeof address === 'string')) {
    throw new ToolError('the drill state is not one this tool wrote');
  }
  return state as DrillState;
}

async function d1Now(tool: ToolContext): Promise<number> {
  return Number((await q(tool.db, "SELECT CAST(strftime('%s', 'now') AS INTEGER) * 1000 AS now").first<{ now: number }>())!.now);
}

/** The entry of a drill address under any hash version: its id and status, or null. */
async function entryOf(tool: ToolContext, address: string): Promise<{ id: string; status: string } | null> {
  const normalised = normaliseEmail(address);
  if (!normalised.ok) throw new ToolError('the drill state holds an invalid address');
  const [row] = await entriesOf(tool, normalised.address, 'id, status');
  return row === undefined ? null : { id: String(row.id), status: String(row.status) };
}

await main(async () => {
  const { values, positionals } = parseArgs({
    allowPositionals: true,
    options: { ...COMMON_OPTIONS, origin: { type: 'string' }, state: { type: 'string' }, 'challenge-token': { type: 'string' }, expect: { type: 'string' } },
  });
  const command = positionals[0];
  if (values.keys === undefined || values.state === undefined || !['seed', 'withdraw', 'verify'].includes(command ?? '')) {
    throw new ToolError('usage: waitlist-restore-drill.ts seed|withdraw|verify --keys FILE --state FILE …');
  }
  const tool = await open({ config: values.config, keys: values.keys, remote: values.remote, persistTo: values['persist-to'] ?? null });
  if (tool.config.environment === 'production') throw new ToolError('the drill runs against the preview or a local Worker only');

  if (command === 'verify') {
    const [first, second] = readState(values.state).addresses;
    const a = await entryOf(tool, first);
    const b = await entryOf(tool, second);
    const sendable = async (entry: { id: string } | null) => (entry === null ? 0
      : Number((await q(tool.db, "SELECT count(*) AS n FROM email_outbox WHERE entry_id = :id AND status IN ('pending', 'sending')", { id: entry.id }).first<{ n: number }>())?.n));
    let ok: boolean;
    if (values.expect === 'restored') ok = a?.status === 'confirmed' && b?.status === 'confirmed';
    else if (values.expect === 'reconciled') ok = a?.status === 'unsubscribed' && b === null && (await sendable(a)) === 0;
    else throw new ToolError('--expect must be restored or reconciled');
    console.log(JSON.stringify({ drill: values.expect, result: ok ? 'PASS' : 'FAIL', first: a?.status ?? 'absent', second: b?.status ?? 'absent' }));
    if (!ok) throw new ToolError(`the database is not ${values.expect}`);
    return;
  }

  if (values.origin === undefined) throw new ToolError('--origin URL is required');
  const origin = new URL(values.origin).origin;
  if (origin !== tool.config.siteOrigin) throw new ToolError('--origin is not the site origin of the configuration');
  const http = api(origin);
  if ((await http.get('/api/v1/health')).status !== 200) throw new ToolError('the Worker is not healthy: the drill data goes in before maintenance mode');

  if (command === 'seed') {
    const state = refuseInsideWorkTree(values.state, 'the drill state');
    const domain = tool.config.environment === 'preview' ? PREVIEW_DOMAIN : 'restore-drill.test';
    const addresses: [string, string] = [`drill-a-${toHex(randomBytes(6))}@${domain}`, `drill-b-${toHex(randomBytes(6))}@${domain}`];
    // The state first ('wx': never over an earlier drill), so a failed seed can still be cleaned up.
    writeFileSync(state, `${JSON.stringify({ addresses })}\n`, { flag: 'wx', mode: 0o600 });
    for (const address of addresses) {
      const token = values['challenge-token'] ?? `stub-pass-${toHex(randomBytes(8))}`;
      const key = crypto.randomUUID();
      const submit = () => http.post('/api/v1/waitlist', { email: address, challengeToken: token, noticeVersion: CURRENT_NOTICE, formVersion: CURRENT_FORM },
        { 'Idempotency-Key': key });
      let submitted = await submit();
      if (submitted.status === 429) {
        // The submit rate limit of this client (10 a minute): wait as asked, at most two minutes, once.
        const wait = Math.min(Math.max(Number(submitted.headers.get('retry-after')) || 60, 1), 120);
        await submitted.arrayBuffer();
        await new Promise((resolve) => setTimeout(resolve, wait * 1000));
        submitted = await submit();
      }
      if (submitted.status !== 202) throw new ToolError(`a drill submission answered ${submitted.status}`);
      const [mail] = await capturedMail(tool, address);
      const confirm = mail === undefined ? null : linksOf(mail).confirm;
      if (confirm === null) throw new ToolError('no confirmation mail was captured');
      const confirmed = await http.post('/api/v1/waitlist/confirmations', { token: confirm });
      if (confirmed.status !== 200) throw new ToolError(`a drill confirmation answered ${confirmed.status}`);
    }
    // One second later than the last change, at whole-second precision (D1's clock).
    await new Promise((resolve) => setTimeout(resolve, 1500));
    report({ seeded: 2, earliestRestorePoint: new Date(await d1Now(tool)).toISOString() });
    return;
  }

  // withdraw
  const [first, second] = readState(values.state).addresses;
  const latest = new Date(await d1Now(tool) - 1000).toISOString();
  await new Promise((resolve) => setTimeout(resolve, 1500));
  const linksFor = async (address: string) => {
    const [mail] = await capturedMail(tool, address, 1, 10);
    if (mail === undefined) throw new ToolError('a drill mail is no longer in the capture sink (it keeps mail one day)');
    return linksOf(mail);
  };
  const a = await linksFor(first);
  const b = await linksFor(second);
  if (a.oneClickPath === null || b.manage === null) throw new ToolError('a drill mail has no links');
  if ((await http.oneClick(a.oneClickPath)).status !== 200) throw new ToolError('the drill unsubscribe failed');
  if ((await http.post('/api/v1/waitlist/erasure', { manageToken: b.manage })).status !== 200) throw new ToolError('the drill erasure failed');
  report({ withdrawn: 2, latestRestorePoint: latest });
});
