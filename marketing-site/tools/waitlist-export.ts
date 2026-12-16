// The secure lead export (plan 11.0 and 11.9; PRIV-7): every CONFIRMED, unsuppressed entry with its
// decrypted address, confirmation date, design-partner choice and enumerated answers, as CSV, to a
// new file outside the git work tree (refused otherwise, symlinks resolved), readable by the owner
// only. Each export's date, row count and file SHA-256 go to a local register beside it, so the
// erasure runbook can find earlier files. Prints counts, never an address.
// Usage: node tools/waitlist-export.ts --keys FILE --out FILE [--register FILE] [--config …] [--remote] [--persist-to DIR]
import { createHash } from 'node:crypto';
import { appendFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { decrypt } from '../worker/src/crypto.ts';
import { bytes, int, q } from '../worker/src/sql.ts';
import { COMMON_OPTIONS, csvCell, EXPORT_HEADER, main, open, refuseInsideWorkTree, report, ToolError } from './waitlist/lib.ts';

await main(async () => {
  const { values } = parseArgs({ options: { ...COMMON_OPTIONS, out: { type: 'string' }, register: { type: 'string' } } });
  if (values.keys === undefined || values.out === undefined) throw new ToolError('--keys FILE and --out FILE are required');
  const out = refuseInsideWorkTree(values.out, 'the export');
  const register = refuseInsideWorkTree(values.register ?? path.join(path.dirname(out), 'waitlist-exports.register.jsonl'), 'the export register');
  const tool = await open({ config: values.config, keys: values.keys, remote: values.remote, persistTo: values['persist-to'] ?? null });
  const rows = await q(tool.db, `SELECT e.id, e.email_ciphertext, e.email_key_version, e.confirmed_at, e.design_partner_contact,
      a.use_case, a.monthly_volume, a.receiver_region
    FROM waitlist_entry e LEFT JOIN follow_up_answer a ON a.entry_id = e.id
    WHERE e.status = 'confirmed' AND e.suppressed = 0 ORDER BY e.confirmed_at`).all();
  const lines = [EXPORT_HEADER.map(csvCell).join(',')];
  for (const row of rows.results) {
    const key = tool.config.emailEncKeys.keys.get(int(row.email_key_version) ?? -1);
    if (key === undefined) throw new ToolError('an entry is encrypted under a key version the key file does not hold');
    const email = new TextDecoder().decode(await decrypt(key, bytes(row.email_ciphertext)!, `waitlist_entry.email|${String(row.id)}`));
    lines.push([String(row.id), email, new Date(int(row.confirmed_at)!).toISOString(), Number(row.design_partner_contact),
      row.use_case as string | null, row.monthly_volume as string | null, row.receiver_region as string | null].map(csvCell).join(','));
  }
  const content = `${lines.join('\r\n')}\r\n`;
  // wx: never overwrite; 0600: the owner only.
  writeFileSync(out, content, { flag: 'wx', mode: 0o600 });
  const sha256 = createHash('sha256').update(content).digest('hex');
  appendFileSync(register, `${JSON.stringify({ exportedAt: new Date().toISOString(), file: path.basename(out), rows: rows.results.length, sha256 })}\n`, { mode: 0o600 });
  report({ exported: rows.results.length });
});
