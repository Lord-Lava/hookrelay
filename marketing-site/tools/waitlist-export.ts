// The secure lead export (plan 11.0 and 11.9; PRIV-7): every CONFIRMED, unsuppressed entry with its
// decrypted address, confirmation date, design-partner choice and enumerated answers, as CSV, to a
// new file outside the git work tree (refused otherwise, symlinks resolved), readable by the owner
// only. Each export's date, row count and file SHA-256 go to a local register beside it, so the
// erasure runbook can find earlier files. Prints counts, never an address, and a reminder to delete the file.
// On production: --environment production --remote, first without and then with --execute (./waitlist/approval.ts).
// Usage: node tools/waitlist-export.ts --keys FILE --out FILE [--register FILE] [--config …]
//          [--environment NAME --remote] [--execute] [--persist-to DIR]
import { createHash } from 'node:crypto';
import { appendFileSync, existsSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { decrypt } from '../worker/src/crypto.ts';
import { bytes, int, q } from '../worker/src/sql.ts';
import { approved, CHANGE_OPTIONS } from './waitlist/approval.ts';
import { csvCell, EXPORT_HEADER, main, open, optionsOf, privatePath, report, requireReadable, ToolError, unreadableEntries, writePrivate } from './waitlist/lib.ts';

await main(async () => {
  const { values } = parseArgs({ options: { ...CHANGE_OPTIONS, out: { type: 'string' }, register: { type: 'string' } } });
  if (values.keys === undefined || values.out === undefined) throw new ToolError('--keys FILE and --out FILE are required');
  const out = privatePath(values.out, 'the export', values.environment);
  const register = privatePath(values.register ?? path.join(path.dirname(out), 'waitlist-exports.register.jsonl'), 'the export register', values.environment);
  if (existsSync(out)) throw new ToolError('the export could not be written: the file must not exist yet');
  const tool = await open(optionsOf(values));
  requireReadable(await unreadableEntries(tool));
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
  if (!approved(values, `export ${rows.results.length}`, { entriesToExport: rows.results.length })) return;
  const content = `${lines.join('\r\n')}\r\n`;
  const sha256 = createHash('sha256').update(content).digest('hex');
  // The register first: a line without its file is harmless, but a later erasure would miss a file without its line.
  try {
    appendFileSync(register, `${JSON.stringify({ exportedAt: new Date().toISOString(), file: path.basename(out), rows: rows.results.length, sha256 })}\n`, { mode: 0o600 });
  } catch {
    throw new ToolError('the export register could not be written: nothing was exported');
  }
  writePrivate(out, content, 'the export');
  report({ exported: rows.results.length });
  console.error(`reminder: ${path.basename(out)} holds decrypted addresses: do not copy, mail or commit it, and delete it as soon as it is used`);
});
