// The capture-transport round trip (MW.4 criterion 4; MW.5 acceptance 1 on the preview): through the
// public API of a local or preview Worker, submit a test-domain address, read its mail from the
// capture sink, confirm, answer the follow-up, take back the design-partner choice, unsubscribe with the one-click path, erase with the
// manage link, and check that the database holds no entry and only the hash-only ledger row. It
// prints PASS or FAIL per step, never a token or an address, and exits non-zero on any failure.
// Usage: node tools/waitlist-preview-roundtrip.ts --keys FILE --origin URL [--challenge-token T] [--config …] [--remote] [--persist-to DIR]
import { parseArgs } from 'node:util';
import { randomBytes, toHex } from '../worker/src/crypto.ts';
import { q } from '../worker/src/sql.ts';
import { CURRENT_FORM, CURRENT_NOTICE } from '../worker/src/legal.generated.ts';
import { PREVIEW_DOMAIN } from '../worker/src/config.ts';
import { emailHash } from '../worker/src/subjects.ts';
import { api, capturedMail, linksOf } from './waitlist/capture.ts';
import { COMMON_OPTIONS, main, open, optionsOf, ToolError } from './waitlist/lib.ts';

await main(async () => {
  const { values } = parseArgs({ options: { ...COMMON_OPTIONS, origin: { type: 'string' }, 'challenge-token': { type: 'string' } } });
  if (values.keys === undefined || values.origin === undefined) throw new ToolError('--keys FILE and --origin URL are required');
  const origin = new URL(values.origin).origin;
  const tool = await open({ ...optionsOf(values), previewOnly: 'the round trip' });
  if (origin !== tool.config.siteOrigin) throw new ToolError('--origin is not the site origin of the configuration');
  // The preview accepts example.com addresses only (decision row 370); a local Worker the test TLDs.
  const address = `roundtrip-${toHex(randomBytes(6))}@${tool.config.environment === 'preview' ? PREVIEW_DOMAIN : 'roundtrip.test'}`;
  const http = api(origin);
  let failed = false;
  const step = (name: string, ok: boolean) => {
    console.log(JSON.stringify({ step: name, result: ok ? 'PASS' : 'FAIL' }));
    if (!ok) failed = true;
    return ok;
  };

  const health = await http.get('/api/v1/health');
  if (!step('health', health.status === 200)) throw new ToolError('the Worker is not serving');
  const submitted = await http.post('/api/v1/waitlist', {
    email: address, challengeToken: values['challenge-token'] ?? `stub-pass-${toHex(randomBytes(8))}`, noticeVersion: CURRENT_NOTICE, formVersion: CURRENT_FORM, ageAndCountryConfirmed: true,
  }, { 'Idempotency-Key': crypto.randomUUID() });
  if (!step('submit', submitted.status === 202)) throw new ToolError('the submission was not accepted');

  // The mail is dispatched after the 202; the cron is the fallback. Poll the capture sink for 90 s.
  const [mail] = await capturedMail(tool, address);
  if (!step('mail captured', mail !== undefined)) throw new ToolError('no mail was captured');
  const links = linksOf(mail!);
  step('mail headers', mail!.headers['List-Unsubscribe-Post'] === 'List-Unsubscribe=One-Click' && links.oneClickPath !== null);
  if (!step('mail links', links.confirm !== null && links.manage !== null)) throw new ToolError('the mail has no links');

  const confirmed = await http.post('/api/v1/waitlist/confirmations', { token: links.confirm });
  const confirmation = confirmed.status === 200 ? (await confirmed.json()) as { followUpToken?: string } : {};
  step('confirm', confirmed.status === 200 && typeof confirmation.followUpToken === 'string');
  const followUp = await http.post('/api/v1/waitlist/follow-up', { followUpToken: confirmation.followUpToken, formVersion: CURRENT_FORM, useCase: 'exploring', monthlyVolume: 'not_live', receiverRegion: 'unknown', designPartnerContact: true });
  step('follow-up', followUp.status === 204);
  const choice = async () => {
    const { hash: h } = await emailHash(tool.config, address);
    const row = await q(tool.db, `SELECT status, design_partner_contact AS partner, (SELECT count(*) FROM follow_up_answer a WHERE a.entry_id = waitlist_entry.id) AS answers
      FROM waitlist_entry WHERE email_hash = :h`, { h }).first<{ status: string; partner: number; answers: number }>();
    return `${row?.status} ${row?.partner} ${row?.answers}`;
  };
  const before = await choice();
  const partner = await http.post('/api/v1/waitlist/design-partner-withdrawal', { manageToken: links.manage });
  step('design-partner choice withdrawn, entry kept', partner.status === 200 && before === 'confirmed 1 1' && await choice() === 'confirmed 0 0');
  const unsubscribed = await http.oneClick(links.oneClickPath!);
  step('one-click unsubscribe', unsubscribed.status === 200);
  const erased = await http.post('/api/v1/waitlist/erasure', { manageToken: links.manage });
  step('erase', erased.status === 200);

  const hash = await emailHash(tool.config, address);
  const remaining = await q(tool.db, 'SELECT count(*) AS n FROM waitlist_entry WHERE email_hash = :h', { h: hash.hash }).first<{ n: number }>();
  const ledger = (await q(tool.db, 'SELECT kind FROM withdrawal_ledger WHERE email_hash = :h ORDER BY kind', { h: hash.hash }).all<{ kind: string }>()).results.map((row) => row.kind);
  step('nothing but the ledger remains', Number(remaining?.n) === 0 && ledger.join(',') === 'erased,unsubscribed');
  if (failed) throw new ToolError('the round trip failed');
  console.log(JSON.stringify({ roundTrip: 'PASS' }));
});
